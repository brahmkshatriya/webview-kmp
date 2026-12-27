import org.gradle.api.GradleException
import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.tasks.Exec
import org.gradle.language.jvm.tasks.ProcessResources
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("multiplatform")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.vanniktech.maven.publish")
}

val composeUiVersion = providers.gradleProperty("composeUiVersion").get()
val coroutinesVersion = providers.gradleProperty("coroutinesVersion").get()
val serializationJsonVersion = providers.gradleProperty("serializationJsonVersion").get()
val metadataOnly = providers.gradleProperty("webviewMetadataOnly").map(String::toBoolean).orElse(false).get()

val hostOs = System.getProperty("os.name").lowercase()
val hostArch = System.getProperty("os.arch").lowercase()
val hostIsLinux = hostOs.contains("linux")
val hostIsWindows = hostOs.contains("windows")
val hostIsMac = hostOs.contains("mac")
val hostIsArm64 = hostArch == "aarch64" || hostArch == "arm64"
val hostIsX64 = hostArch == "amd64" || hostArch == "x86_64"

val jvmBridgeRoot = layout.buildDirectory.dir("generated/jvmNative/native")
val prebuiltNativeDir = providers.environmentVariable("WEBVIEW_KMP_JVM_NATIVE_DIR")

val linuxInteropDir = rootProject.layout.projectDirectory.dir("webview-linux/src/nativeInterop/linux")
val linuxIncludeDir = linuxInteropDir.dir("include")
val windowsInteropDir = rootProject.layout.projectDirectory.dir("webview-windows/src/nativeInterop/windows")
val windowsIncludeDir = windowsInteropDir.dir("include")
val commonNativeIncludeDir = rootProject.layout.projectDirectory.dir("webview-core/src/nativeInterop/common/include")
val macosInteropDir = layout.projectDirectory.dir("src/nativeInterop/macos")
val macosIncludeDir = macosInteropDir.dir("include")

val wpeBridgeSources = listOf(
    "wpe_dynamic_api.cpp",
    "system_webview_wpe.cpp",
    "wpe_webview_render.cpp",
    "wpe_webview_navigation.cpp",
    "wpe_webview_cookies.cpp",
    "wpe_webview_input.cpp",
).map { linuxInteropDir.file(it) }
val wpeBridgeInputs = wpeBridgeSources + listOf(
    linuxInteropDir.file("wpe_dynamic_api.hpp"),
    linuxInteropDir.file("wpe_webview_internal.hpp"),
    linuxIncludeDir.file("system_webview_wpe.h"),
    commonNativeIncludeDir.file("ktn_webview_bridge_common.hpp"),
)

val windowsBridgeSources = listOf(
    "system_webview2.cpp",
    "webview2_navigation.cpp",
    "webview2_render_input.cpp",
    "webview2_cookies.cpp",
).map { windowsInteropDir.file(it) }
val windowsBridgeInputs = windowsBridgeSources + listOf(
    windowsInteropDir.file("webview2_internal.hpp"),
    windowsIncludeDir.file("system_webview2.h"),
    windowsIncludeDir.file("EventToken.h"),
    commonNativeIncludeDir.file("ktn_webview_bridge_common.hpp"),
)

val konanDepsDir = file("${System.getProperty("user.home")}/.konan/dependencies")
val konanMingwSysroot = konanDepsDir.listFiles()
    ?.filter { it.isDirectory && it.name.startsWith("msys2-mingw-w64-x86_64-") }
    ?.maxByOrNull(File::lastModified)
val konanLlvmClang = konanDepsDir.listFiles()
    ?.filter { it.isDirectory && it.name.matches(Regex("llvm-\\d+-x86_64-linux-essentials-.*")) }
    ?.maxByOrNull(File::lastModified)
    ?.resolve("bin/clang++")
    ?.takeIf(File::isFile)

val webView2SdkVersion = providers.gradleProperty("webView2SdkVersion").get()
val webView2SdkDir = rootProject.layout.projectDirectory.dir("webview-windows/build/webview2-sdk/$webView2SdkVersion")

fun jvmWpeBridgeScript(missingMessage: String, outputPath: String): String {
    val quotedSources = wpeBridgeSources.joinToString(" ") { "\"${it.asFile.absolutePath}\"" }
    return """
        set -euo pipefail
        if [[ -z "${'$'}WEBVIEW_KMP_WPE_CXX" || -z "${'$'}WEBVIEW_KMP_WPE_PKG_CONFIG" ]]; then
          echo "$missingMessage" >&2
          exit 2
        fi
        "${'$'}WEBVIEW_KMP_WPE_CXX" -shared -std=c++17 -O2 -fPIC -w -DKTN_WPE_PIXEL_ONLY \
          $("${'$'}WEBVIEW_KMP_WPE_PKG_CONFIG" --cflags wpe-webkit-2.0) \
          -I"${linuxInteropDir.asFile.absolutePath}" \
          -I"${linuxIncludeDir.asFile.absolutePath}" \
          -I"${commonNativeIncludeDir.asFile.absolutePath}" \
          $quotedSources \
          -lpthread \
          -ldl \
          -o "$outputPath"
    """.trimIndent()
}

val buildJvmWpeLinuxX64 = tasks.register<Exec>("buildJvmWpeBridgeLinuxX64") {
    description = "Builds the Linux x86_64 WPE WebKit JNI/JNA shared library for the JVM backend."
    val output = jvmBridgeRoot.map { it.file("linux-x86_64/libwebview_kmp_wpe.so") }
    inputs.files(wpeBridgeInputs)
    outputs.file(output)
    doFirst { output.get().asFile.parentFile.mkdirs() }
    val compiler = providers.environmentVariable("WEBVIEW_KMP_JVM_LINUX_X64_CXX").orNull
        ?: if (hostIsLinux && hostIsX64) "c++" else ""
    val pkgConfig = providers.environmentVariable("WEBVIEW_KMP_JVM_LINUX_X64_PKG_CONFIG").orNull
        ?: if (hostIsLinux && hostIsX64) "pkg-config" else ""
    environment("WEBVIEW_KMP_WPE_CXX", compiler)
    environment("WEBVIEW_KMP_WPE_PKG_CONFIG", pkgConfig)
    commandLine(
        "bash",
        "-lc",
        jvmWpeBridgeScript(
            missingMessage = "Linux x64 JVM WPE bridge requires an x86_64 Linux host or WEBVIEW_KMP_JVM_LINUX_X64_CXX/PKG_CONFIG.",
            outputPath = output.get().asFile.absolutePath,
        ),
    )
}

val buildJvmWpeLinuxArm64 = tasks.register<Exec>("buildJvmWpeBridgeLinuxArm64") {
    description = "Builds the Linux arm64 WPE WebKit JNI/JNA shared library for the JVM backend."
    val output = jvmBridgeRoot.map { it.file("linux-aarch64/libwebview_kmp_wpe.so") }
    inputs.files(wpeBridgeInputs)
    outputs.file(output)
    doFirst { output.get().asFile.parentFile.mkdirs() }
    val compiler = providers.environmentVariable("WEBVIEW_KMP_JVM_LINUX_ARM64_CXX").orNull
        ?: if (hostIsLinux && hostIsArm64) "c++" else ""
    val pkgConfig = providers.environmentVariable("WEBVIEW_KMP_JVM_LINUX_ARM64_PKG_CONFIG").orNull
        ?: if (hostIsLinux && hostIsArm64) "pkg-config" else ""
    environment("WEBVIEW_KMP_WPE_CXX", compiler)
    environment("WEBVIEW_KMP_WPE_PKG_CONFIG", pkgConfig)
    commandLine(
        "bash",
        "-lc",
        jvmWpeBridgeScript(
            missingMessage = "Linux arm64 JVM WPE bridge requires an arm64 Linux host or WEBVIEW_KMP_JVM_LINUX_ARM64_CXX/PKG_CONFIG.",
            outputPath = output.get().asFile.absolutePath,
        ),
    )
}

val buildJvmWebView2WindowsX64 = tasks.register<Exec>("buildJvmWebView2BridgeWindowsX64") {
    description = "Builds the Windows x86_64 WebView2 shared library and copies WebView2Loader.dll for the JVM backend."
    dependsOn(":webview-windows:prepareWebView2Sdk")
    val outputDir = jvmBridgeRoot.map { it.dir("windows-x86_64") }
    val outputDll = outputDir.map { it.file("webview_kmp_webview2.dll") }
    val outputLoader = outputDir.map { it.file("WebView2Loader.dll") }
    inputs.files(windowsBridgeInputs)
    outputs.files(outputDll, outputLoader)
    doFirst {
        outputDir.get().asFile.mkdirs()
        val sdkInclude = webView2SdkDir.dir("include").asFile
        val compilerOverride = providers.environmentVariable("WEBVIEW_KMP_JVM_WINDOWS_X64_CXX").orNull
            ?.trim()?.split(Regex("\\s+"))?.filter(String::isNotBlank)
        val compiler = compilerOverride ?: when {
            hostIsWindows -> listOf("g++")
            hostIsLinux && konanMingwSysroot != null -> {
                val clang = konanLlvmClang?.absolutePath ?: "clang++"
                listOf(
                    clang,
                    "--target=x86_64-w64-windows-gnu",
                    "--sysroot=${konanMingwSysroot.absolutePath}",
                    "-fuse-ld=lld",
                )
            }
            else -> throw GradleException("Set WEBVIEW_KMP_JVM_WINDOWS_X64_CXX or supply WEBVIEW_KMP_JVM_NATIVE_DIR")
        }
        commandLine(
            compiler + listOf(
                "-shared",
                "-std=c++17",
                "-O2",
                "-DUNICODE",
                "-D_UNICODE",
                "-D_WIN32_WINNT=0x0A00",
                "-DKTN_WEBVIEW2_SHARED",
                "-I${windowsInteropDir.asFile.absolutePath}",
                "-I${windowsIncludeDir.asFile.absolutePath}",
                "-I${commonNativeIncludeDir.asFile.absolutePath}",
                "-I${sdkInclude.absolutePath}",
            ) + windowsBridgeSources.map { it.asFile.absolutePath } + listOf(
                "-static",
                "-static-libgcc",
                "-static-libstdc++",
                "-lole32",
                "-loleaut32",
                "-luuid",
                "-lwindowscodecs",
                "-luser32",
                "-lcomctl32",
                "-lshell32",
                "-lgdi32",
                "-Wl,--start-group",
                "-lstdc++",
                "-lgcc_eh",
                "-lgcc",
                "-lwinpthread",
                "-Wl,--end-group",
                "-o",
                outputDll.get().asFile.absolutePath,
            ),
        )
    }
    doLast {
        val loader = webView2SdkDir.file("runtime/x64/WebView2Loader.dll").asFile
        if (!loader.isFile) throw GradleException("Missing WebView2Loader.dll at ${loader.absolutePath}")
        loader.copyTo(outputLoader.get().asFile, overwrite = true)
    }
}

val buildJvmMacosBridges = listOf("X64" to "x86_64", "Arm64" to "aarch64").map { target ->
    val suffix = target.first
    val arch = target.second
    tasks.register<Exec>("buildJvmMacosBridge$suffix") {
        description = "Builds the macOS $arch WKWebView dylib bridge for the JVM backend."
        val output = jvmBridgeRoot.map { it.file("macos-$arch/libwebview_kmp_macos.dylib") }
        inputs.files(
            macosInteropDir.file("system_webview_macos.m"),
            macosIncludeDir.file("system_webview_macos.h"),
        )
        outputs.file(output)
        doFirst {
            output.get().asFile.parentFile.mkdirs()
            val compiler = providers.environmentVariable("WEBVIEW_KMP_JVM_MACOS_${suffix.uppercase()}_CC").orNull
                ?.trim()?.split(Regex("\\s+"))?.filter(String::isNotBlank)
                ?: listOf("xcrun", "--sdk", "macosx", "clang")
            val clangArch = if (arch == "aarch64") "arm64" else arch
            commandLine(
                compiler + listOf(
                    "-dynamiclib",
                    "-O2",
                    "-fobjc-arc",
                    "-arch", clangArch,
                    "-mmacosx-version-min=11.0",
                    "-I${macosIncludeDir.asFile.absolutePath}",
                    macosInteropDir.file("system_webview_macos.m").asFile.absolutePath,
                    "-framework", "Foundation",
                    "-framework", "AppKit",
                    "-framework", "WebKit",
                    "-framework", "CoreGraphics",
                    "-Wl,-install_name,@rpath/libwebview_kmp_macos.dylib",
                    "-o", output.get().asFile.absolutePath,
                ),
            )
        }
    }
}

kotlin {
    explicitApi()
    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    sourceSets {
        jvmMain.dependencies {
            api(project(":webview-core"))
            api("org.jetbrains.compose.ui:ui:$composeUiVersion")
            implementation("net.java.dev.jna:jna:5.17.0")
            implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:$serializationJsonVersion")
        }
        jvmTest.dependencies {
            implementation(kotlin("test"))
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:$coroutinesVersion")
        }
    }
}

tasks.named<ProcessResources>("jvmProcessResources") {
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    val prebuilt = prebuiltNativeDir.orNull?.takeIf(String::isNotBlank)
    if (prebuilt != null) {
        from(prebuilt) { into("native") }
    }
    if (!metadataOnly) {
        from(jvmBridgeRoot) { into("native") }
        val hasPrebuilt = { relative: String -> prebuilt != null && File(prebuilt, relative).isFile }
        if (hostIsLinux && hostIsX64 && !hasPrebuilt("linux-x86_64/libwebview_kmp_wpe.so")) {
            dependsOn(buildJvmWpeLinuxX64)
        }
        if (hostIsLinux && hostIsArm64 && !hasPrebuilt("linux-aarch64/libwebview_kmp_wpe.so")) {
            dependsOn(buildJvmWpeLinuxArm64)
        }
        if ((hostIsWindows || (hostIsLinux && konanMingwSysroot != null)) &&
            !hasPrebuilt("windows-x86_64/webview_kmp_webview2.dll")
        ) {
            dependsOn(buildJvmWebView2WindowsX64)
        }
        if (hostIsMac) {
            if (!hasPrebuilt("macos-x86_64/libwebview_kmp_macos.dylib")) dependsOn(buildJvmMacosBridges[0])
            if (!hasPrebuilt("macos-aarch64/libwebview_kmp_macos.dylib")) dependsOn(buildJvmMacosBridges[1])
        }
    }
}
