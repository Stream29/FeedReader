@file:OptIn(ExperimentalWasmDsl::class)

import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.targets.js.dsl.KotlinWasmTargetDsl
import org.jetbrains.kotlin.gradle.targets.js.webpack.WebpackDevtool
import org.jetbrains.kotlin.gradle.targets.wasm.binaryen.BinaryenEnvSpec
import org.jetbrains.kotlin.gradle.targets.wasm.binaryen.BinaryenPlugin
import org.jetbrains.kotlin.gradle.targets.wasm.nodejs.WasmNodeJsEnvSpec
import org.jetbrains.kotlin.gradle.targets.wasm.nodejs.WasmNodeJsPlugin
import org.jetbrains.kotlin.gradle.targets.wasm.npm.WasmNpmExtension

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.kotlinx.rpc)
}

description = "FeedReader Compose Wasm frontend"

val resourcePackage = "io.github.stream29.feedreader.frontend.resources"
val readerDist = rootProject.layout.projectDirectory.dir("reader-web/dist")
val readerAssets = listOf("reader.html", "reader.js", "reader.css", "THIRD-PARTY-NOTICES.txt")

// Subtask 06 owns the npm build. Consume its prebuilt dist without writing to reader-web.
val syncReaderAssets = tasks.register<Sync>("syncReaderAssets") {
    group = "build"
    description = "Stage the offline reader and its bundled license notices."
    inputs.files(readerAssets.map { readerDist.file(it) })
    into(layout.buildDirectory.dir("generated/reader-resources"))
    from(readerDist) { into("reader") }
    from(readerDist.file("THIRD-PARTY-NOTICES.txt")) { into("third-party/reader") }
    from(rootProject.files("framework/NOTICE.md", "framework/LICENSE-WebView2-SDK.txt")) {
        into("third-party/kauri")
    }
    doFirst {
        val missing = readerAssets.filterNot { readerDist.file(it).asFile.isFile }
        check(missing.isEmpty()) { "Missing reader-web/dist assets: $missing. Run npm run build in reader-web first." }
    }
}

kotlin {
    linuxX64 {
        // Compose generates Res and its collectors into the compilation even when the
        // resources dependency is Wasm-only. Keep those accessors out of Native tests.
        compilations.configureEach {
            compileTaskProvider.configure {
                exclude("${resourcePackage.replace('.', '/')}/**")
            }
        }
    }
    wasmJs {
        browser {
            commonWebpackConfig {
                outputFileName = "feedreader.js"
                devtool = WebpackDevtool.SOURCE_MAP
            }
        }
        binaries.executable()
    }

    sourceSets {
        commonMain.dependencies {
            api(project(":app:shared"))
            implementation(libs.compose.runtime)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
        }
        wasmJsMain.dependencies {
            implementation(libs.compose.foundation)
            implementation(libs.compose.material3)
            implementation(libs.compose.ui)
            implementation(compose.components.resources)
            implementation(libs.ktor.client.core)
            implementation(libs.ktor.client.js)
            implementation(libs.ktor.client.websockets)
            implementation(libs.kotlinx.rpc.krpc.client)
            implementation(libs.kotlinx.rpc.krpc.ktor.client)
            implementation(libs.kotlinx.rpc.krpc.serialization.json)
            implementation(libs.kotlinx.browser)
        }
        wasmJsMain { resources.srcDir(syncReaderAssets) }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}

compose.resources {
    packageOfResClass = resourcePackage
    generateResClass = always
}

// The build forbids the default Node distribution repository. Use Node/npm on PATH.
listOf(rootProject, project).forEach { nodeProject ->
    nodeProject.plugins.withType<WasmNodeJsPlugin> {
        nodeProject.extensions.configure<WasmNodeJsEnvSpec> { download.set(false) }
    }
}
rootProject.extensions.configure<WasmNpmExtension> {
    lockFileDirectory.set(layout.buildDirectory.dir("npm-lock"))
}
plugins.withType<BinaryenPlugin> {
    // Resolve Binaryen through the existing settings-level Ivy repository.
    extensions.configure<BinaryenEnvSpec> { downloadBaseUrl.unset() }
}

val productionDist = (kotlin.targets.getByName("wasmJs") as KotlinWasmTargetDsl)
    .binaries.single { it.name == "productionExecutable" }.distribution.outputDirectory
configurations.create("webDistributionElements") {
    isCanBeConsumed = true
    isCanBeResolved = false
    outgoing.artifact(productionDist) {
        builtBy("wasmJsBrowserDistribution")
    }
}

val verifyDistributionPaths = tasks.register("verifyDistributionPaths") {
    group = "verification"
    description = "Verify the production web bundle against the loopback server's resource paths and CSP."
    dependsOn("wasmJsBrowserDistribution")
    doLast {
        val root = productionDist.get().asFile
        check(root.isDirectory) { "Missing production distribution: $root" }
        val required = listOf(
            "index.html",
            "feedreader.js",
            "composeResources/$resourcePackage/font/noto_sans_sc.ttf",
            "third-party/kauri/NOTICE.md",
            "third-party/kauri/LICENSE-WebView2-SDK.txt",
            "third-party/fonts/OFL-NotoFonts.txt",
            "third-party/reader/THIRD-PARTY-NOTICES.txt",
        ) + readerAssets.map { "reader/$it" }
        val missing = required.filterNot { root.resolve(it).isFile && root.resolve(it).length() > 0 }
        check(missing.isEmpty()) { "Missing or empty production resources: $missing" }
        val files = root.walkTopDown().filter { it.isFile && it.extension != "map" }.toList()
        check(files.any { it.extension == "wasm" && it.length() > 0 }) { "Missing production Wasm" }
        val allowedSegment = Regex("[a-zA-Z0-9_@.-]+")
        val invalid = files.map { it.relativeTo(root).invariantSeparatorsPath }.filter { path ->
            path.split('/').any { it == "." || it == ".." || !allowedSegment.matches(it) }
        }
        check(invalid.isEmpty()) { "Resource paths rejected by LoopbackFeedServer: $invalid" }

        val index = root.resolve("index.html").readText()
        val scriptStart = Regex("""(?i)<script(?=[\s/>])""")
        val entryScript = Regex("""(?i)<script\s+src="feedreader\.js"\s*>\s*</script\s*>""")
        check(scriptStart.findAll(index).count() == 1 && entryScript.containsMatchIn(index)) {
            "index.html must use only <script src=\"feedreader.js\"></script> (no inline scripts)."
        }
        logger.lifecycle("Verified ${files.size} distribution paths, required assets, and external-only index script.")
    }
}
tasks.matching { it.name == "wasmJsBrowserDistribution" }.configureEach {
    finalizedBy(verifyDistributionPaths)
}
