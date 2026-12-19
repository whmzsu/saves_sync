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
 * release 签名参数优先读环境变量（CI 发版时由 GitHub Secrets 注入，runner 上不落
 * local.properties），其次读 `local.properties`（不提交版本库）。缺一项就当"没有签名配置"：
 * `assembleRelease` 仍能出包，只是未签名、装不上。绝不把口令写进版本库。
 *
 * keystore 放在仓库之外（`C:/Users/<user>/.savesync/savesync-release.jks`）：
 * 它一旦丢了，已安装的用户就再也装不上后续版本的升级包，而放在仓库里会被 `git clean -xdf` 带走。
 */
val signProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

/** 环境变量优先、local.properties 回落；空串按"没配"处理。 */
fun signSetting(envName: String, propName: String): String? =
    System.getenv(envName)?.takeIf { it.isNotBlank() }
        ?: signProps.getProperty(propName)?.takeIf { it.isNotBlank() }

val storeFileProp: String? = signSetting("SAVESYNC_STORE_FILE", "savesync.storeFile")
val storePassProp: String? = signSetting("SAVESYNC_STORE_PASSWORD", "savesync.storePassword")
val keyAliasProp: String = signSetting("SAVESYNC_KEY_ALIAS", "savesync.keyAlias") ?: "savesync"
val keyPassProp: String? = signSetting("SAVESYNC_KEY_PASSWORD", "savesync.keyPassword") ?: storePassProp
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
        // 0.2.0 = 云端版本保留 + 坏版本隔离这一批；0.3.0 = 模拟器整链验收修的那批
        // （Android 10 及以下启动即崩、恢复时 OOM、地址/文案几处）；0.3.1 = 扫描页"没找到目录"
        // 说清找过哪儿（只改文案 + 一个可选 SPI，不动数据）；0.3.2 = 上传/下载/备份全部流式化
        // （公式不变，云端版本名仍对得上，不需要迁移）；0.3.3 = 恢复不再把"本地多出文件"当成
        // 云端版本损坏，临时副本用完即删；0.3.4 = 同步时顺手回收服务端的 .tmp- 上传残骸；
        // 0.3.5 = 同步成功后把"云端 N 份存档版本"回写成真话（数不完不写 0），
        // 备份占用改成单遍走盘 + 逐根上报；0.3.6 = 云端回收站真正回收（归档满 90 天的删掉，
        // 以前只进不出，"90 天可回滚"是句空话）；0.3.7 = 第三个模拟器 DraStic（NDS，
        // 骨架 + 文件型槽位，路径三候选探测）；0.3.8 = 恢复页认领错模拟器（`nds:` 落到兜底
        // 被当成 PPSSPP，档明明在本地却写"云端有·本地没有"）+ 扫描页同 rootKey 多候选
        // 默认全勾、后一条把前一条顶掉（PPSSPP 因此显示 0 个存档）；0.3.9 = 第四个模拟器
        // melonDS（NDS，根就是 ROM 目录，只认同名 ROM 配对的 .sav/.ml0-.ml8，写回有
        // 扩展名白名单——这个目录里躺着 ROM，写错名字毁的是游戏本体）；
        // 0.3.10 = 恢复页默认勾选补上平台判据：异架构/异系统的云端档不再默认勾
        // （真机上 AVD 的 x64 档被默认勾进 arm64 手机的 melonDS 目录）；电池档 / 本机
        // 说不清架构时豁免，异平台档仍可手动勾。
        // 0.3.34 = 离线游戏名库接入：恢复页 / 待确认删除页的槽位名换成看得懂的游戏名，
        //  副标题保留原 ID；本地 PARAM.SFO 真名优先，查不到/库读失败一律回落原名
        // 0.3.35 = 名称库改多语言（zh/en/ja）：按系统/App 语言取名字，缺该语言按
        //  英文→中文→日文兜底；原始数据归档到 archive/name-db-raw/，不再随 APK 分发
        // 0.3.11 = 恢复前加适配器闸门 restoreBlocker：melonDS 的目标旁没有同名 ROM 时
        // 直接写进 problem、勾选前就能看见且不可勾（此前只有上传侧认孤儿档，恢复侧不设防，
        // 于是"删了 ROM 只剩 .sav"的档能在别的机器恢复成功、却永远读不到）；按目标父目录
        // 定点探测 5 种 ROM 扩展名，不判存档内容（0 字节是合法空 SRAM）。
        // 0.3.13 = 两处真机暴露的问题（K80）：
        // ① 扫描页同一目录的大小写别名各出一张卡（Roms/ROMs/roms 同一 inode），「全选」能把
        //    同一目录绑成三个根 → 存档数 ×3、传三次、恢复三遍；改为条目名一致才认定同目录，只留一条。
        // ② 主页把 pendingDelete 印成"待上传"（实际是"本地消失了、云端留着等你确认"），
        //    用户一直在等它自己传上去；文案改"待确认删除"，并把待办数按模拟器分别记（原来写的是全局总数）。
        // 0.3.14 = 扫描页两个入口逻辑（用户提的）：
        // ① 扫到了 App 却一个存档目录都没有时，卡上原来只有一句"回主页用「添加自定义」"，
        //    而那个弹窗的类型固定是"整个目录"——对 melonDS 这种靠 ROM+存档配对识别的模拟器
        //    是用错规则；改成卡片里当场可点的「手动指定 X 的目录」，类型锁成这个模拟器自己的。
        // ② 「添加自定义」进扫描页时不再在背后跑一遍全量扫描（新增 ScanUiState.scanned：
        //    没扫过就显示"还没有扫描"，不拿"没有找到支持的模拟器"骗人；取消即回主页）。
        // 0.3.15 = 两处（用户提的）：
        // ① 自定义目录的名称可以从已安装应用里选（只列有启动图标的第三方应用，不含系统应用），
        //    选中只填名字、不猜目录——`Android/data/<包名>` 在 Android 11+ 读不到，猜出来的路
        //    只会让用户以为"它自己找到了"。
        // ② 「同步存档（N）」的 N 去掉：那是 pendingDelete 的总数（等你决定删不删的条数），
        //    点同步并不会处理它；字段同时改名 pendingDecisionTotal，防止再被当成"待同步数"。
        // 0.3.27 = 3DS 接入（X 档第一条落地）：
        // ① 新增 ThreeDsAdapter：根 = `<user folder>/sdmc/Nintendo 3DS/<id0>/<id1>`，
        //    槽位 = `title/00040000/<tid8>` 整个游戏目录（`.metadata` 与存档目录成对，
        //    切细就得新增 SlotKind，代价远大于收益）。
        // ② 手输 user folder 也能绑上：SPI 加带默认实现的 `normalizeRootPath`，
        //    让适配器在落库前把路径下钻到身份目录——事后再改写目标会被写后核对判成"内容不符"。
        // ③ 恢复页/主页的模拟器名改为统一走 EmulatorNames，消掉第二份映射表。
        // ④ ColorOS 的 `GET_INSTALLED_APPS` 是**运行时权限**（prot=dangerous），
        //    v1.79 起声明并在真有的机型上请求；用户拒绝才退回 KnownPackages 逐个查。
        // versionCode 每次发版必须 +1
        // 0.3.36 = 游戏名库合并单文件 + 平台列（见 docs/设计-游戏显示名接入.md §4.5）
        // 0.3.37 = 名称库加载性能：进程缓存 + 工厂延迟加载 + 恢复/待确认 service 移出主线程
        //          （见 docs/设计-名称库加载性能.md；数据与检索规则不变）
        // 0.3.38 = 打包修复：名称库移出 composeResources，放进标准 androidMain/assets（0.3.38）
        //          （此前同一份 TSV 被挂载 + Compose 复制各打一次进 APK，见 docs/游戏名映射库.md）
        // 0.3.39 = 多设备可辨识：设备名（默认机型名 / 设置页可改）写进设备清单 name 行，
        //          版本行显示「来自 <名字>（短ID）」，恢复页顶部横幅带本机名
        //          （见 docs/设计-设备名称与版本可辨识.md）
        // 0.3.40 = 改名立即生效：设备名保存成功后立即重发本机清单（不等下次同步/恢复）；
        //          CI 动作升到 checkout@v7 / setup-java@v6 / cache@v6 / upload-artifact@v7
        // 0.3.41 = 取消自定义目录的文件数/条目数/体积上限（不再因体量禁止确认使用）
        // 0.3.42 = PSP 名称匹配：存档目录/即时存档名带 DATA00、SYSDATA、_1.02_0 等后缀时
        //          回退到 9 位基准标题 ID 查名称库（只换显示名，不改 gameId 与云端键）
        // 0.3.43 = melonDS 根免于「一级条目 > 200」宽目录拦截：其根就是 ROM 目录，
        //          600+ 个游戏时条目过千属正常形态，不能再因此禁用「确认使用」
        // 0.3.44 = 保留原始文件 mtime：上传写槽位旁路时间表（.meta/<versionKey>），
        //          恢复/本地回滚后把文件时间设回原值（PPSSPP 存档日期读 PARAM.SFO mtime）
        versionCode = 48
        versionName = "0.3.45"
    }

    signingConfigs {
        if (hasSigning) {
            create("release") {
                storeFile = file(storeFileProp!!)
                storePassword = storePassProp
                keyAlias = keyAliasProp
                keyPassword = keyPassProp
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
    // 离线游戏名库：0.3.38 起直接放在标准 Android assets 目录
    // `src/androidMain/assets/game-names.tsv`，由 Android 自动合并，无需在这里挂 srcDirs。
    // 历史坑：0.3.34–0.3.37 曾把 `composeResources/files/names/` 挂进 assets，同时 Compose 的
    // copyComposeResourcesToAndroidAssets 也会把该目录复制到
    // `assets/composeResources/<pkg>.generated.resources/files/names/`，导致同一份 4.8MB TSV
    // 在 APK 里出现两份。移出 composeResources 后只剩 `assets/game-names.tsv` 一份。

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

sqldelight {
    databases {
        create("SaveSyncDb") {
            packageName.set("dev.savesync.mobile.db")
            // 方言锁在 3.18，这是**刻意的**：Android 10 及以下（API ≤ 29）系统自带的 SQLite 是 3.22，
            // 用 3.24 方言写 `ON CONFLICT ... DO UPDATE` 会编译通过、装到这类机器上第一次写库就崩
            // （`near "ON": syntax error`，整机启动即挂）。低版本方言让编译器替真机把关：
            // 高版本语法在 build 阶段就报错，而不是等到用户装上才发现。
            dialect(libs.sqldelight.sqlite.dialect)
            // v1 是首版 schema，暂无 .sqm；首次变更表结构时再加迁移文件并打开 verifyMigrations
        }
    }
}

