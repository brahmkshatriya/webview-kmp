@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi::class)

import org.gradle.api.GradleException
import org.gradle.api.publish.maven.MavenPublication
import org.gradle.api.tasks.Copy
import org.gradle.api.tasks.Exec
import java.net.URI
import java.security.MessageDigest
import java.util.zip.ZipFile

plugins {
    kotlin("multiplatform")
    id("org.jetbrains.kotlin.plugin.compose")
    id("dev.brahmkshatriya.compose")
    id("com.vanniktech.maven.publish")
}

val composeNativeVersion = providers.gradleProperty("composeNativeVersion").get()
val webView2SdkVersion = providers.gradleProperty("webView2SdkVersion").get()
val serializationJsonVersion = providers.gradleProperty("serializationJsonVersion").get()
val webView2SdkPackage = providers.gradleProperty("webView2SdkPackage")
val webView2SdkDir = layout.buildDirectory.dir("webview2-sdk/$webView2SdkVersion")
val webView2IncludeDir = webView2SdkDir.map { it.dir("include") }
val webView2LoaderDll = webView2SdkDir.map { it.file("runtime/x64/WebView2Loader.dll") }
val webView2License = webView2SdkDir.map { it.file("runtime/LICENSE.txt") }
val windowsInteropDir = layout.projectDirectory.dir("src/nativeInterop/windows")
val windowsInteropIncludeDir = windowsInteropDir.dir("include")
val commonNativeIncludeDir = rootProject.layout.projectDirectory.dir("webview-core/src/nativeInterop/common/include")
val windowsBridgeDir = layout.buildDirectory.dir("native-bridge/mingwX64")
val windowsBridgeSources = listOf(
    "system_webview2.cpp",
    "webview2_navigation.cpp",
    "webview2_render_input.cpp",
    "webview2_cookies.cpp",
)
val windowsBridgeHeaders = listOf(
    windowsInteropDir.file("webview2_internal.hpp"),
    windowsInteropIncludeDir.file("system_webview2.h"),
    windowsInteropIncludeDir.file("EventToken.h"),
    commonNativeIncludeDir.file("ktn_webview_bridge_common.hpp"),
)
val windowsBridgeObjects = windowsBridgeSources.map { sourceName ->
    windowsBridgeDir.map { it.file(sourceName.removeSuffix(".cpp") + ".o") }
}
val embeddedWebView2LoaderSource = windowsBridgeDir.map { it.file("embedded_webview2_loader.cpp") }
val embeddedWebView2LoaderObject = windowsBridgeDir.map { it.file("embedded_webview2_loader.o") }
val allWindowsBridgeObjects = windowsBridgeObjects + listOf(embeddedWebView2LoaderObject)
val windowsBridgeArchive = windowsBridgeDir.map { it.file("libktnative-webview2.a") }

val prepareWebView2Sdk = tasks.register("prepareWebView2Sdk") {
    group = "build setup"
    description = "Obtains WebView2 SDK headers and the x64 loader DLL, not a browser runtime."
    outputs.files(
        webView2IncludeDir.map { it.file("WebView2.h") },
        webView2IncludeDir.map { it.file("WebView2EnvironmentOptions.h") },
        webView2LoaderDll,
        webView2License,
    )
    doLast {
        val sdkRoot = webView2SdkDir.get().asFile
        val packageFile = webView2SdkPackage.orNull?.let(::file)
            ?: sdkRoot.resolve("Microsoft.Web.WebView2.$webView2SdkVersion.nupkg")
        if (!packageFile.isFile) {
            packageFile.parentFile.mkdirs()
            URI("https://www.nuget.org/api/v2/package/Microsoft.Web.WebView2/$webView2SdkVersion")
                .toURL().openStream().use { input -> packageFile.outputStream().use(input::copyTo) }
        }

        fun extract(entryName: String, destination: File) {
            destination.parentFile.mkdirs()
            ZipFile(packageFile).use { archive ->
                val entry = archive.getEntry(entryName)
                    ?: throw GradleException("$entryName is missing from ${packageFile.name}")
                archive.getInputStream(entry).use { input -> destination.outputStream().use(input::copyTo) }
            }
        }

        extract("build/native/include/WebView2.h", webView2IncludeDir.get().file("WebView2.h").asFile)
        extract("build/native/include/WebView2EnvironmentOptions.h", webView2IncludeDir.get().file("WebView2EnvironmentOptions.h").asFile)
        extract("build/native/x64/WebView2Loader.dll", webView2LoaderDll.get().asFile)
        extract("LICENSE.txt", webView2License.get().asFile)
    }
}

val generateEmbeddedWebView2Loader = tasks.register("generateEmbeddedWebView2Loader") {
    description = "Generates a C++ translation unit embedding WebView2Loader.dll for automatic extraction."
    dependsOn(prepareWebView2Sdk)
    inputs.file(webView2LoaderDll)
    inputs.property("webView2SdkVersion", webView2SdkVersion)
    outputs.file(embeddedWebView2LoaderSource)
    doLast {
        val bytes = webView2LoaderDll.get().asFile.readBytes()
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val hashPrefix = digest.take(6).joinToString("") { b -> "%02x".format(b.toInt() and 0xff) }
        val tag = "$webView2SdkVersion-$hashPrefix"
        val out = embeddedWebView2LoaderSource.get().asFile
        out.parentFile.mkdirs()
        out.bufferedWriter().use { writer ->
            writer.appendLine("#include <cstddef>")
            writer.appendLine("#include <cstdint>")
            writer.appendLine()
            writer.appendLine("namespace ktn::webview2 {")
            writer.appendLine("extern const wchar_t kEmbeddedWebView2LoaderTag[] = L\"$tag\";")
            writer.appendLine("extern const std::uint8_t kEmbeddedWebView2LoaderBytes[] = {")
            val hexChars = "0123456789abcdef"
            val line = StringBuilder(96)
            for (index in bytes.indices) {
                if (index % 16 == 0) line.append("    ")
                val value = bytes[index].toInt() and 0xff
                line.append("0x").append(hexChars[value ushr 4]).append(hexChars[value and 0x0f])
                if (index + 1 < bytes.size) line.append(',')
                if (index % 16 == 15 || index + 1 == bytes.size) {
                    writer.appendLine(line)
                    line.setLength(0)
                } else {
                    line.append(' ')
                }
            }
            writer.appendLine("};")
            writer.appendLine("extern const std::size_t kEmbeddedWebView2LoaderSize = ${bytes.size}u;")
            writer.appendLine("} // namespace ktn::webview2")
        }
    }
}

val compileWindowsWebView2BridgeUnits = windowsBridgeSources.zip(windowsBridgeObjects).map { (sourceName, objectFile) ->
    val unitSuffix = sourceName
        .removeSuffix(".cpp")
        .split('_')
        .joinToString("") { part -> part.replaceFirstChar(Char::uppercase) }
    val sourceFile = windowsInteropDir.file(sourceName)
    tasks.register<Exec>("compileWindowsWebView2Bridge$unitSuffix") {
        description = "Compiles $sourceName for the Windows WebView2 mingwX64 bridge."
        dependsOn(prepareWebView2Sdk)
        inputs.files(
            listOf(sourceFile) + windowsBridgeHeaders + listOf(webView2IncludeDir.map { it.file("WebView2.h") }),
        )
        outputs.file(objectFile)
        doFirst {
            windowsBridgeDir.get().asFile.mkdirs()
            val dependencies = file("${System.getProperty("user.home")}/.konan/dependencies")
            val sysroot = dependencies.listFiles()
                ?.filter { it.isDirectory && it.name.startsWith("msys2-mingw-w64-x86_64-") }
                ?.maxByOrNull(File::lastModified)
                ?: throw GradleException("Kotlin/Native MinGW sysroot was not found under $dependencies")
            commandLine(
                "clang++", "--target=x86_64-pc-windows-gnu", "--sysroot=${sysroot.absolutePath}",
                "-std=c++17", "-O2", "-DUNICODE", "-D_UNICODE", "-D_WIN32_WINNT=0x0A00",
                "-DKTN_WEBVIEW2_EMBEDDED_LOADER",
                "-I${windowsInteropDir.asFile.absolutePath}",
                "-I${windowsInteropIncludeDir.asFile.absolutePath}",
                "-I${commonNativeIncludeDir.asFile.absolutePath}",
                "-I${webView2IncludeDir.get().asFile.absolutePath}",
                "-c", sourceFile.asFile.absolutePath,
                "-o", objectFile.get().asFile.absolutePath,
            )
        }
    }
}

val compileEmbeddedWebView2Loader = tasks.register<Exec>("compileEmbeddedWebView2Loader") {
    description = "Compiles the embedded WebView2Loader.dll bytes object for mingwX64."
    dependsOn(generateEmbeddedWebView2Loader)
    inputs.file(embeddedWebView2LoaderSource)
    outputs.file(embeddedWebView2LoaderObject)
    doFirst {
        windowsBridgeDir.get().asFile.mkdirs()
        val dependencies = file("${System.getProperty("user.home")}/.konan/dependencies")
        val sysroot = dependencies.listFiles()
            ?.filter { it.isDirectory && it.name.startsWith("msys2-mingw-w64-x86_64-") }
            ?.maxByOrNull(File::lastModified)
            ?: throw GradleException("Kotlin/Native MinGW sysroot was not found under $dependencies")
        commandLine(
            "clang++", "--target=x86_64-pc-windows-gnu", "--sysroot=${sysroot.absolutePath}",
            "-std=c++17", "-O2",
            "-c", embeddedWebView2LoaderSource.get().asFile.absolutePath,
            "-o", embeddedWebView2LoaderObject.get().asFile.absolutePath,
        )
    }
}

val compileWindowsWebView2Bridge = tasks.register("compileWindowsWebView2Bridge") {
    description = "Compiles all Windows WebView2 native C++ bridge objects for mingwX64."
    dependsOn(compileWindowsWebView2BridgeUnits, compileEmbeddedWebView2Loader)
}

val archiveWindowsWebView2Bridge = tasks.register<Exec>("archiveWindowsWebView2Bridge") {
    description = "Archives the Windows WebView2 native C++ bridge static library for mingwX64."
    dependsOn(compileWindowsWebView2Bridge)
    inputs.files(allWindowsBridgeObjects)
    outputs.file(windowsBridgeArchive)
    doFirst {
        windowsBridgeDir.get().asFile.mkdirs()
        val archiveFile = windowsBridgeArchive.get().asFile
        archiveFile.delete()
        commandLine(
            listOf("llvm-ar", "rcs", archiveFile.absolutePath) +
                allWindowsBridgeObjects.map { it.get().asFile.absolutePath },
        )
    }
}

tasks.register<Copy>("copyWindowsWebView2Loader") {
    dependsOn(prepareWebView2Sdk)
    group = "distribution"
    description = "Copies WebView2Loader.dll for placement beside a Windows executable."
    from(webView2LoaderDll)
    from(webView2License) { rename { "WebView2-LICENSE.txt" } }
    into(layout.buildDirectory.dir("windows-runtime"))
}

kotlin {
    explicitApi()
    mingwX64 {
        compilations.getByName("main") {
            cinterops.create("systemWebView2") {
                defFile(windowsInteropDir.file("system-webview2.def").asFile)
                header(windowsInteropIncludeDir.file("system_webview2.h").asFile)
                includeDirs(windowsInteropIncludeDir.asFile)
                packageName("dev.brahmkshatriya.webview.internal.webview2")
                extraOpts(
                    "-libraryPath", windowsBridgeDir.get().asFile.absolutePath,
                    "-staticLibrary", "libktnative-webview2.a",
                )
            }
        }
    }
    sourceSets {
        getByName("desktopNativeMain") {
            dependencies {
                api("dev.brahmkshatriya.compose.ui:ui:$composeNativeVersion")
                implementation("dev.brahmkshatriya.compose.desktop:desktop-native:$composeNativeVersion")
            }
        }
        mingwX64Main.dependencies {
            api(project(":webview-core"))
            implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:$serializationJsonVersion")
        }
    }
}

publishing {
    publications.withType<MavenPublication>().configureEach {
        if (name == "mingwX64") {
            artifact(webView2LoaderDll) {
                classifier = "webview2-loader"
                extension = "dll"
                builtBy(prepareWebView2Sdk)
            }
            artifact(webView2License) {
                classifier = "webview2-license"
                extension = "txt"
                builtBy(prepareWebView2Sdk)
            }
        }
    }
}

tasks.matching { it.name == "cinteropSystemWebView2MingwX64" }.configureEach {
    dependsOn(archiveWindowsWebView2Bridge)
}
