#ifndef FEEDREADER_POSIX_STORAGE_H
#define FEEDREADER_POSIX_STORAGE_H

#if defined(__linux__) && !defined(_GNU_SOURCE)
#define _GNU_SOURCE
#endif

#include <fcntl.h>

// Neither Native POSIX binding consistently exports openat. No call here needs O_CREAT or mode.
static inline int feed_open_at(int directory, const char *name, int flags) {
    return openat(directory, name, flags);
}

#if defined(__linux__)
#include <errno.h>
#include <linux/fs.h>
#include <stdint.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>

typedef struct FeedFileStamp {
    int64_t size;
    int64_t modified_nanos;
} FeedFileStamp;

static inline int feed_mkdir_at(int directory, const char *name) {
    return mkdirat(directory, name, 0755);
}

// 1 = regular, 0 = absent or not regular, -1 = I/O error.
static inline int feed_stamp_at(int directory, const char *name, FeedFileStamp *stamp) {
    struct stat status;
    if (fstatat(directory, name, &status, AT_SYMLINK_NOFOLLOW) != 0) {
        return errno == ENOENT ? 0 : -1;
    }
    if (!S_ISREG(status.st_mode)) return 0;
    stamp->size = status.st_size;
    stamp->modified_nanos = (int64_t)status.st_mtim.tv_sec * 1000000000 + status.st_mtim.tv_nsec;
    return 1;
}

static inline int feed_rename_noreplace(int from, int to, const char *name) {
    // The Kotlin/Native sysroot predates glibc's renameat2 wrapper.
    return (int)syscall(SYS_renameat2, from, name, to, name, RENAME_NOREPLACE);
}

#endif
#endif
