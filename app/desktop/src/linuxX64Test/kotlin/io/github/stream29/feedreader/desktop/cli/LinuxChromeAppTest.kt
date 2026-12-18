@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.feedreader.desktop.cli

import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem as fs
import kotlinx.io.readString
import kotlinx.io.writeString
import platform.posix.chmod
import platform.posix.kill
import platform.posix.mkdtemp
import platform.posix.stat
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LinuxChromeAppTest {
    @Test
    fun windowExitReapsGrandchildrenAndDeletesPrivateProfile() = exerciseShutdown(stopEarly = false)

    @Test
    fun interruptReapsGrandchildrenAndDeletesPrivateProfile() = exerciseShutdown(stopEarly = true)

    private fun exerciseShutdown(stopEarly: Boolean) = runBlocking {
        withFixture { root, executable ->
            val profileMarker = Path(root, "profile")
            val argsMarker = Path(root, "argv")
            val grandchildMarker = Path(root, "grandchild")
            val detachedMarker = Path(root, "detached")
            val release = Path(root, "release")
            val expanded = Path(root, "shell-expansion")
            val url = "http://127.0.0.1/private?ticket=do-not-log&payload=\$(touch $expanded) ' *"

            writeExecutable(executable, """
                #!/bin/sh
                printf '%s\n' "${'$'}@" > "$argsMarker"
                profile=${'$'}{1#--user-data-dir=}
                mkdir "${'$'}profile/nested"
                touch "${'$'}profile/nested/file"
                ln -s "$root" "${'$'}profile/link-to-fixture"
                printf '%s' "${'$'}profile" > "$profileMarker"
                (
                    /bin/sh -c 'trap "" TERM; echo "${'$'}${'$'}" > "${'$'}1"; exec sleep 300' sh "$grandchildMarker" &
                    setsid /bin/sh -c 'trap "" TERM; echo "${'$'}${'$'}" > "${'$'}1"; exec sleep 300' sh "$detachedMarker" &
                    wait
                ) &
                while [ ! -f "$release" ]; do sleep 0.02; done
            """.trimIndent())

            var stop = false
            val running = async { LinuxChromeApp.run(url, { stop }, executable.toString()) }
            val profile = awaitMarker(profileMarker)
            val grandchild = awaitMarker(grandchildMarker).trim().toInt()
            val detached = awaitMarker(detachedMarker).trim().toInt()
            assertTrue(profile.startsWith("/tmp/feed-app-chrome-"))
            assertEquals(0x1c0, memScoped {
                val status = alloc<stat>()
                check(stat(profile, status.ptr) == 0)
                status.st_mode.toInt() and 0x1ff
            })
            assertEquals(listOf(
                "--user-data-dir=$profile", "--no-first-run", "--no-default-browser-check",
                "--disable-background-mode", "--ozone-platform-hint=auto", "--window-size=1360,880",
                "--class=io.github.stream29.FeedReader", "--app=$url",
            ), fs.source(argsMarker).buffered().use { it.readString() }.trimEnd('\n').lines())
            assertFalse(fs.exists(expanded), "The URL must not be evaluated by a shell")
            assertEquals(0, kill(grandchild, 0))
            assertEquals(0, kill(detached, 0))

            if (stopEarly) stop = true else fs.sink(release).close()
            withTimeout(8_000) { running.await() }
            assertFalse(fs.exists(Path(profile)))
            assertTrue(fs.exists(executable), "Profile cleanup must not follow symlinks")
            assertTrue(kill(grandchild, 0) != 0, "Background grandchild was not reaped")
            assertTrue(kill(detached, 0) != 0, "Detached Chrome descendant was not reaped")
        }
    }

    @Test
    fun missingExecutableReportsInstallOrSystemWithoutLeakingUrlOrProfile() = runBlocking {
        withFixture { root, executable ->
            val before = chromeProfiles()
            val url = "http://127.0.0.1/myfeed-reader-launch?ticket=secret"
            // A missing executable and a missing interpreter exercise both discovery and execve errors.
            writeExecutable(executable, "#!$root/missing-interpreter")
            for (program in listOf(Path(root, "missing"), executable)) {
                val failure = assertFailsWith<IllegalStateException> { LinuxChromeApp.run(url, { false }, program.toString()) }
                val message = failure.message.orEmpty()
                assertContains(message, "not found")
                assertContains(message, "--engine=system")
                assertFalse(message.contains("ticket="))
                assertEquals(before, chromeProfiles())
            }
        }
    }

    @Test
    fun addsWaylandSessionHintOnlyWhenThereIsNoX11OrExplicitSessionType() {
        assertTrue(LinuxChromeApp.needsWaylandHint("wayland-0", "", null))
        assertFalse(LinuxChromeApp.needsWaylandHint("wayland-0", ":1", null))
        assertFalse(LinuxChromeApp.needsWaylandHint("wayland-0", null, "x11"))
        assertFalse(LinuxChromeApp.needsWaylandHint(null, null, null))
    }
}

private suspend fun withFixture(block: suspend (Path, Path) -> Unit) {
    val root = memScoped { Path(checkNotNull(mkdtemp("/tmp/feed-chrome-test-XXXXXX".cstr.getPointer(this))).toKString()) }
    try {
        block(root, Path(root, "fake chrome"))
    } finally {
        fs.list(root).forEach { fs.delete(it) }
        fs.delete(root)
    }
}

private fun writeExecutable(path: Path, script: String) {
    fs.sink(path).buffered().use { it.writeString("$script\n") }
    check(chmod(path.toString(), 0x1c0.convert()) == 0)
}

private suspend fun awaitMarker(path: Path): String = withTimeout(5_000) {
    var value: String
    do {
        value = if (fs.exists(path)) fs.source(path).buffered().use { it.readString() } else ""
        if (value.isEmpty()) delay(20)
    } while (value.isEmpty())
    value
}

private fun chromeProfiles() = fs.list(Path("/tmp")).filter { it.name.startsWith("feed-app-chrome-") }.toSet()
