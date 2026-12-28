import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val signingEnvironment = listOf("KEYSTORE_PATH", "KEYSTORE_PASSWORD", "KEY_ALIAS", "KEY_PASSWORD")
    .associateWith { providers.environmentVariable(it) }
val releaseKeystore = signingEnvironment.getValue("KEYSTORE_PATH").orNull
    ?.takeIf { it.isNotBlank() }?.let { file(it) }

android {
    namespace = "dev.appmovilback.backup"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.appmovilback.backup"
        minSdk = 26
        targetSdk = 35
        versionCode = 2
        versionName = "1.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        create("release") {
            storeType = "JKS"
            storeFile = releaseKeystore
            storePassword = signingEnvironment.getValue("KEYSTORE_PASSWORD").orNull
            keyAlias = signingEnvironment.getValue("KEY_ALIAS").orNull
            keyPassword = signingEnvironment.getValue("KEY_PASSWORD").orNull
        }
    }

    buildTypes {
        getByName("debug") {
            applicationIdSuffix = ".debug"
        }
        getByName("release") {
            signingConfig = signingConfigs.getByName("release")
        }
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

val requireReleaseSigning = tasks.register("requireReleaseSigning") {
    doLast {
        val missing = signingEnvironment.filterValues { it.orNull.isNullOrBlank() }.keys
        if (missing.isNotEmpty()) {
            throw GradleException("Missing release signing variables: ${missing.joinToString()}")
        }
        if (releaseKeystore?.let { it.isFile && it.canRead() && it.length() > 0 } != true) {
            throw GradleException("KEYSTORE_PATH must reference a readable, nonempty release keystore.")
        }
    }
}

tasks.matching { it.name == "preReleaseBuild" || it.name == "validateSigningRelease" }.configureEach {
    dependsOn(requireReleaseSigning)
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("androidx.datastore:datastore-preferences:1.1.1")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")
    androidTestImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    androidTestImplementation("com.squareup.okhttp3:okhttp-tls:4.12.0")
}