// SPDX-FileCopyrightText: 2015 - 2024 Rime community
//
// SPDX-License-Identifier: GPL-3.0-or-later

pluginManagement {
    includeBuild("build-logic")
    repositories {
        gradlePluginPortal()
        google()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        mavenLocal()
        maven("https://jitpack.io")
    }
}

val voiceBridgeAndroidDir =
    (providers.gradleProperty("voiceBridgeAndroidDir").orNull ?: System.getenv("VOICE_BRIDGE_ANDROID_DIR"))
        ?.let(::file)
        ?: file("../voice-bridge/clients/android")
if (voiceBridgeAndroidDir.isDirectory) {
    includeBuild(voiceBridgeAndroidDir)
}

rootProject.name = "trime"
include(":app")
include(":codegen")
