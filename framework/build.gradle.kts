import org.gradle.process.CommandLineArgumentProvider
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.TestExecutable

plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

description = "Kauri Native WebView and embedded resource primitives"

// nativeMain and linuxMain use bindings shared by their respective targets.
extra["kotlin.mpp.enableCInteropCommonization"] = true

val projectDir = layout.projectDirectory
val resourceScript = rootProject.layout.projectDirectory.file("scripts/embed-frontend.mjs")
val fixtureDir = projectDir.dir("src/nativeTest/resources/embedded")
val nodeExecutable = providers.gradleProperty("feedreader.nodeCommand").getOrElse("node")
val konanDependencies = providers.environmentVariable("KONAN_DATA_DIR")
    .filter { it.isNotBlank() }
    .orElse(providers.systemProperty("user.home").map { "$it/.konan" })
    .map { File(it, "dependencies") }
val assetClang = providers.gradleProperty("feedreader.assetClang")
    .filter { it.isNotBlank() }
    .map { projectDir.file(it).asFile }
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

val fixturePack = layout.buildDirectory.file("embedded-test/resources.pack")
val packTestResources = tasks.register<Exec>("packTestResources") {
    inputs.dir(fixtureDir)
    inputs.file(resourceScript)
    inputs.property("nodeExecutable", nodeExecutable)
    outputs.file(fixturePack)
    commandLine(nodeExecutable, resourceScript.asFile, "pack", fixtureDir.asFile, fixturePack.get().asFile)
}

kotlin {
    linuxX64()
    linuxArm64()
    macosArm64()
    mingwX64()

    applyDefaultHierarchyTemplate()
    sourceSets {
        commonMain.dependencies { api(libs.kotlinx.io.core) }
        commonTest.dependencies { implementation(kotlin("test")) }
        val posixTest = create("posixTest") { dependsOn(nativeTest.get()) }
        linuxTest.get().dependsOn(posixTest)
        macosArm64Test.get().dependsOn(posixTest)
    }

    targets.withType<KotlinNativeTarget>().configureEach {
        fun interop(name: String, directory: String, definition: String, vararg headers: String) {
            val interopDir = projectDir.dir("src/nativeInterop/$directory")
            compilations["main"].cinterops.create(name) {
                definitionFile.set(interopDir.file(definition))
                compilerOpts("-I${interopDir.asFile.absolutePath}")
                tasks.named(interopProcessingTaskName) {
                    inputs.files(headers.map { interopDir.file(it) })
                }
            }
        }

        interop("embeddedAssets", "cinterop", "embedded-assets.def", "kauri_assets.h")
        when (name) {
            "linuxX64", "linuxArm64" -> interop("linuxGtk", "linux", "kauri_gtk.def", "kauri_gtk.h")
            "macosArm64" -> binaries.all { linkerOpts("-framework", "AppKit", "-framework", "WebKit") }
            "mingwX64" -> {
                interop("windowsWebView2", "windows", "webview2.def", "WebView2.h", "EventToken.h")
                binaries.all { linkerOpts("-lole32", "-luser32") }
            }
        }

        val targetName = name
        val fixtureObject = layout.buildDirectory.file("embedded-test/$targetName/resources.o")
        val embedTestResources = tasks.register<Exec>("embed${targetName.replaceFirstChar { it.uppercase() }}TestResources") {
            dependsOn(packTestResources)
            inputs.file(fixturePack)
            inputs.file(resourceScript)
            inputs.file(assetClang)
            inputs.property("target", targetName)
            inputs.property("nodeExecutable", nodeExecutable)
            outputs.file(fixtureObject)
            commandLine(nodeExecutable, resourceScript.asFile, "embed")
            argumentProviders.add(CommandLineArgumentProvider {
                listOf(
                    fixturePack.get().asFile.absolutePath,
                    fixtureObject.get().asFile.absolutePath,
                    targetName,
                    assetClang.get().absolutePath,
                )
            })
        }
        binaries.withType<TestExecutable>().configureEach {
            linkerOpts(fixtureObject.get().asFile.absolutePath)
            linkTaskProvider.configure {
                dependsOn(embedTestResources)
                inputs.file(fixtureObject)
            }
        }
    }
}
