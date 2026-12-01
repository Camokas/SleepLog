import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("io.github.takahirom.roborazzi")
}

// Release signing key lives in /keystore (not in git). Keep it: Android only lets you update
// an installed app (without losing its data) if the new APK is signed with the same key.
val keystoreDir = rootProject.file("keystore")
val keystoreProps = Properties().apply {
    val f = keystoreDir.resolve("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "dev.sleeplog"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }
    buildToolsVersion = "37.0.0"

    defaultConfig {
        // Changed in 1.1.0 together with the signing key, so that it installs next to 1.0.0
        // and the log can be moved across before the old app is removed.
        applicationId = "io.github.camokas.sleeplog"
        minSdk = 26
        targetSdk = 36
        versionCode = 2
        versionName = "1.1.0"
        // Optional App key of a Dropbox app (a public identifier, not a secret).
        // Without it the key is typed in on the sync screen.
        val dropboxKey = providers.gradleProperty("sleeplog.dropboxAppKey").getOrElse("")
        require(dropboxKey.matches(Regex("[A-Za-z0-9]*"))) { "sleeplog.dropboxAppKey must be letters and digits" }
        buildConfigField("String", "DROPBOX_APP_KEY", "\"$dropboxKey\"")
    }

    androidResources {
        localeFilters += listOf("ru", "en")
    }

    signingConfigs {
        if (keystoreProps.isNotEmpty()) {
            create("release") {
                storeFile = keystoreDir.resolve(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources.excludes += setOf("/META-INF/{AL2.0,LGPL2.1}", "DebugProbesKt.bin", "kotlin-tooling-metadata.json")
    }

    dependenciesInfo {
        includeInApk = false
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all {
                // With a project-local toolchain, keep Robolectric's downloads inside it too.
                val toolchain = rootProject.file(".toolchain")
                if (toolchain.isDirectory) {
                    it.systemProperty("user.home", toolchain.resolve("user-home").absolutePath)
                }
                it.systemProperty("robolectric.graphicsMode", "NATIVE")
                it.systemProperty("robolectric.pixelCopyRenderMode", "hardware")
                it.maxHeapSize = "2g"
            }
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.11.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.animation:animation")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    // Installs the Compose baseline profiles for side-loaded APKs (smoother first runs).
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")

    testImplementation(composeBom)
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("androidx.test:core:1.7.0")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    testImplementation("io.github.takahirom.roborazzi:roborazzi:1.79.0")
    testImplementation("io.github.takahirom.roborazzi:roborazzi-compose:1.79.0")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
