@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.feedreader.desktop.host

import io.github.stream29.feedreader.desktop.host.interop.feed_spawn_url_handler
import kotlinx.io.IOException
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray

internal actual fun launchExternalUrl(url: String) {
    val error = feed_spawn_url_handler(url)
    if (error != 0) throw IOException("Could not launch the system URL handler (POSIX error $error)")
}

internal actual fun secureRandomBytes(size: Int): ByteArray =
    SystemFileSystem.source(Path("/dev/urandom")).buffered().use { it.readByteArray(size) }
