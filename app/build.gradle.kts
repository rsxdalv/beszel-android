import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "dev.beszel.agent"
    compileSdk = 35
    defaultConfig {
        applicationId = "dev.beszel.agent"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0"
    }
    // Release signing: keystore/keystore.properties (git-ignored) if present, else the release APK is left unsigned.
    // R8/minify is deliberately OFF: the app was only exercised un-minified (Robolectric, no device), so shipping a
    // shrunk build would ship untested code paths (Tink/OkHttp reflection, WorkManager initialisers).
    val ksProps = Properties().apply {
        val f = rootProject.file("keystore/keystore.properties")
        if (f.exists()) f.inputStream().use { load(it) }
    }
    signingConfigs {
        if (ksProps.isNotEmpty()) create("release") {
            storeFile = rootProject.file("keystore/" + ksProps.getProperty("storeFile"))
            storePassword = ksProps.getProperty("storePassword")
            keyAlias = ksProps.getProperty("keyAlias")
            keyPassword = ksProps.getProperty("keyPassword")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfigs.findByName("release")?.let { signingConfig = it }
        }
    }
    lint {
        abortOnError = true
        warningsAsErrors = false
        // UseKtx: the app deliberately avoids core-ktx (light dependencies); GradleDependency: versions are pinned on purpose.
        // ObsoleteSdkInt: AAPT2 only accepts adaptive icons under mipmap-anydpi-v26 (verified: plain mipmap-anydpi is not found).
        disable += setOf("UseKtx", "GradleDependency", "ObsoleteSdkInt")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        // --- collectors (Robolectric) ---
        unitTests.all {
            // android-all jars are fetched at test time; point at the same Google mirror used for the build
            // (repo.maven.apache.org returns 429 through the sandbox proxy).
            it.systemProperty("robolectric.dependency.repo.url", "https://maven-central.storage-download.googleapis.com/maven2/")
            it.systemProperty("robolectric.dependency.repo.id", "central-mirror")
            it.maxHeapSize = "2g"
            // --- app layer: real-hub end-to-end tests (RealHubE2ETest) run only when BESZEL_HUB_URL is set ---
            listOf("BESZEL_HUB_URL", "BESZEL_HUB_ADMIN_EMAIL", "BESZEL_HUB_ADMIN_PASSWORD").forEach { k ->
                // declared as an input so a change of the variable re-runs the tests instead of reusing a cached result
                it.inputs.property("env.$k", System.getenv(k) ?: "")
                System.getenv(k)?.let { v -> it.environment(k, v) }
            }
        }
        // --- end collectors (Robolectric) ---
    }
}
dependencies {
    implementation(project(":core"))
    implementation("androidx.appcompat:appcompat:1.7.0")
    // --- app layer (chapter D) ---
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.work:work-runtime:2.9.1")
    testImplementation("androidx.work:work-testing:2.9.1")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0") // fake hub for service/worker tests
    testImplementation("com.google.crypto.tink:tink-android:1.24.0") // ed25519 signing in the fake hub (same version as :core)
    testImplementation("com.google.code.gson:gson:2.13.2")          // real-hub REST JSON in the gated end-to-end tests
    // --- end app layer ---
    testImplementation("junit:junit:4.13.2")
    // --- collectors ---
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("androidx.test:core:1.6.1")
    // --- end collectors ---
}
