#ifndef FEEDREADER_LINUX_CHROME_H
#define FEEDREADER_LINUX_CHROME_H

#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include <errno.h>
#include <fcntl.h>
#include <ftw.h>
#include <pthread.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

extern char **environ;

static inline void feed_chrome_pause(void) {
    const struct timespec pause = { .tv_nsec = 20000000 };
    nanosleep(&pause, NULL);
}

// The guard is single-threaded and never reaps concurrently with this scan.
// Linux reparents orphaned Chrome workers (including setsid crash handlers) to
// the guard. Signal only its children, never search for Chrome by process name.
static inline void feed_chrome_signal_children(int sig, pid_t group) {
    int fd = open("/proc/thread-self/children", O_RDONLY);
    if (fd < 0) return;
    char bytes[256];
    pid_t child = 0;
    ssize_t size;
    do {
        size = read(fd, bytes, sizeof(bytes));
        for (ssize_t i = 0; i < size; ++i) {
            char c = bytes[i];
            if (c >= '0' && c <= '9') child = child * 10 + c - '0';
            else if (child != 0) {
                if (getpgid(child) != group) kill(child, sig);
                child = 0;
            }
        }
    } while (size > 0 || (size < 0 && errno == EINTR));
    if (child != 0 && getpgid(child) != group) kill(child, sig);
    close(fd);
}

static inline _Noreturn void feed_chrome_exec(char *const argv[], char *const env[], int control) {
    if (setpgid(0, 0) != 0) _exit(125);
    close(control);
    int null = open("/dev/null", O_RDWR);
    if (null < 0) _exit(125);
    for (int fd = 0; fd < 3; ++fd) {
        if (dup2(null, fd) < 0) _exit(125);
    }
    if (null > 2) close(null);
    struct sigaction action = { .sa_handler = SIG_DFL };
    sigemptyset(&action.sa_mask);
    sigaction(SIGINT, &action, NULL);
    sigaction(SIGTERM, &action, NULL);
    sigaction(SIGHUP, &action, NULL);
    sigprocmask(SIG_SETMASK, &action.sa_mask, NULL);
    // No shell, no inherited output that might disclose the launch ticket.
    execve(argv[0], argv, env);
    _exit(errno == ENOENT || errno == ENOTDIR ? 127 : 126);
}

static inline _Noreturn void feed_chrome_guard(char *const argv[], char *const env[], int control) {
    // This forked branch stays in C and never enters the Kotlin runtime.
    struct sigaction action = { .sa_handler = SIG_DFL };
    sigemptyset(&action.sa_mask);
    if (setsid() < 0 || prctl(PR_SET_CHILD_SUBREAPER, 1L, 0L, 0L, 0L) != 0 ||
        sigaction(SIGCHLD, &action, NULL) != 0 || access("/proc/thread-self/children", R_OK) != 0) _exit(125);
    char unused;
    if (read(control, &unused, 1) == 0) _exit(0);
    pid_t browser = fork();
    if (browser < 0) _exit(125);
    if (browser == 0) feed_chrome_exec(argv, env, control);
    // Close the scheduling race with shutdown before the child calls setpgid.
    // EACCES is harmless: exec is only reached after the child sets its group.
    setpgid(browser, browser);

    int result = 0;
    for (;;) {
        siginfo_t info = {0};
        if (waitid(P_PID, browser, &info, WEXITED | WNOHANG | WNOWAIT) < 0) {
            if (errno == EINTR) continue;
            result = 125;
            break;
        }
        if (info.si_pid != 0) {
            result = info.si_code == CLD_EXITED ? info.si_status : 128 + info.si_status;
            break;
        }
        if (read(control, &unused, 1) == 0) break;
        feed_chrome_pause();
    }
    close(control);

    // Leave the browser leader unreaped (WNOWAIT) until the last group signal,
    // so its numeric group ID can't be recycled while we still signal it.
    kill(-browser, SIGTERM);
    for (int tick = 0; tick < 35; ++tick) {
        feed_chrome_signal_children(SIGTERM, browser);
        feed_chrome_pause();
    }
    kill(-browser, SIGKILL);
    for (;;) {
        pid_t child = waitpid(-1, NULL, WNOHANG);
        if (child < 0 && errno == ECHILD) break;
        if (child != 0) continue;
        // After reaping the leader, don't signal its numeric group again.
        // Killing an adopted parent can expose another generation of children.
        feed_chrome_signal_children(SIGKILL, -1);
        feed_chrome_pause();
    }
    _exit(result);
}

// Returns errno on startup failure. Closing stop_fd requests cleanup even if
// the parent dies. Only the guard holds the read end; Chrome inherits neither.
static inline int feed_chrome_start(char *const argv[], int wayland, pid_t *guard, int *stop_fd) {
    char **env = environ;
    char **owned_env = NULL;
    if (wayland) {
        size_t count = 0, kept = 0;
        while (env[count]) ++count;
        owned_env = malloc((count + 2) * sizeof(char *));
        if (!owned_env) return ENOMEM;
        for (size_t i = 0; i < count; ++i) {
            if (strncmp(env[i], "XDG_SESSION_TYPE=", 17) != 0) owned_env[kept++] = env[i];
        }
        owned_env[kept++] = "XDG_SESSION_TYPE=wayland";
        owned_env[kept] = NULL;
        env = owned_env;
    }
    int pipe_fds[2];
    if (pipe2(pipe_fds, O_CLOEXEC | O_NONBLOCK) < 0) {
        int error = errno;
        free(owned_env);
        return error;
    }
    sigset_t signals, previous;
    sigemptyset(&signals);
    sigaddset(&signals, SIGINT);
    sigaddset(&signals, SIGTERM);
    sigaddset(&signals, SIGHUP);
    int error = pthread_sigmask(SIG_BLOCK, &signals, &previous);
    if (error == 0) {
        pid_t pid = fork();
        if (pid == 0) {
            close(pipe_fds[1]);
            feed_chrome_guard(argv, env, pipe_fds[0]);
        }
        if (pid < 0) error = errno;
        else *guard = pid;
        pthread_sigmask(SIG_SETMASK, &previous, NULL);
    }
    free(owned_env);
    close(pipe_fds[0]);
    if (error != 0) close(pipe_fds[1]);
    else *stop_fd = pipe_fds[1];
    return error;
}

// -1 = still running, 0..255 = exit code, -2 = wait failed.
static inline int feed_chrome_wait(pid_t guard, int block) {
    int status;
    pid_t reaped;
    do {
        reaped = waitpid(guard, &status, block ? 0 : WNOHANG);
    } while (reaped < 0 && errno == EINTR);
    if (reaped == 0) return -1;
    if (reaped < 0) return -2;
    return WIFEXITED(status) ? WEXITSTATUS(status) : 128 + WTERMSIG(status);
}

static inline int feed_chrome_remove_entry(const char *path, const struct stat *st, int type, struct FTW *walk) {
    (void)st; (void)type; (void)walk;
    return remove(path);
}

static inline int feed_chrome_remove_profile(const char *path) {
    return nftw(path, feed_chrome_remove_entry, 16, FTW_DEPTH | FTW_PHYS);
}

#endif
