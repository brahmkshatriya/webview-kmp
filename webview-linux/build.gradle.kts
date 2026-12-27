plugins {
    kotlin("multiplatform")
    id("org.jetbrains.kotlin.plugin.compose")
    id("dev.brahmkshatriya.compose")
    id("com.vanniktech.maven.publish")
}

val composeNativeVersion = providers.gradleProperty("composeNativeVersion").get()
val waylandAppViewVersion = providers.gradleProperty("waylandAppViewVersion").get()
val serializationJsonVersion = providers.gradleProperty("serializationJsonVersion").get()
val metadataOnly = providers.gradleProperty("webviewMetadataOnly").map(String::toBoolean).orElse(false).get()
val linuxInteropDir = layout.projectDirectory.dir("src/nativeInterop/linux")
val linuxInteropIncludeDir = linuxInteropDir.dir("include")
val commonNativeIncludeDir = rootProject.layout.projectDirectory.dir("webview-core/src/nativeInterop/common/include")
val wpeBridgeSources = listOf(
    "wpe_dynamic_api.cpp",
    "system_webview_wpe.cpp",
    "wpe_webview_render.cpp",
    "wpe_webview_navigation.cpp",
    "wpe_webview_cookies.cpp",
    "wpe_webview_input.cpp",
)
val wpeBridgeSourceFiles = wpeBridgeSources.map { linuxInteropDir.file(it) }
val wpeBridgeHeaders = listOf(
    linuxInteropDir.file("wpe_dynamic_api.hpp"),
    linuxInteropDir.file("wpe_webview_internal.hpp"),
    linuxInteropIncludeDir.file("system_webview_wpe.h"),
    commonNativeIncludeDir.file("ktn_webview_bridge_common.hpp"),
)
val hostArchitecture = System.getProperty("os.arch").lowercase()
val hostIsX64 = hostArchitecture == "amd64" || hostArchitecture == "x86_64"
val hostIsArm64 = hostArchitecture == "aarch64" || hostArchitecture == "arm64"
val konanDependenciesDir = file("${System.getProperty("user.home")}/.konan/dependencies")
val linuxArm64CrossToolchain =
    konanDependenciesDir.listFiles()
        ?.filter { it.isDirectory && it.name.startsWith("aarch64-unknown-linux-gnu-gcc-") }
        ?.maxByOrNull(File::lastModified)
val linuxX64BridgeDir = layout.buildDirectory.dir("native-bridge/linuxX64")
val linuxX64BridgeObjects = wpeBridgeSources.map { name ->
    linuxX64BridgeDir.map { it.file(name.removeSuffix(".cpp") + ".o") }
}
val linuxX64BridgeArchive = linuxX64BridgeDir.map { it.file("libwebview-kmp-wpe.a") }
val linuxArm64BridgeDir = layout.buildDirectory.dir("native-bridge/linuxArm64")
val linuxArm64BridgeObjects = wpeBridgeSources.map { name ->
    linuxArm64BridgeDir.map { it.file(name.removeSuffix(".cpp") + ".o") }
}
val linuxArm64BridgeArchive = linuxArm64BridgeDir.map { it.file("libwebview-kmp-wpe.a") }
val linuxArm64HeaderOverlay = linuxArm64BridgeDir.map { it.dir("include-overlay") }

fun wpeCompileScript(
    missingMessage: String,
    outputDir: File,
    withHeaderOverlay: Boolean = false,
): String {
    val header = """
        set -euo pipefail
        if [[ -z "${'$'}WEBVIEW_KMP_WPE_CXX" || -z "${'$'}WEBVIEW_KMP_WPE_PKG_CONFIG" ]]; then
          echo "$missingMessage" >&2
          exit 2
        fi
        extra_headers=()
    """.trimIndent()
    val overlaySetup = if (withHeaderOverlay) {
        """
            if [[ -n "${'$'}WEBVIEW_KMP_WPE_HEADER_OVERLAY" ]]; then
              rm -rf "${'$'}WEBVIEW_KMP_WPE_HEADER_OVERLAY"
              mkdir -p "${'$'}WEBVIEW_KMP_WPE_HEADER_OVERLAY"
              for directory in EGL GL KHR SDL3 xkbcommon; do
                ln -s "/usr/include/${'$'}directory" "${'$'}WEBVIEW_KMP_WPE_HEADER_OVERLAY/${'$'}directory"
              done
              extra_headers+=("-I${'$'}WEBVIEW_KMP_WPE_HEADER_OVERLAY")
            fi
        """.trimIndent()
    } else {
        null
    }
    val pkgFlagsLine = """
        read -r -a pkg_cflags <<< "$("${'$'}WEBVIEW_KMP_WPE_PKG_CONFIG" --cflags wpe-webkit-2.0)"
    """.trimIndent()
    val compileSteps = wpeBridgeSources.map { sourceName ->
        val srcPath = linuxInteropDir.file(sourceName).asFile.absolutePath
        val objPath = outputDir.resolve(sourceName.removeSuffix(".cpp") + ".o").absolutePath
        """
            "${'$'}WEBVIEW_KMP_WPE_CXX" -std=c++17 -O2 -fPIC -w \
              "${'$'}{pkg_cflags[@]+"${'$'}{pkg_cflags[@]}"}" \
              "${'$'}{extra_headers[@]+"${'$'}{extra_headers[@]}"}" \
              -I"${linuxInteropDir.asFile.absolutePath}" \
              -I"${linuxInteropIncludeDir.asFile.absolutePath}" \
              -I"${commonNativeIncludeDir.asFile.absolutePath}" \
              -c "$srcPath" \
              -o "$objPath"
        """.trimIndent()
    }
    return (listOfNotNull(header, overlaySetup, pkgFlagsLine) + compileSteps).joinToString("\n")
}

fun wpeArchiveScript(
    missingMessage: String,
    archiveFile: File,
    objectFiles: List<File>,
): String {
    val quotedObjects = objectFiles.joinToString(" ") { "\"${it.absolutePath}\"" }
    return """
        set -euo pipefail
        if [[ -z "${'$'}WEBVIEW_KMP_WPE_AR" ]]; then
          echo "$missingMessage" >&2
          exit 2
        fi
        rm -f "${archiveFile.absolutePath}"
        "${'$'}WEBVIEW_KMP_WPE_AR" rcs "${archiveFile.absolutePath}" $quotedObjects
    """.trimIndent()
}

val compileLinuxX64WpeBridge = tasks.register<Exec>("compileLinuxX64WpeBridge") {
    description = "Compiles the Linux x86_64 WPE WebKit native C++ bridge objects."
    inputs.files(wpeBridgeSourceFiles + wpeBridgeHeaders)
    outputs.files(linuxX64BridgeObjects)
    doFirst { linuxX64BridgeDir.get().asFile.mkdirs() }
    val compiler =
        providers.environmentVariable("WEBVIEW_KMP_LINUX_X64_CXX").orNull
            ?: if (hostIsX64) "c++" else ""
    val pkgConfig =
        providers.environmentVariable("WEBVIEW_KMP_LINUX_X64_PKG_CONFIG").orNull
            ?: if (hostIsX64) "pkg-config" else ""
    environment("WEBVIEW_KMP_WPE_CXX", compiler)
    environment("WEBVIEW_KMP_WPE_PKG_CONFIG", pkgConfig)
    commandLine(
        "bash",
        "-lc",
        wpeCompileScript(
            missingMessage = "linuxX64 WPE requires an x86_64 Linux host, or WEBVIEW_KMP_LINUX_X64_CXX and WEBVIEW_KMP_LINUX_X64_PKG_CONFIG for a configured cross-toolchain.",
            outputDir = linuxX64BridgeDir.get().asFile,
        ),
    )
}

val archiveLinuxX64WpeBridge = tasks.register<Exec>("archiveLinuxX64WpeBridge") {
    description = "Archives the Linux x86_64 WPE WebKit native C++ bridge static library."
    dependsOn(compileLinuxX64WpeBridge)
    inputs.files(linuxX64BridgeObjects)
    outputs.file(linuxX64BridgeArchive)
    doFirst { linuxX64BridgeDir.get().asFile.mkdirs() }
    val archiver =
        providers.environmentVariable("WEBVIEW_KMP_LINUX_X64_AR").orNull
            ?: if (hostIsX64) "ar" else ""
    environment("WEBVIEW_KMP_WPE_AR", archiver)
    commandLine(
        "bash",
        "-lc",
        wpeArchiveScript(
            missingMessage = "linuxX64 WPE requires WEBVIEW_KMP_LINUX_X64_AR when cross-compiling.",
            archiveFile = linuxX64BridgeArchive.get().asFile,
            objectFiles = linuxX64BridgeObjects.map { it.get().asFile },
        ),
    )
}

val compileLinuxArm64WpeBridge = tasks.register<Exec>("compileLinuxArm64WpeBridge") {
    description = "Compiles the Linux arm64 WPE WebKit native C++ bridge objects."
    inputs.files(wpeBridgeSourceFiles + wpeBridgeHeaders)
    outputs.files(linuxArm64BridgeObjects)
    doFirst { linuxArm64BridgeDir.get().asFile.mkdirs() }
    val compilerOverride = providers.environmentVariable("WEBVIEW_KMP_LINUX_ARM64_CXX").orNull
    val pkgConfigOverride = providers.environmentVariable("WEBVIEW_KMP_LINUX_ARM64_PKG_CONFIG").orNull
    val useKonanCrossCompiler = !hostIsArm64 && compilerOverride == null && pkgConfigOverride == null
    val compiler =
        compilerOverride
            ?: if (hostIsArm64) {
                "c++"
            } else {
                linuxArm64CrossToolchain
                    ?.resolve("bin/aarch64-unknown-linux-gnu-g++")
                    ?.absolutePath
                    .orEmpty()
            }
    val pkgConfig = pkgConfigOverride ?: if (hostIsArm64 || useKonanCrossCompiler) "pkg-config" else ""
    environment("WEBVIEW_KMP_WPE_CXX", compiler)
    environment("WEBVIEW_KMP_WPE_PKG_CONFIG", pkgConfig)
    environment(
        "WEBVIEW_KMP_WPE_HEADER_OVERLAY",
        if (useKonanCrossCompiler) linuxArm64HeaderOverlay.get().asFile.absolutePath else "",
    )
    commandLine(
        "bash",
        "-lc",
        wpeCompileScript(
            missingMessage = "linuxArm64 WPE requires an ARM64 Linux host, or WEBVIEW_KMP_LINUX_ARM64_CXX and WEBVIEW_KMP_LINUX_ARM64_PKG_CONFIG for a configured cross-toolchain.",
            outputDir = linuxArm64BridgeDir.get().asFile,
            withHeaderOverlay = true,
        ),
    )
}

val archiveLinuxArm64WpeBridge = tasks.register<Exec>("archiveLinuxArm64WpeBridge") {
    description = "Archives the Linux arm64 WPE WebKit native C++ bridge static library."
    dependsOn(compileLinuxArm64WpeBridge)
    inputs.files(linuxArm64BridgeObjects)
    outputs.file(linuxArm64BridgeArchive)
    doFirst { linuxArm64BridgeDir.get().asFile.mkdirs() }
    val archiver =
        providers.environmentVariable("WEBVIEW_KMP_LINUX_ARM64_AR").orNull
            ?: if (hostIsArm64) {
                "ar"
            } else {
                linuxArm64CrossToolchain
                    ?.resolve("bin/aarch64-unknown-linux-gnu-ar")
                    ?.absolutePath
                    .orEmpty()
            }
    environment("WEBVIEW_KMP_WPE_AR", archiver)
    commandLine(
        "bash",
        "-lc",
        wpeArchiveScript(
            missingMessage = "linuxArm64 WPE requires WEBVIEW_KMP_LINUX_ARM64_AR when cross-compiling.",
            archiveFile = linuxArm64BridgeArchive.get().asFile,
            objectFiles = linuxArm64BridgeObjects.map { it.get().asFile },
        ),
    )
}

kotlin {
    explicitApi()
    linuxX64 {
        compilations.getByName("main") {
            cinterops.create("systemWpe") {
                defFile(linuxInteropDir.file("system-webview-wpe.def").asFile)
                header(linuxInteropIncludeDir.file("system_webview_wpe.h").asFile)
                includeDirs(linuxInteropIncludeDir.asFile)
                packageName("dev.brahmkshatriya.webview.internal.wpe")
                if (!metadataOnly) {
                    extraOpts(
                        "-libraryPath", linuxX64BridgeDir.get().asFile.absolutePath,
                        "-staticLibrary", "libwebview-kmp-wpe.a",
                    )
                }
            }
        }
    }
    linuxArm64 {
        compilations.getByName("main") {
            cinterops.create("systemWpe") {
                defFile(linuxInteropDir.file("system-webview-wpe.def").asFile)
                header(linuxInteropIncludeDir.file("system_webview_wpe.h").asFile)
                includeDirs(linuxInteropIncludeDir.asFile)
                packageName("dev.brahmkshatriya.webview.internal.wpe")
                if (!metadataOnly) {
                    extraOpts(
                        "-libraryPath", linuxArm64BridgeDir.get().asFile.absolutePath,
                        "-staticLibrary", "libwebview-kmp-wpe.a",
                    )
                }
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
        linuxX64Main {
            kotlin.srcDir("src/linuxMain/kotlin")
            dependencies {
                api(project(":webview-core"))
                implementation("dev.brahmkshatriya.wayland:wayland-appview:$waylandAppViewVersion")
                implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:$serializationJsonVersion")
            }
        }
        linuxArm64Main {
            kotlin.srcDir("src/linuxMain/kotlin")
            dependencies {
                api(project(":webview-core"))
                implementation("dev.brahmkshatriya.wayland:wayland-appview:$waylandAppViewVersion")
                implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:$serializationJsonVersion")
            }
        }
        linuxX64Test.dependencies {
            implementation(kotlin("test"))
        }
    }
}

tasks.matching { it.name == "cinteropSystemWpeLinuxX64" }.configureEach {
    if (!metadataOnly) dependsOn(archiveLinuxX64WpeBridge)
}

tasks.matching { it.name == "cinteropSystemWpeLinuxArm64" }.configureEach {
    if (!metadataOnly) dependsOn(archiveLinuxArm64WpeBridge)
}
