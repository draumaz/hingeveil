plugins {
    id("com.android.application")
}

android {
    namespace = "xyz.draumaz.hingeveil"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "xyz.draumaz.hingeveil"
        minSdk = 31
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    buildFeatures {
        aidl = true
    }
}

dependencies {
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
}
