# 离线游戏名库（生成产物，进 git）

由 `savesync/tools/build_name_db.py` 从第三方原始数据生成。原始数据归档在 `archive/name-db-raw/`，
不进 git（见根 `.gitignore`）。本文件与 `savesync/composeApp/src/androidMain/assets/game-names.tsv`
都是**生成产物**，随源码分发（TSV 直接打进 APK assets，不进 composeResources），因此保留下列来源署名。

## 生成命令

```bash
python savesync/tools/build_name_db.py
```

前提：先按 `docs/游戏名映射库.md` 下载原始数据到 `archive/name-db-raw/` 下四个子目录。

## 产物

单文件 `game-names.tsv`：`platform ⇥ id ⇥ nameKey ⇥ nameZh ⇥ nameEn ⇥ nameJa`，共 60283 行
（中文 47605、英文 60283、日文 3989；英文非空的 60283 行里 59006 行含拉丁字母、
1277 行 ID 行是 CJK 原名兜底）。

| 行类型 | 行数 | 有中文名 | 有英文名 | 有日文名 | 键 |
|---|---:|---:|---:|---:|---|
| ID 固定（`psp`/`ps1`/`vita`/`3ds`） | 28660 | 15982 | 28660（含 1277 行 CJK 原名） | 3619 | `platform` + `id`，`nameKey` 留空 |
| 文件名派生（`3do`, `3ds`, `atari2600`, `atari5200`, `atari7800`, `gameandwatch`, `gamegear`, `gb`, `gba`, `gbc`, `gc`, `mastersystem`, `megadrive`, `msx`, `n64`, `nds`, `nes`, `ngp`, `ngpc`, `pcengine`, `pcenginecd`, `pokemini`, `ps1`, `psp`, `sega32x`, `segacd`, `snes`, `sufamiturbo`, `supergrafx`, `virtualboy`, `wii`, `wiiu`, `wonderswan`, `wonderswancolor`） | 31623 | 31623 | 31623 | 370 | `platform` + `nameKey`，`id` 留空（源无标题 ID，不编造） |

`nameZh / nameEn / nameJa` **不是三份翻译**：只有原始数据源明确给出对应语言的名字时才填，
没有来源就留空。运行时按「界面语言命中 → 英文 → 中文 → 日文 → 原 ID / 文件名」选第一个非空列。
文件名派生的同一英文名在不同平台各占一行；运行时先按当前平台查 `(platform, nameKey)`，
再查全局同名（只有各平台三个名字完全一致才采用，冲突不猜）。

## 语言归属判据

- PSP：NoPayStation `PSP_GAMES` 的 `Region=JP` 的 CJK `Name` 进日文列；`Region=ASIA` 的纯中文商品名
  （去掉体验版后缀、无假名/韩文）补中文列；只补已有键，不新增条目。
- PS1：NoPayStation `PSX_GAMES` 的 `Region=JP` 的 `Original Name` 经**归一化英文名完全相等** join 到
  已有 `ps1:` 键；同一英文名对应多个不同日文原名时跳过（PSX 商品编号 NP* 不在 GameDB 键里，无法按 ID 直连）。
- Vita：NoPayStation `PSV_GAMES` 的 `Region=JP` 的 CJK `Original Name` 进日文列；其他地区去掉
  `製品版` 等商店后缀后，仍含汉字且不含假名/韩文才进中文列（纯英文/纯「製品版」/日韩文留空）。
- 3DS：3dsdb release 的 `region=JP` 且名字含假名/汉字时进日文列；中文优先取 rom-name-cn，
  其次取 CN/HK/TW 地区的原生名；英文名沿用首次出现的 base name（与旧产物一致）。
- 文件名派生日文列：rom-name-cn 只有中英两列，日文按**同平台**归一化英文名从 NoPayStation 与 3dsdb
  的「英文名 → 日文原名」精确 join；同一 `(platform, nameKey)` 出现多个不同日文名时跳过，宁缺勿错。

## 归一化规则（Kotlin 侧必须一致）

`NFKC → 小写 → 去 ()/[] 内容 → 只留 [0-9a-z中文]`。改这里必须同步改 Kotlin `GameNames.normalize`。

## 清洗规则

- Vita 名称尾部的固件要求标注（如 `(3.61+!) [3.63]`）在写入产物前剥掉；只匹配成对且位于末尾的形态，
  不动 `Disney Infinity 2.0` 这类标题里的版本号。原始 NPS 数据里共命中 834 条。
- Vita 中文列还会剥掉 `製品版` / `(中英韓文版)` 商店后缀，并只保留纯中文名；避免把商店商品名或
  日文/韩文原名误填进中文列。
- ID 行的 ID 保持原样：PSP 用 `SAVEDATA/<目录名>`，非标准 serial 也可能是自制游戏的真实目录名，
  不做按形状过滤；PS1/3DS 同理。

## 数据来源与许可

| 平台 | 来源 | 许可 / 署名 |
|---|---|---|
| PSP / PSX serial→英文名 | [niemasd/GameDB](https://github.com/niemasd/GameDB) | GPL-3.0；数据来自 UMDatabase / PSXDatacenter / Redump |
| 3DS title ID→原生名 | [ghost-land/3dsdb](https://github.com/ghost-land/3dsdb) | GPL-3.0 |
| Vita Title ID→原名/英文名 | [NoPayStation](https://nopaystation.org/) | 见站点说明 |
| 英文名→中文名 | [yingw/rom-name-cn](https://github.com/yingw/rom-name-cn)（原始库；TonnyD0 的 fork 内容与其完全一致） | 仓库未附 LICENSE 文件，仅署名来源 |

查不到一律兜底显示原 gameId / 文件名，不编造名字。

> **许可边界**：本文件描述的 `game-names.tsv` 是第三方数据的整理产物，**不在 SaveSync 源码的 MIT 许可范围内**；
> 生成脚本 `build_name_db.py` 适用 MIT。完整声明见仓库根 `NOTICE.md`。
