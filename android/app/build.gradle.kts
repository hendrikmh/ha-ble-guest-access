plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "dev.bleguestaccess.app"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        // Published builds set their own ID and build number as properties, for
        // example in ~/.gradle/gradle.properties. They stay out of the repository.
        applicationId = providers.gradleProperty("GUEST_ACCESS_APPLICATION_ID")
            .getOrElse("dev.bleguestaccess.app")
        // Android 8. Fire OS 7 is Android 9, Fire OS 8 is Android 11.
        minSdk = 26
        targetSdk = 37
        versionCode = providers.gradleProperty("GUEST_ACCESS_VERSION_CODE").getOrElse("1").toInt()
        versionName = "1.0"
    }

    // Set the four GUEST_ACCESS_ properties, for example in
    // ~/.gradle/gradle.properties, to build a signed release.
    val keystore = providers.gradleProperty("GUEST_ACCESS_KEYSTORE").orNull
    if (keystore != null) {
        signingConfigs.create("release") {
            storeFile = file(keystore)
            storePassword = providers.gradleProperty("GUEST_ACCESS_KEYSTORE_PASSWORD").get()
            keyAlias = providers.gradleProperty("GUEST_ACCESS_KEY_ALIAS").get()
            keyPassword = providers.gradleProperty("GUEST_ACCESS_KEY_PASSWORD").get()
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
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

    packaging.resources.excludes += listOf(
        "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
        // Tables for post-quantum algorithms, which the app does not use.
        "org/bouncycastle/pqc/**",
    )

    testOptions.unitTests {
        isIncludeAndroidResources = true
        // For the log in tests that need nothing else from Android.
        isReturnDefaultValues = true
        all {
            it.systemProperty("vectors", rootDir.resolve("../protocol/vectors.json").path)
            providers.gradleProperty("screenshots").orNull
                ?.let { folder -> it.systemProperty("screenshots", folder) }
            it.maxHeapSize = "2g"
        }
    }
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.activity.compose)
    implementation(libs.bouncycastle)
    implementation(libs.camera.camera2)
    implementation(libs.camera.view)
    implementation(libs.compose.material3)
    implementation(libs.core.ktx)
    implementation(libs.coroutines.android)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.serialization.json)
    implementation(libs.zxing)

    debugImplementation(libs.compose.ui.test.manifest)

    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
}
