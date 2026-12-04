plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.gameinstaller"
    compileSdk = 34

    defaultConfig {
        applicationId = "dev.gameinstaller"
        minSdk = 26
        targetSdk = 34
        versionCode = 3
        versionName = "0.3"
        ndk { abiFilters += listOf("arm64-v8a") }
    }
    // постійний ключ підпису, щоб нові збірки встановлювалися поверх старих
    signingConfigs {
        create("fixed") {
            storeFile = file("gameinstaller.jks"); storePassword = "gameinstaller"
            keyAlias = "gi"; keyPassword = "gameinstaller"
        }
    }
    buildTypes {
        getByName("debug") { signingConfig = signingConfigs.getByName("fixed") }
        getByName("release") { signingConfig = signingConfigs.getByName("fixed") }
    }
    // libunarc.so це виконуваний файл unarc (збирається в CI через NDK і кладеться в jniLibs).
    // Щоб він з'явився в nativeLibraryDir і міг запускатися, бібліотеки мають розпаковуватися.
    packaging { jniLibs { useLegacyPackaging = true; keepDebugSymbols += "**/libunarc.so" } }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("org.tukaani:xz:1.9")              // LZMA для заголовка Inno
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.2")
    testImplementation("junit:junit:4.13.2")
}
