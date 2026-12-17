import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// The protocol shared by the watch's bridge and the phone app: frames, messages, the Noise handshakes, J-PAKE for a
// typed pairing code, the QR code's format. Plain Kotlin on the JVM, so both apps compile it and its tests run
// without a device.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
        allWarningsAsErrors.set(true)
        optIn.add("kotlinx.serialization.ExperimentalSerializationApi")
    }
}

dependencies {
    api(libs.kotlinx.serialization.protobuf)
    implementation(libs.bouncycastle.prov)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.serialization.json)
}
