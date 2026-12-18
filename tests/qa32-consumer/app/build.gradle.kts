// QA-32 consumer: a minimal app that uses the CarLifePro SDK the way docs/INTEGRATION.md says.
// -Psdk=full uses the full AAR (engine inside); -Psdk=adapter uses the adapter-only AAR plus the engine JAR;
// -Psdk=combined adds CarLinkPro's AAR and its coroutines dependency next to the full CarLifePro AAR (QA-31).
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val sdk = (findProperty("sdk") as String?) ?: "full"

android {
    namespace = "demo.consumer"
    compileSdk = 35
    defaultConfig {
        applicationId = "demo.consumer"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
    }
    buildTypes {
        release {
            isMinifyEnabled = (findProperty("minify") as String?) == "true"
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    if (sdk == "combined") sourceSets["main"].java.srcDir("src/combined/java")
}

dependencies {
    if (sdk == "combined") {
        implementation(files("libs/carlifepro.aar"))
        implementation(files("libs/carlinkpro.aar"))
        implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.1")
    } else if (sdk == "full") implementation(files("libs/carlifepro.aar"))
    else { implementation(files("libs/carlifepro-adapter.aar")); implementation(files("libs/carlifepro.jar")) }
    implementation("org.jetbrains.kotlin:kotlin-stdlib:2.1.20")
}
