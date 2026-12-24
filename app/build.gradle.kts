plugins {
    id("com.android.application")
    id("com.google.devtools.ksp")
}

// Cloud builds pass these with -P. The values in gradle.properties are for builds on your own computer.
val updateRepo = providers.gradleProperty("updateRepo").get()
val appVersionCode = providers.gradleProperty("appVersionCode").get().toInt()
val appVersionName = providers.gradleProperty("appVersionName").get()

// Android only installs an update signed with the same key as the installed app, so every build uses this
// one. SETUP_SIGNING.bat creates it. It is ignored by git and must stay private.
val signingKey = rootProject.file("signing/update-key.p12")

android {
    namespace = "com.ubertracker.drivers"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.ubertracker.drivers"
        minSdk = 26
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName
        buildConfigField("String", "UPDATE_REPO", "\"$updateRepo\"")
    }

    buildFeatures {
        buildConfig = true
    }

    if (signingKey.exists()) {
        signingConfigs.getByName("debug") {
            storeFile = signingKey
            storeType = "PKCS12"
            storePassword = "ubertracker"
            keyAlias = "update"
            keyPassword = "ubertracker"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.constraintlayout:constraintlayout:2.2.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    // On-device database
    implementation("androidx.room:room-runtime:2.8.4")
    implementation("androidx.room:room-ktx:2.8.4")
    ksp("androidx.room:room-compiler:2.8.4")

    // EncryptedSharedPreferences. Deprecated by Google at 1.1.0 but stable; isolated in SessionManager.
    implementation("androidx.security:security-crypto:1.1.0")

    // ML Kit Latin text recognition, model bundled in the APK so it works offline
    implementation("com.google.mlkit:text-recognition:16.0.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
