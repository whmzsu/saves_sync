# 离线游戏名库（生成产物，进 git）

由 `savesync/tools/build_name_db.py` 从第三方原始数据生成。原始数据归档在 `archive/name-db-raw/`，
不进 git（见根 `.gitignore`）；本目录是**生成产物**，可随源码分发，因此保留下列来源署名。

## 生成命令

```bash
python savesync/tools/build_name_db.py
```

前提：先按 `docs/游戏名映射库.md` 下载原始数据到 `archive/name-db-raw/` 下四个子目录。

## 产物

| 文件 | 行数 | 有中文名 | 有日文名 | 用途 |
|---|---:|---:|---:|---|
| `id-names.tsv` | 28660 | 15994 | 2620 | ID 固定平台：`psp:` / `ps1:` / `vita:` / `3ds:` |
| `name-localized.tsv` | 27378 | 27378 | 0 | 文件名派生平台：`nds:` / `melonds:` / `retroarch:` 按归一化文件名查 |

四列 TSV 均为 `nameZh / nameEn / nameJa`，**不是三份翻译**：只有原始数据源明确给出地区名时才填对应列，
没有来源就留空。运行时按「界面语言命中 → 英文 → 中文 → 日文 → 原 ID / 文件名」选第一个非空列。

## 语言归属判据

- Vita：NoPayStation 的 `Region=JP` 时 `Original Name` 进日文列，其他地区的 CJK 原名进中文列。
- 3DS：3dsdb release 的 `region=JP` 且名字含假名/汉字时进日文列；中文优先取 rom-name-cn，
  其次取 CN/HK/TW 地区的原生名；英文名沿用首次出现的 base name（与旧产物一致）。
- PSP / PS1 / 文件名派生平台：现有原始数据只有中英两列，日文列为空，不臆造译名。

## 归一化规则（Kotlin 侧必须一致）

`NFKC → 小写 → 去 ()/[] 内容 → 只留 [0-9a-z中文]`。改这里必须同步改 Kotlin `GameNames.normalize`。

## 清洗规则

- Vita 名称尾部的固件要求标注（如 `(3.61+!) [3.63]`）在写入产物前剥掉；只匹配成对且位于末尾的形态，
  不动 `Disney Infinity 2.0` 这类标题里的版本号。原始 NPS 数据里共命中 834 条。
- `id-names.tsv` 的键保持原样：PSP 用 `SAVEDATA/<目录名>`，非标准 serial 也可能是自制游戏的真实目录名，
  不做按形状过滤；PS1/3DS 同理。

## 数据来源与许可

| 平台 | 来源 | 许可 / 署名 |
|---|---|---|
| PSP / PSX serial→英文名 | [niemasd/GameDB](https://github.com/niemasd/GameDB) | GPL-3.0；数据来自 UMDatabase / PSXDatacenter / Redump |
| 3DS title ID→原生名 | [ghost-land/3dsdb](https://github.com/ghost-land/3dsdb) | 见仓库 LICENSE |
| Vita Title ID→原名/英文名 | [NoPayStation](https://nopaystation.org/) | 见站点说明 |
| 英文名→中文名 | [yingw/rom-name-cn](https://github.com/yingw/rom-name-cn)（原始库；TonnyD0 的 fork 内容与其完全一致） | 仓库未附 LICENSE 文件，仅署名来源 |

查不到一律兜底显示原 gameId / 文件名，不编造名字。
