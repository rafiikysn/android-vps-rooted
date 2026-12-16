import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// CI passes signing values as environment variables. Local builds can use the
// gitignored keystore.properties file described in docs/building.md.
val localSigning = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}

fun signingValue(env: String, property: String): String? =
    System.getenv(env)?.takeIf { it.isNotBlank() }
        ?: localSigning.getProperty(property)?.takeIf { it.isNotBlank() }

val releaseStore = signingValue("ANDROIDVPS_KEYSTORE", "storeFile")
val releaseStorePassword = signingValue("ANDROIDVPS_KEYSTORE_PASSWORD", "storePassword")
val releaseKeyAlias = signingValue("ANDROIDVPS_KEY_ALIAS", "keyAlias")
val releaseKeyPassword = signingValue("ANDROIDVPS_KEY_PASSWORD", "keyPassword")
val hasReleaseSigning =
    releaseStore != null && releaseStorePassword != null &&
        releaseKeyAlias != null && releaseKeyPassword != null

android {
    namespace = "com.karuhundeveloper.androidvps"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.karuhundeveloper.androidvps"
        minSdk = 29
        targetSdk = 36
        versionCode = 20
        versionName = "1.0.0"
    }

    if (hasReleaseSigning) {
        signingConfigs {
            create("release") {
                storeFile = rootProject.file(releaseStore!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    } else if (releaseStore != null) {
        logger.warn("Release signing is incomplete; check keystore.properties.")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.dir("generated/assets"))

    packaging {
        jniLibs {
            // cloudflared is an executable named lib*.so. It must be extracted to
            // nativeLibraryDir, the only exec-allowed location for targetSdk >= 29.
            useLegacyPackaging = true
            keepDebugSymbols += "**/*.so"
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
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

val copyChangelog = tasks.register<Copy>("copyChangelog") {
    from(rootProject.file("CHANGELOG.md"))
    into(layout.buildDirectory.dir("generated/assets"))
}

// The shell scripts that get pushed into the Debian rootfs live at <repo>/scripts so they
// can be read, linted and tested outside the APK. They are bundled as assets/scripts/*.sh.
val copyVpsScripts = tasks.register<Copy>("copyVpsScripts") {
    from(rootProject.file("scripts")) {
        include("*.sh")
    }
    into(layout.buildDirectory.dir("generated/assets/scripts"))
}

tasks.named("preBuild").configure {
    dependsOn(copyChangelog)
    dependsOn(copyVpsScripts)
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2025.10.01")
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.navigation:navigation-compose:2.8.5")

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("androidx.security:security-crypto:1.1.0-alpha06")

    // Root shell: requestRoot/execAsRoot/isRoot. Restarts the app's root shell on demand
    // and keeps a single su session alive instead of spawning one process per command.
    implementation("com.github.topjohnwu.libsu:core:5.2.2")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.tukaani:xz:1.10")
}
