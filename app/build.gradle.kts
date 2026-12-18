import java.nio.file.Files
import java.nio.file.StandardCopyOption

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.compose.compiler)
}

android {
    namespace = "com.wultonhan.memory"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.wultonhan.memory"
        minSdk = 35
        targetSdk = 35
        testInstrumentationRunner = "com.wultonhan.memory.ShowcaseCheck"
        versionCode = 81
        versionName = "1.0.0"
        resValue("string", "product_name", rootProject.name)
        resValue("string", "app_name", rootProject.name)

        ndk { abiFilters.add("arm64-v8a") }
    }

    // Standard builds use only the selected starter album in main.
    // Private codec fixtures remain opt-in for local regression tests.
    if (providers.gradleProperty("memoryCodecFixtures").orNull != "true") {
        sourceSets.getByName("debug").assets.setSrcDirs(emptyList<File>())
    }

    buildTypes {
        // Sideload only. Compatible with the local signature without exposing
        // debugger access or the test-only staging FileProvider to recipients.
        create("preview") {
            isDebuggable = false
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "release"
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions {
        jvmTarget = "11"
    }
    androidResources {
        // Keep alternate panoramas and retired speech models local to the project.
        ignoreAssetsPatterns.addAll(listOf("worlds", "tts"))
        // AssetFileDescriptor requires a contiguous entry in the APK.
        noCompress += listOf("jpg", "gif", "png", "wav", "mp4", "mov", "heic", "heif", "bundle")
    }
    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.compose)
    implementation(libs.kotlinx.coroutines.android)
    implementation(platform(libs.spatial.bom))
    implementation(libs.spatial.core)
    implementation(libs.spatial.ui.platform)
    implementation(libs.spatial.ui.foundation)
    implementation(libs.spatial.ui.design)
    implementation(libs.spatial.ui.sense)
    implementation(libs.spatial.ui.tracking)
    implementation(libs.androidx.annotation)
    implementation(libs.androidx.appcompat)
    testImplementation(libs.junit)
}

// Spatial supplies its own Compose 3D implementation of these artifacts.
configurations.configureEach {
    exclude(group = "androidx.compose.ui", module = "ui")
    exclude(group = "androidx.compose.ui", module = "ui-graphics")
    exclude(group = "androidx.compose.ui", module = "ui-text")
    exclude(group = "androidx.compose.foundation", module = "foundation")
}

// Fail before packaging if a concurrent media rebuild is incomplete.
val verifyStarter by tasks.registering {
    val root = layout.projectDirectory.dir("src/main/assets/starter").asFile
    inputs.dir(root)
    doLast {
        val lines = root.resolve("index.tsv").readLines()
        check(lines.size == 13 && root.resolve("credits.txt").length() > 0)
        val names = lines.map { line ->
            val data = line.split('\t')
            val media = root.resolve(data.first())
            check(media.length() == data[5].toLong() && media.length() > 0) { "Wrong size: $media" }
            media.name
        }
        check(names.map { it.substringBeforeLast('.') }.toSet().size == lines.size)
        check(names.groupingBy { it.substringAfterLast('.') }.eachCount() ==
            mapOf("mp4" to 5, "heic" to 8))
        val expected = names + names
            .map { "covers/" + it.substringBeforeLast('.') + ".jpg" } +
            listOf("index.tsv", "credits.txt")
        check(expected.all { root.resolve(it).length() > 0 })
        check(root.walkTopDown().filter { it.isFile && !it.name.startsWith('.') }
            .map { it.relativeTo(root).invariantSeparatorsPath }.toSet() == expected.toSet())
    }
}
tasks.named("preBuild").configure { dependsOn(verifyStarter) }

// Keep the side-load filename stable. Replace the previous export only after
// the whole APK has passed the starter inventory and download-size checks.
tasks.register<Exec>("exportPreview") {
    group = "build"
    description = "Verify and export memory-orb.apk for PICO sideloading"
    dependsOn("assemblePreview")
    val apk = layout.buildDirectory.file("outputs/apk/preview/app-preview.apk")
    val destination = rootProject.file("memory-orb.apk")
    workingDir(rootProject.projectDir)
    commandLine("python3", "-B", "tools/starter/check-apk.py", apk.get().asFile.absolutePath)
    doLast {
        val temp = Files.createTempFile(destination.parentFile.toPath(), ".memory-orb-", ".apk")
        try {
            Files.copy(apk.get().asFile.toPath(), temp, StandardCopyOption.REPLACE_EXISTING)
            Files.move(temp, destination.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
        logger.lifecycle("Exported ${destination.absolutePath}")
    }
}
