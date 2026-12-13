import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.4.21"
    `java-library`
}

group = "carlife.phone"
version = "1.0.0"

java {
    // Java 17 bytecode runs on desktop JVMs and in Android apps (D8 desugars it).
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
    withSourcesJar()
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        allWarningsAsErrors.set(false)
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}

tasks.test {
    useJUnit()
    // The end-to-end tests drive the Python head unit emulator from tools/headunit-emulator when python3 exists.
    systemProperty("carlife.emulator.dir", layout.projectDirectory.dir("tools/headunit-emulator").asFile.absolutePath)
    testLogging {
        events("failed", "skipped")
        exceptionFormat = TestExceptionFormat.FULL
        showStandardStreams = false
    }
}
