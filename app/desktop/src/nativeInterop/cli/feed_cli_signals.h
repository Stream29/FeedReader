#ifndef FEEDREADER_CLI_SIGNALS_H
#define FEEDREADER_CLI_SIGNALS_H

#include <errno.h>
#include <signal.h>

// The handler must not enter Kotlin, acquire a lock, allocate, or touch the UI.
_Static_assert(__atomic_always_lock_free(sizeof(int), 0), "Shutdown requires a lock-free flag");
static int feed_cli_stopping;

static inline int feed_cli_shutdown_requested(void) {
    return __atomic_load_n(&feed_cli_stopping, __ATOMIC_RELAXED);
}

static void feed_cli_on_signal(int number) {
    __atomic_store_n(&feed_cli_stopping, 1, __ATOMIC_RELAXED);
#ifdef _WIN32
    // The Windows CRT resets SIGTERM's disposition before calling the handler.
    signal(number, feed_cli_on_signal);
#else
    (void)number;
#endif
}

#ifdef _WIN32
#include <windows.h>

static BOOL WINAPI feed_cli_on_console_event(DWORD event) {
    if (event != CTRL_C_EVENT && event != CTRL_BREAK_EVENT) return FALSE;
    __atomic_store_n(&feed_cli_stopping, 1, __ATOMIC_RELAXED);
    return TRUE;
}
#endif

// Installed once by the CLI after Ktor's startup hook, and kept through shutdown.
static inline int feed_cli_install_shutdown_handlers(void) {
#ifdef _WIN32
    void (*previous)(int) = signal(SIGTERM, feed_cli_on_signal);
    if (previous == SIG_ERR) return errno;
    if (!SetConsoleCtrlHandler(feed_cli_on_console_event, TRUE)) {
        DWORD error = GetLastError();
        signal(SIGTERM, previous);
        return (int)error;
    }
#else
    struct sigaction action = {0}, previous;
    action.sa_handler = feed_cli_on_signal;
    action.sa_flags = SA_RESTART;
    sigemptyset(&action.sa_mask);
    if (sigaction(SIGINT, &action, &previous) != 0) return errno;
    if (sigaction(SIGTERM, &action, 0) != 0) {
        int error = errno;
        sigaction(SIGINT, &previous, 0);
        return error;
    }
#endif
    return 0;
}

#endif
