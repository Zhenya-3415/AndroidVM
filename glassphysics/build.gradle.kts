// Author: @Zhenya3415 (TG)
// Отдельный модуль: физически обоснованное жидкое стекло (преломление по Снеллиусу, Френель, поглощение Бера, дисперсия Коши)
plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "ru.zhenya3415.glassphysics"
    compileSdk = 36

    defaultConfig {
        // Шейдеры AGSL (RuntimeShader) доступны с API 33; на 31–32 модуль безопасно возвращает null
        minSdk = 31
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}
