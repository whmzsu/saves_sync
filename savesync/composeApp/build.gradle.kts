import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.sqldelight)
}

kotlin {
    androidTarget {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    sourceSets {
        commonMain.dependencies {
            implementation(compose.runtime)
            implementation(compose.foundation)
            implementation(compose.material3)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.sqldelight.runtime)
            implementation(libs.sqldelight.coroutines)
            implementation(libs.ktor.client.core)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.ktor.client.mock)
            implementation(libs.kotlinx.coroutines.test)
        }
        androidMain.dependencies {
            implementation(libs.androidx.activity.compose)
            implementation(libs.androidx.core.ktx)
            implementation(libs.kotlinx.coroutines.android)
            implementation(libs.sqldelight.android.driver)
            implementation(libs.ktor.client.okhttp)
        }
    }
}

android {
    namespace = "dev.savesync.mobile"
    compileSdk = 35
    // 本机已安装 37.0.0，显式指定避免 AGP 联网拉默认版本
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "dev.savesync.mobile"
        minSdk = 24
        // 架构定稿：targetSdk 29 + requestLegacyExternalStorage（§6.1 / §13）
        targetSdk = 29
        // 版本号（v1.50 起跟上功能节奏）：0.1.x 是 M0–M9 自用阶段，
        // 0.2.0 = 云端版本保留 + 坏版本隔离这一批，versionCode 每次发版必须 +1
        versionCode = 2
        versionName = "0.2.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    sourceSets["main"].manifest.srcFile("src/androidMain/AndroidManifest.xml")
    sourceSets["main"].res.srcDirs("src/androidMain/res")

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

sqldelight {
    databases {
        create("SaveSyncDb") {
            packageName.set("dev.savesync.mobile.db")
            // 默认方言不支持 UPSERT（ON CONFLICT ... DO UPDATE），显式指定 3.24+
            dialect(libs.sqldelight.sqlite.dialect)
            // v1 是首版 schema，暂无 .sqm；首次变更表结构时再加迁移文件并打开 verifyMigrations
        }
    }
}

