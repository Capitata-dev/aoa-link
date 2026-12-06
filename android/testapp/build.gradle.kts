plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.capitata.aoalink.test"
    compileSdk = 35
    defaultConfig {
        applicationId = "dev.capitata.aoalink.test"
        minSdk = 26
        targetSdk = 35
        versionCode = 7
        versionName = "0.7"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":lib"))
}
