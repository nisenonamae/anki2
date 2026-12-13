plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val run = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()

android {
    namespace = "com.nisenonamae.anki2"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.nisenonamae.anki2"
        minSdk = 26
        targetSdk = 34
        versionCode = run
        versionName = "1.0.$run"
    }

    // 籠城と同じ鍵。同じ鍵で署名しておくと、更新のたびにアンインストールしなくて済む
    signingConfigs {
        create("rojo") {
            storeFile = file("rojo.keystore")
            storePassword = "rojorojo"
            keyAlias = "rojo"
            keyPassword = "rojorojo"
        }
    }
    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("rojo")
        }
        getByName("debug") {
            signingConfig = signingConfigs.getByName("rojo")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.webkit:webkit:1.12.1")
}
