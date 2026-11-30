#ifndef FEEDREADER_POSIX_HOST_H
#define FEEDREADER_POSIX_HOST_H

#include <errno.h>
#include <pthread.h>
#include <signal.h>
#include <spawn.h>
#include <stddef.h>
#include <stdint.h>
#include <sys/wait.h>

#ifdef __APPLE__
#include <crt_externs.h>
#else
extern char **environ;
#endif

static inline void *feed_reap_url_handler(void *child) {
    pid_t pid = (pid_t)(intptr_t)child;
    while (waitpid(pid, NULL, 0) == -1 && errno == EINTR) {}
    return NULL;
}

static inline int feed_spawn_url_handler(const char *url) {
#ifdef __APPLE__
    const char *program = "/usr/bin/open";
    char **environment = *_NSGetEnviron();
#else
    const char *program = "xdg-open";
    char **environment = environ;
#endif
    pthread_attr_t attributes;
    int error = pthread_attr_init(&attributes);
    if (error != 0) return error;
    error = pthread_attr_setdetachstate(&attributes, PTHREAD_CREATE_DETACHED);
    if (error == 0) {
        char *const argv[] = { (char *)program, (char *)url, NULL };
        pid_t pid;
        error = posix_spawnp(&pid, program, NULL, NULL, argv, environment);
        if (error == 0) {
            // Some desktop handlers remain alive until the browser exits. Never block the RPC on them.
            pthread_t reaper;
            error = pthread_create(&reaper, &attributes, feed_reap_url_handler, (void *)(intptr_t)pid);
            if (error != 0) {
                kill(pid, SIGKILL);
                feed_reap_url_handler((void *)(intptr_t)pid);
            }
        }
    }
    pthread_attr_destroy(&attributes);
    return error;
}

#endif
