import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.sqldelight)
}

/**
 * release 签名参数从 `local.properties`（不提交版本库）读，缺一项就当"没有签名配置"：
 * `assembleRelease` 仍能出包，只是未签名、装不上。绝不把口令写进这个文件。
 *
 * keystore 放在仓库之外（`C:/Users/<user>/.savesync/savesync-release.jks`）：
 * 它一旦丢了，已安装的用户就再也装不上后续版本的升级包，而放在仓库里会被 `git clean -xdf` 带走。
 */
val signProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
val storeFileProp: String? = signProps.getProperty("savesync.storeFile")?.takeIf { it.isNotBlank() }
val storePassProp: String? = signProps.getProperty("savesync.storePassword")?.takeIf { it.isNotBlank() }
val hasSigning = storeFileProp != null && storePassProp != null && file(storeFileProp).exists()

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

    signingConfigs {
        if (hasSigning) {
            create("release") {
                storeFile = file(storeFileProp!!)
                storePassword = storePassProp
                keyAlias = signProps.getProperty("savesync.keyAlias", "savesync")
                keyPassword = signProps.getProperty("savesync.keyPassword", storePassProp)
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            // 没有签名配置时保持未签名（debug 用不着它，release 也不会因为缺 keystore 就构建失败）
            signingConfig = signingConfigs.findByName("release")
        }
    }

    lint {
        /**
         * `targetSdk = 29` 是架构定稿（§6.1 / §13）：只有它才能靠 `requestLegacyExternalStorage`
         * 直接按路径读写 `/sdcard`，而整个同步引擎都建立在"给定绝对路径就能读写"之上。
         * 这条 lint 规则检查的是"能不能上 Google Play"，而本应用是自己装 APK，不打算上架——
         * 所以只关这一条，其余 lint 仍按默认执行（`lintVitalRelease` 是 fatal 级别的门）。
         */
        disable += "ExpiredTargetSdkVersion"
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

