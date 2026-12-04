import java.security.MessageDigest
import java.util.zip.ZipFile

plugins {
    id("com.android.application") version "8.8.1"
    id("org.jetbrains.kotlin.android") version "2.0.21"
    id("org.jetbrains.kotlin.plugin.compose") version "2.0.21"
    id("com.google.devtools.ksp") version "2.0.21-1.0.27"
}

val releaseKeyPath = providers.environmentVariable("KEYSTORE_PATH").orNull
val cronetVersion = "500.1.0"
val cronetDistribution = configurations.detachedConfiguration(
    dependencies.create("org.chromium.net:cronet-bundled:$cronetVersion@aar"),
).apply { isTransitive = false }
val bundledNotices = layout.buildDirectory.dir("generated/nbox-notices")
val copyBundledNotices = tasks.register("copyBundledNotices") {
    inputs.files(cronetDistribution)
    outputs.dir(bundledNotices)
    doLast {
        val output = bundledNotices.get().dir("licenses").asFile.apply { mkdirs() }
        ZipFile(cronetDistribution.singleFile).use { source ->
            val notice = checkNotNull(source.getEntry("third_party_licenses.txt"))
            source.getInputStream(notice).use { entry ->
                output.resolve("chromium-cronet.txt").outputStream().use { entry.copyTo(it) }
            }
        }
    }
}
// Standalone APKs should compress native libraries and DEX for download.
val compressApk = providers.gradleProperty("nboxCompressApk").map { it.toBooleanStrict() }.orElse(true)
val chosenAbi = providers.gradleProperty("nboxAbi").orNull
require(chosenAbi == null || chosenAbi in setOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64"))

android {
    if (releaseKeyPath != null) {
        signingConfigs.create("nbox") {
            storeFile = file(releaseKeyPath)
            storePassword = providers.environmentVariable("KEYSTORE_PASS").get()
            keyAlias = providers.environmentVariable("ALIAS_NAME").get()
            keyPassword = providers.environmentVariable("ALIAS_PASS").get()
        }
    }
    namespace = "info.nbox"
    compileSdk = 35
    buildToolsVersion = "35.0.1"

    defaultConfig {
        applicationId = "io.github.inkzer0.nbox"
        minSdk = 29
        targetSdk = 35
        versionCode = 2
        versionName = "1.0.0"
        if (chosenAbi != null) ndk { abiFilters.add(chosenAbi) }
    }

    buildTypes {
        debug { applicationIdSuffix = ".rewrite" }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            if (releaseKeyPath != null) signingConfig = signingConfigs.getByName("nbox")
        }
        create("preview") {
            initWith(getByName("release"))
            applicationIdSuffix = ".rewrite"
            versionNameSuffix = "-preview.2"
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "release"
        }
    }
    sourceSets.getByName("main").assets.srcDir(bundledNotices)
    buildFeatures { compose = true; buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging {
        jniLibs.useLegacyPackaging = compressApk.get()
        dex.useLegacyPackaging = compressApk.get()
    }
}

ksp { arg("room.schemaLocation", "$projectDir/schemas") }

val officialLibbox = layout.projectDirectory.file("libs/libbox.aar")
tasks.named("preBuild") {
    dependsOn(copyBundledNotices)
    doFirst {
        check(officialLibbox.asFile.isFile) { "Run scripts/build-libbox.sh first" }
        val lock = rootProject.file("scripts/rules.sha256").readLines().filter { it.isNotBlank() }
        check(lock.size == 7) { "Expected seven pinned rule sets" }
        lock.forEach { entry ->
            val (hash, fileName) = entry.split(Regex("\\s+"), limit = 2)
            val rule = project.file("src/main/assets/rulesets/$fileName")
            check(rule.isFile) { "Missing $fileName; run scripts/prepare-rules.sh" }
            val bytes = MessageDigest.getInstance("SHA-256").digest(rule.readBytes())
            check(bytes.joinToString("") { "%02x".format(it) } == hash) { "Rule set checksum mismatch: $fileName" }
        }
    }
}

dependencies {
    implementation(files(officialLibbox))
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation(platform("androidx.compose:compose-bom:2025.05.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.datastore:datastore-preferences:1.1.4")
    implementation("androidx.room:room-runtime:2.7.1")
    implementation("androidx.room:room-ktx:2.7.1")
    implementation("androidx.work:work-runtime-ktx:2.10.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.chromium.net:cronet-bundled:$cronetVersion")
    implementation("org.yaml:snakeyaml:2.4")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    ksp("androidx.room:room-compiler:2.7.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
}
