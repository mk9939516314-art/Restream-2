plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
val ksPath = System.getenv("KEYSTORE_PATH")
android {
    namespace = "com.restream.app"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.restream.app"
        minSdk = 24
        targetSdk = 35
        versionCode = (project.findProperty("vcode") as String?)?.toInt() ?: 1
        versionName = "2.0." + ((project.findProperty("vcode") as String?) ?: "1")
    }
    signingConfigs {
        if (ksPath != null) create("release") {
            storeFile = file(ksPath)
            storePassword = System.getenv("KEYSTORE_PASSWORD")
            keyAlias = System.getenv("KEY_ALIAS")
            keyPassword = System.getenv("KEY_PASSWORD")
        }
    }
    // The test entry point is compiled in only for the CI emulator run.
    if (project.hasProperty("e2e")) sourceSets.getByName("debug") {
        java.srcDir("src/e2e/java"); manifest.srcFile("src/e2e/AndroidManifest.xml")
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            if (ksPath != null) signingConfig = signingConfigs.getByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    implementation("com.github.pedroSG94.RootEncoder:library:2.5.5")
    implementation("com.google.zxing:core:3.5.3")
    implementation("androidx.annotation:annotation:1.8.2")
}
