import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 版本号单一来源：根目录 release.properties（发布脚本也读它，避免两处不一致）
val releaseProps = Properties().apply {
    rootProject.file("release.properties").inputStream().use { load(it) }
}

android {
    namespace = "com.watchclash.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.watchclash.app"
        // 覆盖旧系统：Android 5.0(API21) 起，含老鸿蒙 HarmonyOS 2/3/4（基于 AOSP）
        minSdk = 21
        // 保持 34：在 Android 15/16 上以兼容模式稳定运行，避免 edge-to-edge 等强制改动
        targetSdk = 34
        versionCode = releaseProps.getProperty("versionCode").toInt()
        versionName = releaseProps.getProperty("versionName")

        // 32/64 位通用包：安装时系统按设备 ABI 自动提取对应内核
        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a")
        }
    }

    // 签名凭据不写入公开源码：本地构建时把 keystore/release.jks 放回项目，
    // 并在 gradle.properties（不要提交）里设置下列属性；未设置时回退到通用值仅供本地调试。
    signingConfigs {
        create("release") {
            storeFile = rootProject.file("keystore/release.jks")
            storePassword = (findProperty("WC_STORE_PASSWORD") as String?) ?: "changeit"
            keyAlias = (findProperty("WC_KEY_ALIAS") as String?) ?: "watchclash"
            keyPassword = (findProperty("WC_KEY_PASSWORD") as String?) ?: "changeit"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("release")
        }
        debug {
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        jniLibs {
            // 必须为 true：把内核 .so 解压到可执行的 nativeLibraryDir，供运行时 exec。
            // false 会导致 extractNativeLibs=false，内核不落盘，直接 exec 会「文件不存在」。
            useLegacyPackaging = true
        }
        resources {
            excludes += setOf("META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*")
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("org.yaml:snakeyaml:2.2")
}
