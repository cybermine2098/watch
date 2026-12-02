plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    // Must match the watch app (wear/): the Data Layer only connects apps with the same package and signing key.
    namespace = "com.olive.controller"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.olive.controller"
        minSdk = 33
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"
    }

    buildTypes {
        release {
            // Sideloaded personal app, signed with the same debug key as the watch app (required for the Data Layer).
            signingConfig = signingConfigs.getByName("debug")
            optimization {
                enable = true
                packageScope = setOf("androidx.**")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(project(":shared"))
    implementation(platform(libs.compose.bom))
    implementation(libs.activity.compose)
    implementation(libs.phone.material3)
    implementation(libs.phone.material.icons)
    implementation(libs.phone.foundation)
    implementation(libs.ui)
    implementation(libs.ui.graphics)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.lifecycle.service)
    implementation(libs.datastore.preferences)
    implementation(libs.play.services.wearable)
    implementation(libs.fragment)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.coroutines.play.services)
    debugImplementation(libs.ui.tooling)
    debugImplementation(libs.ui.tooling.preview)
    testImplementation(libs.junit)
    testImplementation(libs.org.json)
}
