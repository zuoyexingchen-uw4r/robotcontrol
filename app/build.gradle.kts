import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
} // kotlin / compose 插件版本由根 buildscript classpath 提供

// 本地 release 签名：口令只放本机 local.properties（已 gitignore），绝不入库。
// 本仓库是公开的，gradle.properties 里不能写明文密码。
val localProps = Properties().apply {
    rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}
fun ksProp(key: String, fallback: String): String =
    localProps.getProperty(key)?.takeIf { it.isNotBlank() }
        ?: (project.findProperty(key) as String?)?.takeIf { it.isNotBlank() }
        ?: fallback
val ksFile: String = ksProp("langya.storeFile", "keystore/langya-release.jks")
// 口令没有任何默认值：仓库是公开的，把默认口令写在这里等于把私钥口令公开。
// 只在 local.properties（已 gitignore）或 -Plangya.storePassword=… / gradle.properties
// 里显式提供时才算"配置了签名"。
val ksStorePass: String = ksProp("langya.storePassword", "")
val ksKeyAlias: String = ksProp("langya.keyAlias", "langya")
val ksKeyPass: String = ksProp("langya.keyPassword", "")

/** 只有 keystore 真实存在且两个口令都非空时才允许绑定 release 签名。 */
val ksReady: Boolean = rootProject.file(ksFile).exists() &&
    ksStorePass.isNotEmpty() && ksKeyPass.isNotEmpty()

android {
    namespace = "com.robomaster.control"
    compileSdk = 36
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "com.robomaster.control"
        minSdk = 24
        targetSdk = 36
        versionCode = 18
        versionName = "0.9.3"
    }

    signingConfigs {
        create("release") {
            // 三道闸门全过才绑定：keystore 真的存在 + 两个口令都非空。
            // 任何一条不满足就保持空签名（release 构建未签名），而不是塞一个占位口令
            // 去"成功"签名——那种包在真机上是装不上的，失败得越早越好。
            if (ksReady) {
                storeFile = rootProject.file(ksFile)
                storePassword = ksStorePass
                keyAlias = ksKeyAlias
                keyPassword = ksKeyPass
                enableV1Signing = true
                enableV2Signing = true
            } else {
                logger.lifecycle(
                    "[signing] 跳过 release 签名：keystore=${rootProject.file(ksFile).exists()} " +
                        "storePassword=${ksStorePass.isNotEmpty()} keyPassword=${ksKeyPass.isNotEmpty()}；" +
                        "在 local.properties 写 langya.storeFile / langya.storePassword / " +
                        "langya.keyAlias / langya.keyPassword 后重新构建"
                )
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (ksReady) signingConfig = signingConfigs.getByName("release")
        }
    }

    buildFeatures {
        viewBinding = true
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    packaging {
        resources.excludes += setOf("/META-INF/{AL2.0,LGPL2.1}")
    }

    // 不整块关 lint（老的 checkReleaseBuilds=false / abortOnError=false 已删），
    // 也不逐条 disable 规则：AGP 8.7.3 自带的 lint 31.7.x 与 Kotlin 2.2 的 K2 ABI 不兼容
    // （KaCallableMemberCall 由 class 变 interface），会让 Compose/lifecycle 的一串
    // UAST 检测器连环抛 IncompatibleClassChangeError。逐条 disable 等于把整个 Compose
    // lint 关掉，所以改成在 gradle.properties 用官方
    // `android.experimental.lint.version=31.9.2` 换用已适配 K2 的 lint，规则全部保留。
    // 若将来 AGP 升级到自带兼容 lint 的版本，删掉 gradle.properties 里那行即可。
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.4")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // ── Jetpack Compose + Material 3 Expressive ──
    // material3 1.4.0 起提供 MaterialExpressiveTheme / MotionScheme / ButtonGroup /
    // ToggleButton / 粗轨道 Slider 等 expressive API。
    implementation("androidx.compose.ui:ui:1.10.4")
    implementation("androidx.compose.ui:ui-graphics:1.10.4")
    implementation("androidx.compose.ui:ui-tooling-preview:1.10.4")
    implementation("androidx.compose.foundation:foundation:1.10.4")
    implementation("androidx.compose.material3:material3:1.4.0")
    implementation("androidx.compose.material:material-icons-core:1.7.8")
    debugImplementation("androidx.compose.ui:ui-tooling:1.10.4")

    // USB 串口库：支持 CH34x（CH340/341 原生驱动；CH343 走 CDC-ACM 驱动）
    implementation("com.github.mik3y:usb-serial-for-android:3.7.0")

    // 二维码解码（纯 Java，无 NDK）：扫码走视觉码流的 Y 平面，不额外开摄像头
    implementation("com.google.zxing:core:3.5.3")
}
