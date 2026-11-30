@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.feedreader.desktop.host

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.io.IOException
import platform.windows.BCRYPT_USE_SYSTEM_PREFERRED_RNG
import platform.windows.BCryptGenRandom
import platform.windows.SW_SHOWNORMAL
import platform.windows.ShellExecuteW

internal actual fun launchExternalUrl(url: String) {
    val result = ShellExecuteW(null, "open", url, null, null, SW_SHOWNORMAL)
    val code = result?.rawValue?.toLong() ?: 0
    if (code <= 32) throw IOException("ShellExecuteW could not open the URL (code $code)")
}

internal actual fun secureRandomBytes(size: Int): ByteArray = ByteArray(size).also { bytes ->
    val status = bytes.usePinned {
        BCryptGenRandom(null, it.addressOf(0).reinterpret(), size.toUInt(), BCRYPT_USE_SYSTEM_PREFERRED_RNG.toUInt())
    }
    check(status == 0) { "BCryptGenRandom failed (NTSTATUS $status)" }
}
