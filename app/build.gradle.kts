import java.util.Properties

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

// Rebuilds the prebuilt arm64 power-key helper (app/src/main/assets/hvkeyd) from
// app/src/main/cpp/hvkeyd.c. Not wired into assembleDebug on purpose so the app still
// builds on hosts without an NDK; run `./gradlew rebuildKeyDaemon` after editing the C file.
val sdkDir: File? = run {
    val localProps = rootProject.file("local.properties")
    if (localProps.exists()) {
        val props = Properties()
        localProps.inputStream().use { props.load(it) }
        props.getProperty("sdk.dir")?.let { return@run File(it) }
    }
    System.getenv("ANDROID_HOME")?.let { File(it) }
        ?: System.getenv("ANDROID_SDK_ROOT")?.let { File(it) }
}
val ndkClang: File? = sdkDir?.resolve("ndk")?.listFiles()
    ?.filter { it.isDirectory }
    ?.sortedByDescending { it.name }
    ?.firstNotNullOfOrNull { ndk ->
        ndk.resolve("toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android31-clang")
            .takeIf { it.isFile }
    }

tasks.register<Exec>("rebuildKeyDaemon") {
    group = "build"
    description = "Rebuilds arm64 hvkeyd power-key helper asset"
    val src = layout.projectDirectory.file("src/main/cpp/hvkeyd.c")
    val out = layout.projectDirectory.file("src/main/assets/hvkeyd")
    inputs.file(src)
    outputs.file(out)
    doFirst {
        val clang = ndkClang ?: throw GradleException(
            "NDK clang not found under ${sdkDir ?: "(no sdk.dir/ANDROID_HOME)"}/ndk"
        )
        executable(clang.absolutePath)
        args("-O2", "-Wall", "-Wextra", "-fPIE", "-pie",
            "-o", out.asFile.absolutePath, src.asFile.absolutePath)
    }
}
