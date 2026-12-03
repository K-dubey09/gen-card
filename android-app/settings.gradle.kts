/*
 * GenCard Mobile — fully offline Android app for the GenCard project.
 *
 * Self-contained Gradle project: this folder can be copied verbatim into any
 * other repository (or opened directly in Android Studio) and it will build
 * on its own — nothing here references code outside this directory.
 */
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // Tesseract4Android (OCR engine + native libs) is published on JitPack
        // under its custom group id — see the README of adaptech-cz/Tesseract4Android.
        maven { url = uri("https://jitpack.io") }
    }
}

rootProject.name = "GenCard Mobile"
include(":app")
