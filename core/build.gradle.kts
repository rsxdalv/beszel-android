plugins {
    id("org.jetbrains.kotlin.jvm")
    // Mechanical Android-API check: verifies that main classes only call APIs that exist on API 26.
    id("ru.vyarus.animalsniffer") version "2.0.1"
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        // Keep the bytecode free of invokedynamic: no StringConcatFactory / LambdaMetafactory references
        // (they are desugared by D8 anyway, but this keeps the Android-API check noise-free).
        freeCompilerArgs.addAll("-Xstring-concat=inline", "-Xlambdas=class", "-Xsam-conversions=class")
    }
}
java { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }

dependencies {
    // WebSocket client (pure JVM, the standard HTTP stack on Android).
    api("com.squareup.okhttp3:okhttp:4.12.0")
    // Ed25519 verify/sign + X25519 for hub verification and the SSH server; unique package, no java.security Ed25519.
    implementation("com.google.crypto.tink:tink-android:1.24.0")

    testImplementation(kotlin("test"))
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("com.google.code.gson:gson:2.13.2") // JSON of the hub REST API in integration tests (already a Tink dependency)

    // API level 26 (Android 8.0) signature, used by the animal-sniffer check (`./gradlew :core:animalsnifferMain`).
    signature("net.sf.androidscents.signature:android-api-level-26:8.0.0_r2@signature")
}

animalsniffer {
    // Only our own classes are checked; kotlin-stdlib / okhttp / tink are consumed on Android as-is.
    sourceSets = listOf(project.the<SourceSetContainer>()["main"])
    ignore("kotlin.*")
}

tasks.test {
    useJUnitPlatform {
        // Real-hub integration tests (tag "hub") only run when BESZEL_HUB_URL is set; see docs/CORE_API.md.
        if (System.getenv("BESZEL_HUB_URL").isNullOrBlank()) excludeTags("hub")
    }
    testLogging { events("passed", "skipped", "failed"); showStandardStreams = false }
    // Pass hub-test configuration through.
    listOf("BESZEL_HUB_URL", "BESZEL_HUB_ADMIN_EMAIL", "BESZEL_HUB_ADMIN_PASSWORD", "BESZEL_HUB_PUBKEY", "BESZEL_HUB_SSH_DIAL_HOST")
        .forEach { k -> System.getenv(k)?.let { environment(k, it) } }
}
