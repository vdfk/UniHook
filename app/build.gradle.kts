import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}

val keystoreDirectory = rootProject.file("app/keystore")
val keystorePropertiesFile = keystoreDirectory.resolve("keystore.properties")
val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.isFile) keystorePropertiesFile.inputStream().use(::load)
}
fun signingProperty(name: String) = keystoreProperties.getProperty(name)
    ?.takeIf(String::isNotBlank) ?: error("Missing '$name' in app/keystore/keystore.properties")

fun gitOutput(vararg args: String): String = runCatching {
    providers.exec {
        workingDir = rootProject.projectDir
        commandLine("git", *args)
        isIgnoreExitValue = true
    }.standardOutput.asText.get().trim()
}.getOrDefault("")

val gitCommitCount = gitOutput("rev-list", "--count", "HEAD").toIntOrNull()?.coerceAtLeast(1) ?: 1
val gitCommitHash = gitOutput("rev-parse", "--short=7", "HEAD").ifEmpty { "unknown" }
val gitDirtySuffix = if (gitOutput("status", "--porcelain").isNotEmpty()) "-dirty" else ""

android {
    namespace = "com.vdfk.unihook"
    compileSdk = 37
    buildToolsVersion = "37.0.0"
    ndkVersion = "29.0.14206865"
    defaultConfig {
        applicationId = "com.vdfk.unihook"
        minSdk = 32
        targetSdk = 37
        versionCode = gitCommitCount
        versionName = "$gitCommitCount+$gitCommitHash$gitDirtySuffix"
        ndk {
            abiFilters += "arm64-v8a"
        }
        externalNativeBuild {
            cmake {
                targets += "unihook_native"
            }
        }
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    signingConfigs {
        if (keystorePropertiesFile.isFile) create("release") {
            storeFile = keystoreDirectory.resolve("androidkey.jks")
            storePassword = signingProperty("storePassword")
            keyAlias = signingProperty("keyAlias")
            keyPassword = signingProperty("keyPassword")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
    }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    packaging.resources {
        merges += "META-INF/xposed/*"
        excludes += setOf("META-INF/LICENSE*", "META-INF/NOTICE*")
    }
    lint { disable += "AndroidGradlePluginVersion" }
}

// Debug builds work without private signing material. A release must always be signed.
tasks.matching { it.name == "validateSigningRelease" || it.name == "packageRelease" }.configureEach {
    doFirst {
        check(keystorePropertiesFile.isFile && keystoreDirectory.resolve("androidkey.jks").isFile) {
            "Release signing requires app/keystore/keystore.properties and androidkey.jks"
        }
    }
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.icons)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.compose)
    implementation(libs.lifecycle.viewmodel)
    compileOnly(libs.libxposed.api)
    implementation(libs.libxposed.service)
    implementation(libs.dexkit)
    testImplementation(libs.junit)
    testImplementation(libs.libxposed.api)
}
