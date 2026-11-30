import java.util.Properties
import java.util.Base64
import java.security.KeyFactory
import java.security.AlgorithmParameters
import java.security.interfaces.ECPublicKey
import java.security.spec.*
import java.io.FileInputStream
import java.io.FileOutputStream

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val versionPropsFile = rootProject.file("version.properties")
val versionProps = Properties().apply {
    if (versionPropsFile.exists()) {
        FileInputStream(versionPropsFile).use { load(it) }
    } else {
        setProperty("VERSION_CODE", "3")
        setProperty("VERSION_NAME", "2.0.1")
        FileOutputStream(versionPropsFile).use { store(it, "RoadGuard Aegis Versioning") }
    }
}
val appVersionCode = (versionProps.getProperty("VERSION_CODE") ?: "3").toInt()
val appVersionName = versionProps.getProperty("VERSION_NAME") ?: "2.0.1"

val releaseStore = providers.environmentVariable("ROADGUARD_KEYSTORE").orNull

val hasReleaseSigning = !releaseStore.isNullOrBlank() &&
    listOf("ROADGUARD_STORE_PASSWORD", "ROADGUARD_KEY_ALIAS", "ROADGUARD_KEY_PASSWORD")
        .all { !System.getenv(it).isNullOrBlank() }

android {
    namespace = "tw.roadguard.aegis"
    compileSdk = 35

    defaultConfig {
        applicationId = "tw.roadguard.aegis"
        minSdk = 26
        targetSdk = providers.gradleProperty("roadguard.targetSdk").map(String::toInt).getOrElse(34)
        versionCode = appVersionCode
        versionName = appVersionName
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    if (hasReleaseSigning) {
        signingConfigs {
            create("production") {
                storeFile = releaseStore?.let { file(it) }
                storePassword = System.getenv("ROADGUARD_STORE_PASSWORD")
                keyAlias = System.getenv("ROADGUARD_KEY_ALIAS")
                keyPassword = System.getenv("ROADGUARD_KEY_PASSWORD")
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            if (hasReleaseSigning) signingConfig = signingConfigs.getByName("production")
        }
        debug {
            applicationIdSuffix = ""
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

tasks.matching { it.name in setOf("assembleRelease", "bundleRelease", "packageRelease") }.configureEach {
    doFirst {
        check(hasReleaseSigning) { "Production signing credentials are required for release builds." }
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("junit:junit:4.13.2")
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.appcompat:appcompat:1.7.1")
}
