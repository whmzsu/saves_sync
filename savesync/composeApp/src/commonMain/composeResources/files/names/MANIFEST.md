# 离线游戏名库（生成产物，进 git）

由 `savesync/tools/build_name_db.py` 从第三方原始数据生成。原始数据不进 git（见根 `.gitignore`）；
本目录是**生成产物**，可随源码分发，因此保留了下列来源署名。

## 生成命令

```bash
python savesync/tools/build_name_db.py
```

前提：先按 `docs/游戏名映射库.md` 下载原始数据到 `composeResources/files/` 下四个子目录。

## 产物

| 文件 | 行数 | 有中文名 | 用途 |
|---|---:|---:|---|
| `id-names.tsv` | 28660 | 17511 | ID 固定平台：`psp:` / `ps1:` / `vita:` / `3ds:` |
| `name-cn.tsv` | 27378 | 27378 | 文件名派生平台：`nds:` / `melonds:` / `retroarch:` 按归一化文件名查 |

## 归一化规则（Kotlin 侧必须一致）

`NFKC → 小写 → 去 ()/[] 内容 → 只留 [0-9a-z中文]`。改这里必须同步改 Kotlin `DisplayNameNormalizer`。

## 数据来源与许可

| 平台 | 来源 | 许可 / 署名 |
|---|---|---|
| PSP / PSX serial→英文名 | [niemasd/GameDB](https://github.com/niemasd/GameDB) | GPL-3.0；数据来自 UMDatabase / PSXDatacenter / Redump |
| 3DS title ID→原生名 | [ghost-land/3dsdb](https://github.com/ghost-land/3dsdb) | GPL-3.0 |
| Vita Title ID→原名/英文名 | [NoPayStation](https://nopaystation.org/) | 社区数据站，来源见其站点说明 |
| 英文名→中文名 | [TonnyD0/rom-name-cn](https://github.com/TonnyD0/rom-name-cn) | 仓库未附 LICENSE 文件，译名版权归原作者/社区；在此署名 |

来源数据与生成脚本一并公开，便于核对与复现。查不到一律兜底显示原 gameId / 文件名，不编造名字。
