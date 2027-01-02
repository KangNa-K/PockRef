plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

import com.android.build.api.dsl.ApkSigningConfig
import java.io.File
import java.util.Properties

val nativeBindings = layout.buildDirectory.dir("generated/rust/kotlin")
val nativeLibraries = layout.buildDirectory.dir("generated/rust/jniLibs")
val nativeAbis = providers.gradleProperty("nativeAbis").orElse("arm64-v8a,armeabi-v7a,x86_64,x86").map { value ->
    val abis = value.split(',').map(String::trim).distinct()
    require(abis.isNotEmpty() && abis.all { it in setOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86") }) {
        "Invalid nativeAbis $value"
    }
    abis.joinToString(",")
}
val sdkProperties = Properties().apply {
    val source = rootProject.file("local.properties")
    if (source.exists()) source.inputStream().use { load(it) }
}
val androidSdkPath = providers.environmentVariable("ANDROID_HOME")
    .orElse(providers.environmentVariable("ANDROID_SDK_ROOT"))
    .orElse(sdkProperties.getProperty("sdk.dir", ""))
val buildRustCore = tasks.register<Exec>("buildRustCore") {
    group = "build"
    description = "Build the Rust engine, UniFFI Kotlin bindings and Android libraries"
    workingDir(rootProject.projectDir)
    inputs.files(rootProject.fileTree("native") {
        include("**/*.rs", "**/*.toml", "**/fixtures/**", "Cargo.lock", "build-android.sh")
        exclude("target/**")
    })
    inputs.file(rootProject.file("rust-toolchain.toml"))
    inputs.property("abis", nativeAbis)
    outputs.dir(nativeBindings)
    outputs.dir(nativeLibraries)
    environment("ANDROID_HOME", androidSdkPath.get())
    environment("ANDROID_NDK_HOME", androidSdkPath.map { "$it/ndk/29.0.14206865" }.get())
    commandLine("bash", rootProject.file("native/build-android.sh").absolutePath,
        nativeBindings.get().asFile.absolutePath,
        nativeLibraries.get().asFile.absolutePath, nativeAbis.get())
}

android {
    namespace = "com.pockref.app"
    compileSdk = 37
    ndkVersion = "29.0.14206865"

    defaultConfig {
        applicationId = "com.pockref.app"
        minSdk = 24
        targetSdk = 37
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk.abiFilters.addAll(nativeAbis.get().split(',').map(String::trim))

        versionCode = 72
        versionName = "2.9.2"
        vectorDrawables {
            useSupportLibrary = true
        }
    }

    // Release signing is loaded from a `keystore.properties` (gitignored)
    // that contains:
    //   storeFile=release.keystore
    //   storePassword=...
    //   keyAlias=pockref
    //   keyPassword=...
    //
    // Two locations are checked, in order:
    //   1. `~/.android-keys/pockref/keystore.properties` — preferred, keeps
    //      the keystore outside the project tree (so a `git clone` on
    //      another machine that lacks the key still builds a debug APK
    //      without ever seeing the production signing material).
    //   2. `<projectRoot>/keystore.properties` — fallback for older
    //      setups / CI that drops the file in the project.
    //
    // `storeFile` may be an absolute path or a path relative to the
    // rootProject (which is what the original code did).
    //
    // To rotate: `keytool -genkey ... -keystore release.keystore` and
    // update the properties file. NEVER commit the properties or the
    // keystore.
    val userHome = System.getProperty("user.home")
    val keystoreProps = listOf(
        file("$userHome/.android-keys/pockref/keystore.properties"),
        rootProject.file("keystore.properties"),
    ).firstOrNull { it.exists() }
    val signingConfigRelease: ApkSigningConfig? = if (keystoreProps != null) {
        val props = Properties()
        keystoreProps.inputStream().use { props.load(it) }
        val storeFilePath = props.getProperty("storeFile")
        val rawStoreFile: File? = storeFilePath?.let { File(it) }
        val resolvedStoreFile: File? = when {
            rawStoreFile == null -> null
            rawStoreFile.isAbsolute -> rawStoreFile
            else -> rootProject.file(storeFilePath)
        }
        signingConfigs.create("release") {
            if (resolvedStoreFile != null) {
                storeFile = resolvedStoreFile
            }
            storePassword = props.getProperty("storePassword")
            keyAlias = props.getProperty("keyAlias")
            keyPassword = props.getProperty("keyPassword")
        }
    } else {
        null
    }

    buildTypes {
        debug {
            // Debug builds stay readable for Android Studio attach / logcat /
            // debugger; running R8 here caused the install-and-crash on first
            // launch because reflection-driven Compose init paths weren't
            // fully covered by the keep rules. R8 is validated in release.
            isMinifyEnabled = false
            isShrinkResources = false
            if (providers.gradleProperty("signDebugWithReleaseKey").orNull.toBoolean()) {
                signingConfig = requireNotNull(signingConfigRelease) {
                    "The configured release key is required for in-place device testing"
                }
            }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (signingConfigRelease != null) {
                signingConfig = signingConfigRelease
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    sourceSets.getByName("main") {
        kotlin.directories.add(nativeBindings.get().asFile.absolutePath)
        jniLibs.directories.add(nativeLibraries.get().asFile.absolutePath)
    }
    sourceSets.getByName("androidTest").assets.directories.add(rootProject.file("native/fixtures").absolutePath)

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

androidComponents {
    onVariants(selector().withBuildType("release")) { variant ->
        // Compress the native libraries in the universal APK for GitHub downloads.
        // Android extracts the libraries for the device's ABI at install time.
        variant.packaging.jniLibs.useLegacyPackaging.set(true)
    }
}

tasks.named("preBuild").configure { dependsOn(buildRustCore) }

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("net.java.dev.jna:jna:5.17.0@aar")
    implementation("com.google.android.filament:filament-android:1.82.0")
    implementation("com.google.android.filament:gltfio-android:1.82.0")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    val composeBom = platform("androidx.compose:compose-bom:2026.09.00")

    implementation(composeBom)

    implementation("androidx.core:core-ktx:1.20.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.1")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.ui:ui-text-google-fonts")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material3:material3-window-size-class")
    // Version comes from the Compose BOM (adaptive 1.3.0 in BOM 2026.09.00).
    implementation("androidx.compose.material3.adaptive:adaptive")
    implementation("androidx.compose.material:material-icons-extended")

    debugImplementation("androidx.compose.ui:ui-tooling")
}
