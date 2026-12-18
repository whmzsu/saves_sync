# NOTICE

SaveSync 的**源代码**按根目录 `LICENSE` 的 MIT 许可发布（Copyright (c) 2026 Hongming Wu）。
本文件列出**不在 MIT 范围内**的随仓库/随 APK 分发的内容及其来源。

## 离线游戏名库（`game-names.tsv`）

文件：`savesync/composeApp/src/androidMain/assets/game-names.tsv`（约 60,283 行，生成产物，进 git 与 APK）。
生成脚本：`savesync/tools/build_name_db.py`；详细来源与生成规则见 `savesync/tools/name-db-MANIFEST.md` 与 `docs/游戏名映射库.md`。
**生成脚本本身是 SaveSync 源代码，适用 MIT；生成的 TSV 数据不适用 MIT**，按下列上游各自条款与署名使用。

| 用途 | 上游 | 许可 / 条款 |
|---|---|---|
| PSP / PSX 序号 → 英文名 | [niemasd/GameDB](https://github.com/niemasd/GameDB) | GPL-3.0（数据源自 UMDatabase / PSXDatacenter / Redump） |
| 3DS title ID → 原生名 | [ghost-land/3dsdb](https://github.com/ghost-land/3dsdb) | GPL-3.0 |
| Vita / PSP / PSX 名称与地区 | [NoPayStation](https://nopaystation.org/) | 站点说明（无标准开源许可） |
| 英文名 → 中文名 | [yingw/rom-name-cn](https://github.com/yingw/rom-name-cn) | 仓库未附 LICENSE，仅署名来源 |

说明：

- 本 TSV 是对上述公开元数据（游戏名、序号、标题 ID 等事实性信息）的**整理与归一化产物**，不是上游仓库的代码，也不是其完整数据库的复制；
  如上游权利人认为某部分不应被再分发，按对应来源的条款处理或在下一次生成时剔除。
- 上游许可以其仓库当前 `LICENSE` 为准；`rom-name-cn` 未声明许可，故仅作署名引用，不声称对其拥有任何权利。
- 运行时会按 `docs/游戏名映射库.md` 的规则回退到原 gameId / 文件名；不在本表内的名字不编造。

## 其他随仓库分发的内容

| 内容 | 位置 | 说明 |
|---|---|---|
| App 图标 / 品牌资源 | `savesync/composeApp/src/androidMain/res/` 等 | 由 `savesync/tools/gen_icon.py` 生成，不在 MIT 范围 |
| 真机截图与调研截图 | `docs/screenshots/`、`docs/` 下图片 | 仅作项目记录，不在 MIT 范围 |
| 历史归档 | `archive/` | 仅作溯源；第三方内容归各自权利人（原始名称库数据已被 `.gitignore` 排除，不进 git） |
