buildscript {
    dependencies {
        // Align AGP's Kotlin plugin with Compose compiler 2.4.20.
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.20")
    }
}

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.compose.compiler) apply false
}
