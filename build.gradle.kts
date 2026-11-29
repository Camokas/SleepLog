buildscript {
    dependencies {
        // AGP 9 has built-in Kotlin; this pins the Kotlin compiler version it uses.
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.21")
    }
}

plugins {
    id("com.android.application") version "9.5.3" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21" apply false
    id("io.github.takahirom.roborazzi") version "1.79.0" apply false
}
