@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)

plugins {
    kotlin("multiplatform")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.vanniktech.maven.publish")
}

val composeUiVersion = providers.gradleProperty("composeUiVersion").get()
val kotlinxBrowserVersion = providers.gradleProperty("kotlinxBrowserVersion").get()

kotlin {
    explicitApi()
    wasmJs { browser() }
    sourceSets {
        wasmJsMain.dependencies {
            api(project(":webview-core"))
            api("org.jetbrains.compose.ui:ui:$composeUiVersion")
            implementation("org.jetbrains.kotlinx:kotlinx-browser:$kotlinxBrowserVersion")
        }
    }
}
