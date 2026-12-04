buildscript {
    repositories {
        google()
        maven { url = uri("https://chaquo.com/maven") }
        mavenCentral()
    }
    dependencies {
        classpath("com.google.dagger:hilt-android-gradle-plugin:2.48")
        classpath("com.chaquo.python:gradle:17.2.0")
    }
}

// Top-level build file where you can add configuration options common to all sub-projects.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.compose) apply false
}
