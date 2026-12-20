plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.rabbitc.subway"
    compileSdk = 35
    buildToolsVersion = "35.0.1"

    defaultConfig {
        applicationId = "com.rabbitc.subway"
        minSdk = 31
        targetSdk = 35
        versionCode = 262
        versionName = "1.3.6"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    flavorDimensions += listOf("edition")
    productFlavors {
        // 2026-12-05 起只保留 full：全量线网数据（ocr / lite / tiny 均已删）
        // 保留 flavor 维度是为了让 APK 路径与 versionName 后缀（-full）不变
        create("full") {
            dimension = "edition"
            versionNameSuffix = "-full"
        }
    }

    // release 用本机的调试签名库签。
    // 理由：这个应用不上架商店，之前装过的包（含上面那些 release）都是 debug 签名；
    // 换成一把新 key 会出现「签名冲突装不上，必须卸载重装」，而卸载会连本地数据一起清掉。
    // 代价是这个 key 绑在机器上：换电脑发布，要把 ~/.android/debug.keystore 一起带走。
    signingConfigs {
        create("edition") {
            val debugStore = File(System.getProperty("user.home"), ".android/debug.keystore")
            if (debugStore.exists()) {
                storeFile = debugStore
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("edition")
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    sourceSets {
        getByName("main") {
            assets {
                srcDirs("src\\main\\assets", "src\\main\\assets")
            }
        }
    }
    // AI 真实调用测试：把 shell/env 的 key 透传给 test JVM（daemon 不继承新 shell 的 env）
    tasks.withType<Test>().configureEach {
        val key = System.getenv("DEEPSEEK_API_KEY") ?: System.getProperty("DEEPSEEK_API_KEY") ?: ""
        systemProperty("DEEPSEEK_API_KEY", key)
        environment("DEEPSEEK_API_KEY", key)
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
    }
}

dependencies {
    implementation(libs.gson)
    implementation(libs.appcompat)
    implementation(libs.material)
    implementation(libs.activity)
    implementation(libs.constraintlayout)
    implementation(libs.cardview)
    implementation(libs.recyclerview)
    // 求职助手（JD 解析 / 评分 / AI 招呼语与简历）
    implementation(libs.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    testImplementation(libs.junit)
    androidTestImplementation(libs.ext.junit)
    androidTestImplementation(libs.espresso.core)
}

