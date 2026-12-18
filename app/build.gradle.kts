// Author: @Zhenya3415 (TG)
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Подпись релиза: из keystore.properties (локально, файл в .gitignore) или из переменных окружения (CI).
// Нет данных для подписи: release собирается без подписи, а CI делает debug-сборку
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.isFile) f.inputStream().use { load(it) }
}
fun signingValue(prop: String, env: String): String? =
    (System.getenv(env) ?: keystoreProps.getProperty(prop))?.takeIf { it.isNotBlank() }

android {
    namespace = "ru.zhenya3415.androidvm"
    compileSdk = 36
    ndkVersion = "31.0.16996043"

    defaultConfig {
        applicationId = "ru.zhenya3415.androidvm"
        minSdk = 31
        targetSdk = 35
        // versionName: «1.0.0-b1» (бета) или «1.0.0-r1» (релиз); он же должен быть тегом релиза на GitHub (с «v» или без).
        // versionCode считается из него и растёт вместе с версией: бета < релиз той же версии, как и в проверке обновлений
        val name = "1.0.0-b1"
        versionName = name
        versionCode = Regex("""(\d+)\.(\d+)\.(\d+)-([br])(\d+)""").matchEntire(name)!!.destructured.let { (a, b, c, kind, n) ->
            require(n.toInt() in 1..499) { "build number must be 1..499" }
            // Иначе versionCode разных версий совпадёт (1.0.100 = 1.1.0) или переполнит Int
            require(a.toInt() < 200 && b.toInt() < 100 && c.toInt() < 100) { "version parts must be: major < 200, minor < 100, patch < 100" }
            ((a.toInt() * 100 + b.toInt()) * 100 + c.toInt()) * 1000 + (if (kind == "r") 500 else 0) + n.toInt()
        }

        // Нативное ядро (C++). 32-битные и x86 сборки нужны только для запуска; AVF работает на arm64
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
        externalNativeBuild {
            cmake {
                cppFlags += listOf("-std=c++17", "-fexceptions")
                arguments += listOf("-DANDROID_STL=c++_static")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    // Helper для проверки root запускается как файл, поэтому библиотеки должны распаковываться на диск
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    signingConfigs {
        val storeFile = signingValue("storeFile", "AVM_KEYSTORE_FILE")
        val storePassword = signingValue("storePassword", "AVM_KEYSTORE_PASSWORD")
        val keyAlias = signingValue("keyAlias", "AVM_KEY_ALIAS")
        val keyPassword = signingValue("keyPassword", "AVM_KEY_PASSWORD")
        if (storeFile != null && storePassword != null && keyAlias != null && keyPassword != null) {
            create("release") {
                this.storeFile = rootProject.file(storeFile)
                this.storePassword = storePassword
                this.keyAlias = keyAlias
                this.keyPassword = keyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfigs.findByName("release")?.let { signingConfig = it }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":glassphysics"))
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}
