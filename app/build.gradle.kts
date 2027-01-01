plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.kapt")
}

val releaseSigningNames = listOf(
    "SIGNING_KEYSTORE_PATH", "SIGNING_KEYSTORE_PASSWORD", "SIGNING_KEY_ALIAS", "SIGNING_KEY_PASSWORD"
)
val releaseSigning = releaseSigningNames.associateWith { providers.environmentVariable(it).orNull }
val hasReleaseSigning = releaseSigning.values.any { !it.isNullOrBlank() }
if (hasReleaseSigning && releaseSigning.values.any { it.isNullOrBlank() }) {
    throw GradleException("Release signing is incomplete. Set all four SIGNING_* values, or unset them all for an unsigned APK.")
}
val releaseStore = if (hasReleaseSigning) {
    file(requireNotNull(releaseSigning.getValue("SIGNING_KEYSTORE_PATH"))).also {
        if (!it.isFile || !it.canRead()) throw GradleException("The configured release keystore is not a readable file.")
    }
} else null

// Research only: off by default; measures R8 independently of ART profile changes.
val r8Experiment = providers.gradleProperty("SHOMER_R8_EXPERIMENT").map { it == "true" }.orElse(false).get()
val r8InstrumentDebug = providers.gradleProperty("SHOMER_R8_INSTRUMENT_DEBUG").map { it == "true" }.orElse(false).get()
require(!r8InstrumentDebug || r8Experiment) { "Optimized debug instrumentation requires the R8 experiment" }

android {
    namespace = "com.shomer.messages"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.shomer.messages"
        minSdk = 23
        targetSdk = 34
        versionCode = 12
        versionName = "0.2.3"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables.useSupportLibrary = true
    }

    signingConfigs {
        if (releaseStore != null) {
            create("release") {
                storeFile = releaseStore
                storePassword = releaseSigning.getValue("SIGNING_KEYSTORE_PASSWORD")
                keyAlias = releaseSigning.getValue("SIGNING_KEY_ALIAS")
                keyPassword = releaseSigning.getValue("SIGNING_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = r8Experiment
            isShrinkResources = false // isolate code optimization, no resource changes
            if (r8Experiment) proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "r8-experiment.pro"
            )
            signingConfig = signingConfigs.findByName("release")
        }
        debug {
            applicationIdSuffix = ".debug"
            isMinifyEnabled = r8InstrumentDebug
            isShrinkResources = false
            if (r8InstrumentDebug) proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "r8-experiment.pro",
                "r8-debug-fixture.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        viewBinding = true
        buildConfig = true
    }
    sourceSets["main"].java.srcDirs("src/main/kotlin")
    // Run both on the build machine and on the phone: Android reads some search patterns differently from desktop Java.
    sourceSets["test"].java.srcDirs("src/sharedTest/kotlin")
    sourceSets["androidTest"].java.srcDirs("src/sharedTest/kotlin")

    packaging {
        resources.excludes += setOf("META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*")
    }
}

// Room writes each schema version to app/schemas, so future migrations can be checked against it
kapt {
    arguments {
        arg("room.schemaLocation", "$projectDir/schemas")
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.6.2")

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.preference:preference-ktx:1.2.1")
    implementation("androidx.viewpager2:viewpager2:1.1.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    kapt("androidx.room:room-compiler:2.6.1")

    implementation("io.coil-kt:coil:2.6.0")
    implementation("io.coil-kt:coil-video:2.6.0")
    implementation("io.coil-kt:coil-gif:2.6.0")

    // SMS/MMS engine: maintained fork of klinker41/android-smsmms (Apache-2.0),
    // the same engine + version used by Simple SMS Messenger (minSdk 23 compatible).
    implementation("com.github.tibbi:android-smsmms:c3e678befd")
}
