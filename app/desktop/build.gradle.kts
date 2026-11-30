import org.gradle.process.CommandLineArgumentProvider
import org.jetbrains.kotlin.gradle.plugin.mpp.Executable
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.TestExecutable

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.kotlinx.rpc)
}

description = "FeedReader Native desktop host and CLI"

extra["kotlin.mpp.enableCInteropCommonization"] = true

val frontendDistribution = configurations.create("frontendDistribution") {
    isCanBeConsumed = false
    isCanBeResolved = true
}
dependencies {
    add(frontendDistribution.name, project(path = ":app:frontend", configuration = "webDistributionElements"))
}

val resourceScript = rootProject.layout.projectDirectory.file("scripts/embed-frontend.mjs")
val nodeExecutable = providers.gradleProperty("feedreader.nodeCommand").getOrElse("node")
val konanDependencies = providers.environmentVariable("KONAN_DATA_DIR")
    .filter { it.isNotBlank() }
    .orElse(providers.systemProperty("user.home").map { "$it/.konan" })
    .map { File(it, "dependencies") }
val assetClang = providers.gradleProperty("feedreader.assetClang")
    .filter { it.isNotBlank() }
    .map { layout.projectDirectory.file(it).asFile }
    .orElse(konanDependencies.map { dependencies ->
        File("/usr/bin/clang").takeIf { it.isFile && it.canExecute() }
            ?: dependencies.listFiles().orEmpty()
                .filter { it.isDirectory && it.name.startsWith("llvm-") }
                .sortedByDescending { it.name }
                .asSequence()
                .flatMap { sequenceOf(it.resolve("bin/clang"), it.resolve("bin/clang.exe")) }
                .firstOrNull { it.isFile && it.canExecute() }
            ?: error("Clang not found in /usr/bin or $dependencies; set -Pfeedreader.assetClang=/path/to/clang")
    })

val frontendPack = layout.buildDirectory.file("embedded-frontend/frontend.pack")
val packFrontend = tasks.register<Exec>("packFrontend") {
    inputs.files(frontendDistribution).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(resourceScript)
    inputs.property("nodeExecutable", nodeExecutable)
    outputs.file(frontendPack)
    commandLine(nodeExecutable, resourceScript.asFile, "pack")
    argumentProviders.add(CommandLineArgumentProvider {
        listOf(frontendDistribution.singleFile.absolutePath, frontendPack.get().asFile.absolutePath)
    })
}

kotlin {
    val linux = linuxX64()
    val linuxArm = linuxArm64()
    macosArm64()
    val windows = mingwX64()

    applyDefaultHierarchyTemplate()
    sourceSets {
        commonMain.dependencies {
            implementation(project(":app:shared"))
            implementation(project(":framework"))
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.kotlinx.io.core)
            implementation(libs.kotlinx.datetime)
            implementation(libs.ktor.server.core)
            implementation(libs.ktor.server.cio)
            implementation(libs.ktor.server.websockets)
            implementation(libs.kotlinx.rpc.krpc.server)
            implementation(libs.kotlinx.rpc.krpc.ktor.server)
            implementation(libs.kotlinx.rpc.krpc.serialization.json)
        }
        commonTest.dependencies { implementation(kotlin("test")) }
        linuxX64Test.dependencies {
            implementation(libs.ktor.client.cio)
            implementation(libs.kotlinx.rpc.krpc.client)
            implementation(libs.kotlinx.rpc.krpc.ktor.client)
        }

        val posixMain = create("posixMain") { dependsOn(nativeMain.get()) }
        linuxMain.get().dependsOn(posixMain)
        macosArm64Main.get().dependsOn(posixMain)
        val nonLinuxMain = create("nonLinuxMain") { dependsOn(nativeMain.get()) }
        macosArm64Main.get().dependsOn(nonLinuxMain)
        mingwMain.get().dependsOn(nonLinuxMain)
    }

    for (target in listOf(linux, linuxArm)) {
        val interop = layout.projectDirectory.dir("src/nativeInterop/linux")
        target.compilations["main"].cinterops.create("feedChrome") {
            definitionFile.set(interop.file("feed-chrome.def"))
            compilerOpts("-I${interop.asFile.absolutePath}")
            tasks.named(interopProcessingTaskName) { inputs.file(interop.file("feed_chrome.h")) }
        }
    }

    targets.withType<KotlinNativeTarget>().matching { it.name != "mingwX64" }.configureEach {
        val interop = layout.projectDirectory.dir("src/nativeInterop/posix")
        compilations["main"].cinterops.create("feedStorage") {
            definitionFile.set(interop.file("feed-storage.def"))
            compilerOpts("-I${interop.asFile.absolutePath}")
            tasks.named(interopProcessingTaskName) { inputs.file(interop.file("feed_storage.h")) }
        }
        compilations["main"].cinterops.create("feedHost") {
            definitionFile.set(interop.file("feed-host.def"))
            compilerOpts("-I${interop.asFile.absolutePath}")
            tasks.named(interopProcessingTaskName) { inputs.file(interop.file("feed_host.h")) }
        }
    }

    targets.withType<KotlinNativeTarget>().configureEach {
        val interop = layout.projectDirectory.dir("src/nativeInterop/cli")
        compilations["main"].cinterops.create("feedCliSignals") {
            definitionFile.set(interop.file("feed-cli-signals.def"))
            compilerOpts("-I${interop.asFile.absolutePath}")
            tasks.named(interopProcessingTaskName) { inputs.file(interop.file("feed_cli_signals.h")) }
        }

        val targetName = name
        val frontendObject = layout.buildDirectory.file("embedded-frontend/$targetName/frontend.o")
        val embedFrontend = tasks.register<Exec>("embed${targetName.replaceFirstChar { it.uppercase() }}Frontend") {
            dependsOn(packFrontend)
            inputs.file(frontendPack)
            inputs.file(resourceScript)
            inputs.file(assetClang)
            inputs.property("target", targetName)
            inputs.property("nodeExecutable", nodeExecutable)
            outputs.file(frontendObject)
            commandLine(nodeExecutable, resourceScript.asFile, "embed")
            argumentProviders.add(CommandLineArgumentProvider {
                listOf(
                    frontendPack.get().asFile.absolutePath,
                    frontendObject.get().asFile.absolutePath,
                    targetName,
                    assetClang.get().absolutePath,
                )
            })
        }

        binaries.executable {
            baseName = "feed"
            entryPoint = "io.github.stream29.feedreader.desktop.cli.main"
        }
        binaries.withType<Executable>().configureEach {
            linkerOpts(frontendObject.get().asFile.absolutePath)
            when (targetName) {
                "macosArm64" -> linkerOpts("-framework", "AppKit", "-framework", "WebKit")
                // Keep the default console subsystem for the CLI's standard streams.
                "mingwX64" -> linkerOpts("-lole32", "-luser32")
            }
            linkTaskProvider.configure {
                dependsOn(embedFrontend)
                inputs.file(frontendObject)
            }
        }
    }

    windows.binaries.all { linkerOpts("-lshell32", "-lbcrypt") }
    linux.binaries.withType<TestExecutable>().configureEach {
        // The default opener references Kauri's two linker symbols, even with a fake opener in tests.
        // Supply an empty pack without building or linking the actual frontend.
        val emptyPack = layout.projectDirectory.file("src/linuxX64Test/resources/empty-embedded-pack.ld")
        linkerOpts("-T", emptyPack.asFile.absolutePath)
        linkTaskProvider.configure { inputs.file(emptyPack) }
    }
}

// The acceptance test reads a live corpus outside Gradle's project/input tree.
tasks.matching { it.name == "linuxX64Test" }.configureEach {
    outputs.upToDateWhen { false }
    outputs.doNotCacheIf("reads the live MyFeed corpus") { true }
}
