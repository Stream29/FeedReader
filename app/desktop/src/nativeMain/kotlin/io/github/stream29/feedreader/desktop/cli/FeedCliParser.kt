@file:OptIn(kotlin.experimental.ExperimentalNativeApi::class)

package io.github.stream29.feedreader.desktop.cli

import kotlinx.io.files.Path
import kotlin.native.OsFamily
import kotlin.native.Platform

internal enum class AppEngine { CHROME, SYSTEM }

internal sealed interface FeedCommand {
    data object Help : FeedCommand
    data object Licenses : FeedCommand
    sealed interface Serve : FeedCommand {
        val feedDir: String?
    }
    data class App(override val feedDir: String?, val engine: AppEngine) : Serve
    data class Web(override val feedDir: String?, val noOpen: Boolean) : Serve
}

internal const val usage = """Usage:
  feed app [--engine=chrome|system] [--feed-dir <dir>]
  feed web [--feed-dir <dir>] [--no-open]
  feed --licenses
  feed --help | -h | help"""

internal fun parseFeedCommand(args: List<String>, platform: OsFamily = Platform.osFamily): FeedCommand {
    val command = args.firstOrNull() ?: throw IllegalArgumentException("Missing command.")
    when (command) {
        "--help", "-h", "help", "--licenses" -> {
            require(args.size == 1) { "'$command' does not take arguments." }
            return if (command == "--licenses") FeedCommand.Licenses else FeedCommand.Help
        }
        "app", "web" -> Unit
        else -> throw IllegalArgumentException("Unknown command '$command'.")
    }

    var feedDir: String? = null
    var engine: AppEngine? = null
    var noOpen = false
    var index = 1
    while (index < args.size) {
        val option = args[index++]
        when {
            option == "--engine" || option.startsWith("--engine=") -> {
                require(command == "app") { "--engine is only valid with 'feed app'." }
                require(engine == null) { "--engine may only be specified once." }
                engine = when (if (option == "--engine") args.getOrNull(index++) else option.substringAfter('=')) {
                    "chrome" -> AppEngine.CHROME
                    "system" -> AppEngine.SYSTEM
                    else -> throw IllegalArgumentException("--engine requires 'chrome' or 'system'.")
                }
                require(engine != AppEngine.CHROME || platform == OsFamily.LINUX) {
                    "--engine=chrome is only supported on Linux. Use 'feed app --engine=system' on this platform."
                }
            }
            option == "--feed-dir" || option.startsWith("--feed-dir=") -> {
                require(feedDir == null) { "--feed-dir may only be specified once." }
                val value = if (option == "--feed-dir") {
                    args.getOrNull(index++)?.takeUnless { it.startsWith('-') }
                } else option.substringAfter('=')
                require(!value.isNullOrBlank() && '\u0000' !in value) {
                    "--feed-dir requires a directory path."
                }
                feedDir = value
            }
            option == "--no-open" -> {
                require(command == "web") { "--no-open is only valid with 'feed web'." }
                require(!noOpen) { "--no-open may only be specified once." }
                noOpen = true
            }
            else -> throw IllegalArgumentException("Unknown argument '$option' for 'feed $command'.")
        }
    }
    return if (command == "app") {
        FeedCommand.App(feedDir, engine ?: if (platform == OsFamily.LINUX) AppEngine.CHROME else AppEngine.SYSTEM)
    } else FeedCommand.Web(feedDir, noOpen)
}

/** Choose a path first; an invalid explicit or configured path must not silently fall back. */
internal fun resolveFeedDirectory(
    explicit: String?,
    myFeedDir: String?,
    cwd: Path,
    home: String?,
    isDirectory: (Path) -> Boolean,
    isFile: (Path) -> Boolean,
): Path? {
    if (explicit != null) return Path(explicit)
    if (!myFeedDir.isNullOrEmpty()) return Path(myFeedDir)
    val resources = Path(cwd, "resources")
    if (isDirectory(resources) &&
        (isFile(Path(cwd, ".gitmodules")) || isFile(Path(cwd, "checklist", "project-scope.md")))
    ) return resources
    return home?.takeIf(String::isNotEmpty)?.let { Path(it, "ACodeSpace", "push", "MyFeed", "resources") }
}
