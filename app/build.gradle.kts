plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "ru.def1ned.phonetracker"
    compileSdk {
        version = release(37)
    }

    ndkVersion = "28.2.13676358"
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    defaultConfig {
        applicationId = "ru.def1ned.phonetracker"
        minSdk = 33
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            optimization {
                enable = true
                packageScope = setOf("androidx.**", "kotlin.**", "kotlinx.**")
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
    implementation("com.google.ar:core:1.58.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.opencv:opencv:4.12.0")
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    testImplementation(libs.junit)
    testImplementation(libs.json)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}

// Exercise the same JNI detector/solver on a Linux workstation without an emulator.
if (System.getProperty("os.name") == "Linux") {
    val cmake = androidComponents.sdkComponents.sdkDirectory.get().file("cmake/3.22.1/bin/cmake").asFile
        .takeIf { it.isFile }?.absolutePath ?: "cmake"
    val nativeDir = layout.buildDirectory.dir("host-tag").get().asFile
    val configureTagHost = tasks.register<Exec>("configureTagHost") {
        inputs.files("src/main/cpp/CMakeLists.txt", "vendor/apriltag-3.4.5.tar.gz")
        outputs.file(nativeDir.resolve("CMakeCache.txt"))
        commandLine(cmake, "-S", "src/main/cpp", "-B", nativeDir, "-DCMAKE_BUILD_TYPE=Release",
            "-DJDK_HOME=" + System.getProperty("java.home"))
    }
    val buildTagHost = tasks.register<Exec>("buildTagHost") {
        dependsOn(configureTagHost)
        inputs.dir("src/main/cpp")
        inputs.file("vendor/apriltag-3.4.5.tar.gz")
        outputs.file(nativeDir.resolve("libphone_apriltag.so"))
        commandLine(cmake, "--build", nativeDir, "-j", "4")
    }
    tasks.withType<Test>().configureEach {
        dependsOn(buildTagHost)
        inputs.file(nativeDir.resolve("libphone_apriltag.so"))
        systemProperty("java.library.path", nativeDir.absolutePath)
        jvmArgs("--enable-native-access=ALL-UNNAMED")
    }
}
tasks.withType<Test>().configureEach {
    val image = rootProject.file("docs/tag36_11_00000.png")
    inputs.file(image)
    systemProperty("tag.image", image.absolutePath)
    val packets = layout.buildDirectory.file("tag-wire/$name.jsonl").get().asFile
    outputs.file(packets)
    systemProperty("tag.packets", packets.absolutePath)
}
