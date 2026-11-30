@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.feedreader.desktop.cli

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.cstr
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.reinterpret
import platform.posix.RTLD_LAZY
import platform.posix.RTLD_LOCAL
import platform.posix.dlopen
import platform.posix.dlsym

// Keep GLib and its process-wide identity alive for GTK's later initialization.
private val glib by lazy { dlopen("libglib-2.0.so.0", RTLD_LAZY or RTLD_LOCAL) }

internal actual fun configureNativeWindowIdentity() {
    val library = glib ?: return

    fun setName(symbol: String, name: String) {
        val setter = dlsym(library, symbol)?.reinterpret<CFunction<(CPointer<ByteVar>) -> Unit>>() ?: return
        memScoped { setter(name.cstr.getPointer(this)) }
    }

    setName("g_set_prgname", "io.github.stream29.FeedReader")
    setName("g_set_application_name", desktopApplicationName)
}
