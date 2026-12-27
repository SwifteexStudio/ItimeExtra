plugins {
    id("com.android.application")
}

android {
    namespace = "com.bloxywave.itimeextra"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.bloxywave.itimeextra"
        minSdk = 24
        targetSdk = 35
        versionCode = 2
        versionName = "1.0.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.aar"))))
    implementation("com.google.code.gson:gson:2.13.1")
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.annotation:annotation:1.9.1")
    implementation("androidx.core:core:1.16.0")
}
