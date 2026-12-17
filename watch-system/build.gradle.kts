import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// The bridge's calls into the watch's platform that the public SDK doesn't have (the time detectors, the LE I/O
// capability, removing a bond, the system's properties), compiled against the framework's headers of the AOSP tree
// SecondOS is built from, as Settings' :system module (local.properties: `secondos.framework`). Compile-only: the
// watch's framework is the real one.
plugins {
    alias(libs.plugins.kotlin.jvm)
}

// Missing (a machine that builds only the phone app): the module fails when it is compiled, not when the project is
// configured, so `:phone` builds anywhere
val framework: String? = Properties().apply {
    rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}.getProperty("secondos.framework")

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
    }
}

dependencies {
    framework?.let { compileOnly(files(it)) }
}

tasks.named("compileKotlin") {
    doFirst {
        if (framework == null) error("local.properties: secondos.framework (the AOSP build's framework headers, framework.jar) is missing")
    }
}
