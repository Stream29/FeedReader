@file:OptIn(kotlin.experimental.ExperimentalNativeApi::class)

package io.github.stream29.feedreader.desktop.cli

import kotlinx.io.files.Path
import kotlin.native.OsFamily
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertContains

class FeedCliParserTest {
    @Test
    fun parsesAppAndWebWithOrWithoutDirectory() {
        assertEquals(FeedCommand.App(null, AppEngine.CHROME), parse("app"))
        assertEquals(FeedCommand.App("/tmp/my feed", AppEngine.CHROME), parse("app", "--feed-dir", "/tmp/my feed"))
        assertEquals(FeedCommand.App("resources", AppEngine.CHROME), parse("app", "--feed-dir=resources"))
        assertEquals(FeedCommand.Web(null, false), parse("web"))
        assertEquals(FeedCommand.Web(null, true), parse("web", "--no-open"))
        assertEquals(FeedCommand.Web("resources", true), parse("web", "--no-open", "--feed-dir=resources"))
        assertEquals(FeedCommand.Web("resources", true), parse("web", "--feed-dir", "resources", "--no-open"))
    }

    @Test
    fun parsesExplicitAppEnginesInBothForms() {
        assertEquals(FeedCommand.App("resources", AppEngine.CHROME), parse("app", "--engine", "chrome", "--feed-dir=resources"))
        assertEquals(FeedCommand.App(null, AppEngine.CHROME), parse("app", "--engine=chrome"))
        assertEquals(FeedCommand.App(null, AppEngine.SYSTEM), parse("app", "--engine", "system"))
        assertEquals(FeedCommand.App(null, AppEngine.SYSTEM), parse("app", "--engine=system"))
    }

    @Test
    fun macOSAndWindowsDefaultToSystemAndRejectChromeBeforeStarting() {
        for (platform in listOf(OsFamily.MACOSX, OsFamily.WINDOWS)) {
            assertEquals(FeedCommand.App(null, AppEngine.SYSTEM), parseFeedCommand(listOf("app"), platform))
            assertEquals(FeedCommand.App(null, AppEngine.SYSTEM), parseFeedCommand(listOf("app", "--engine=system"), platform))
            val failure = assertFailsWith<IllegalArgumentException> {
                parseFeedCommand(listOf("app", "--engine=chrome"), platform)
            }
            assertContains(failure.message.orEmpty(), "only supported on Linux")
        }
    }

    @Test
    fun parsesHeadlessCommandsAndHelpAliases() {
        assertEquals(FeedCommand.Licenses, parse("--licenses"))
        for (alias in listOf("--help", "-h", "help")) assertEquals(FeedCommand.Help, parse(alias))
    }

    @Test
    fun rejectsMissingCommandAndUnknownOrConflictingArguments() {
        val invalid = listOf(
            emptyList(), listOf("serve"), listOf("web", "--unknown"), listOf("app", "resources"),
            listOf("app", "--no-open"), listOf("web", "--no-open=true"), listOf("web", "--no-open", "--no-open"),
            listOf("app", "--feed-dir"), listOf("web", "--feed-dir", "--no-open"), listOf("app", "--feed-dir="),
            listOf("app", "--feed-dir", " "), listOf("app", "--feed-dir=\u0000"),
            listOf("app", "--feed-dir=one", "--feed-dir", "two"),
            listOf("app", "--engine"), listOf("app", "--engine="), listOf("app", "--engine", "--feed-dir=one"),
            listOf("app", "--engine=webkit"), listOf("app", "--engine", "chrome", "--engine=system"),
            listOf("web", "--engine=system"),
            listOf("--licenses", "app"), listOf("help", "--no-open"),
        )
        invalid.forEach { args ->
            assertFailsWith<IllegalArgumentException>("Arguments $args must be rejected") { parseFeedCommand(args) }
        }
    }

    @Test
    fun explicitAndEnvironmentPathsOverrideRepositoryAndHome() {
        val hasCheckout = setOf(gitmodules)
        assertEquals(Path("/explicit"), resolve(explicit = "/explicit", env = "/configured", files = hasCheckout))
        assertEquals(Path("/configured"), resolve(env = "/configured", files = hasCheckout))
        assertEquals(resources, resolve(env = "", files = hasCheckout))
    }

    @Test
    fun repositoryRootAcceptsEitherMarkerAndDoesNotRequireHome() {
        assertEquals(resources, resolve(files = setOf(gitmodules), home = null))
        assertEquals(resources, resolve(files = setOf(scope), home = null))
    }

    @Test
    fun usesHomeIfResourcesOrRepositoryMarkerIsNotTheRightType() {
        val fallback = Path("/home/example/ACodeSpace/push/MyFeed/resources")
        assertEquals(fallback, resolve())
        assertEquals(fallback, resolve(directories = setOf(gitmodules, resources)))
        assertEquals(fallback, resolve(directories = emptySet(), files = setOf(resources, scope)))
        assertNull(resolve(home = null))
        assertNull(resolve(home = ""))
    }

    private val cwd = Path("/work/MyFeed")
    private val resources = Path(cwd, "resources")
    private val gitmodules = Path(cwd, ".gitmodules")
    private val scope = Path(cwd, "checklist", "project-scope.md")

    private fun resolve(
        explicit: String? = null,
        env: String? = null,
        home: String? = "/home/example",
        directories: Set<Path> = setOf(resources),
        files: Set<Path> = emptySet(),
    ) = resolveFeedDirectory(explicit, env, cwd, home, directories::contains, files::contains)

    private fun parse(vararg args: String) = parseFeedCommand(args.asList())
}
