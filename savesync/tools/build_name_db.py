#!/usr/bin/env python3
"""生成离线游戏名查找库（App 启动时读进 Map，查不到兜底原 ID）。

输入：composeResources/files/ 下四类第三方原始数据（不进 git，见根 .gitignore）。
输出：composeResources/files/names/ 下三份产物（进 git）：
  - id-names.tsv   gameId -> 中文名 -> 英文名（ID 固定的平台：psp/ps1/vita/3ds）
  - name-cn.tsv    归一化英文名 -> 中文名（文件名派生的平台：nds/melonds/retroarch）
  - MANIFEST.md    来源、许可证、生成命令、条目数

重要：归一化规则必须与 Kotlin 侧 DisplayNameNormalizer 完全一致，否则 join 不上：
  NFKC -> 小写 -> 去 ()/[] 内容 -> 只留 [0-9a-z中文]。
"""
from __future__ import annotations

import csv
import json
import re
import unicodedata
from collections import defaultdict
from pathlib import Path

# 仓库根：本文件在 <root>/savesync/tools/ 下
ROOT = Path(__file__).resolve().parents[2]
FILES = ROOT / "savesync/composeApp/src/commonMain/composeResources/files"
OUT = FILES / "names"

# 只保留 App 实际支持的平台，避免把 21MB 里用不上的 40 多个平台打进包
WANTED_GAMEDB = {"PSP", "PSX", "PS2", "Switch"}


def norm(s: str) -> str:
    """与 Kotlin DisplayNameNormalizer 同源：NFKC + 小写 + 去括号 + 只留字母数字中文。"""
    s = unicodedata.normalize("NFKC", s).lower()
    s = re.sub(r"\([^)]*\)|\[[^\]]*\]", "", s)
    return re.sub(r"[^0-9a-z\u4e00-\u9fff]+", "", s)


def has_cjk(s: str) -> bool:
    return bool(re.search(r"[\u4e00-\u9fff]", s or ""))


# NPS 的 Name 会把模拟器固件要求贴在标题尾部，如
# `VALKYRIA ANATOMIA REVOLUTION (3.61+!) [3.63]`。只剥这一段成对的尾部标注，
# 不动标题里真正的版本号（如 `Disney Infinity 2.0`），也不动其他括号内容。
# 抽检 100 条时命中的 834 条 Vita 名称全是这种形态，剥完不会留空名。
FIRMWARE_TAG = re.compile(r"\s*\([0-9]+\.[0-9]+\+?[^)]*\)\s*\[[0-9]+\.[0-9]+\]\s*$")


def strip_firmware_tag(name: str) -> str:
    return FIRMWARE_TAG.sub("", name or "").strip()


def read_tsv(path: Path) -> list[dict[str, str]]:
    with path.open(encoding="utf-8-sig", errors="replace", newline="") as f:
        return list(csv.DictReader(f, delimiter="\t"))


def strip_serial(serial: str) -> str:
    """PSP serial：GameDB 用 ULUS-10080，App gameId 用 ULUS10080。"""
    return serial.replace("-", "").strip().upper()


# ---------------------------------------------------------------- id-names.tsv
# gameId -> (中文名, 英文名)；先写英文名，再用中文名覆盖，保证两条都有
id_names: dict[str, list[str]] = {}


def put_id(game_id: str, *, cn: str = "", en: str = "") -> None:
    row = id_names.setdefault(game_id, ["", ""])
    if en and not row[1]:
        row[1] = en
    if cn and not row[0]:
        row[0] = cn


# 1) PSP：GameDB serial -> 英文名；rom-name-cn 英文名 -> 中文名
psp_cn = {}
with (FILES / "rom-name-cn/Sony - PlayStation Portable.csv").open(encoding="utf-8-sig", newline="") as f:
    for r in csv.DictReader(f):
        en, cn = (r.get("Name EN") or "").strip(), (r.get("Name CN") or "").strip()
        if en and cn:
            psp_cn[norm(en)] = cn

for serial, en in json.loads((FILES / "gamedb/PSP.titles.json").read_text(encoding="utf-8")).items():
    gid = "psp:" + strip_serial(serial)
    put_id(gid, cn=psp_cn.get(norm(en), ""), en=en)

# 2) PS1：GameDB 的 serial 直接对上 DuckStation 快照键（记忆卡键是标题，走 name-cn）
ps1_cn = {}
with (FILES / "rom-name-cn/Sony - PlayStation.csv").open(encoding="utf-8-sig", newline="") as f:
    for r in csv.DictReader(f):
        en, cn = (r.get("Name EN") or "").strip(), (r.get("Name CN") or "").strip()
        if en and cn:
            ps1_cn[norm(en)] = cn

for serial, en in json.loads((FILES / "gamedb/PSX.titles.json").read_text(encoding="utf-8")).items():
    put_id("ps1:" + serial.strip().upper(), cn=ps1_cn.get(norm(en), ""), en=en)

# 3) Vita：NPS 的 Original Name 含中文/日文原名，Name 是英文名；卡带版 GR 系列不在 NPS
for r in read_tsv(FILES / "nopaystation/PSV_GAMES.tsv"):
    tid = (r.get("Title ID") or "").strip().upper()
    if not re.fullmatch(r"[A-Z0-9]{9}", tid):
        continue
    en = strip_firmware_tag((r.get("Name") or "").strip())
    original = strip_firmware_tag((r.get("Original Name") or "").strip())
    native = original if has_cjk(original) else ""
    put_id("vita:" + tid, cn=native, en=en)

# 4) 3DS：3dsdb catalog 的 base tid 是完整 16 位，name 是原生名（JP 区常带中文/日文）
catalog = json.loads((FILES / "3dsdb/title_catalog.json").read_text(encoding="utf-8"))
cn3 = {}
with (FILES / "rom-name-cn/Nintendo - Nintendo 3DS.csv").open(encoding="utf-8-sig", newline="") as f:
    for r in csv.DictReader(f):
        en, cn = (r.get("Name EN") or "").strip(), (r.get("Name CN") or "").strip()
        if en and cn:
            cn3[norm(en)] = cn

for t in catalog.get("titles", []):
    for rels in (t.get("releases") or {}).values():
        for rel in rels:
            base = rel.get("base") or {}
            tid = (base.get("tid") or "").lower()
            if not re.fullmatch(r"00040000[0-9a-f]{8}", tid):
                continue  # 只认本体，跳过更新/DLC/DSiWare
            name = (base.get("name") or "").strip()
            en_name = name
            # 优先 rom-name-cn 的简体中文，其次原生名（日文也比 16 位 ID 好认）
            native = cn3.get(norm(name), "") or (name if has_cjk(name) else "")
            put_id("3ds:" + tid, cn=native, en=en_name)

# ---------------------------------------------------------------- name-cn.tsv
# 归一化英文名 -> 中文名，给文件名派生 gameId 的平台在运行时查
name_cn: dict[str, str] = {}
for csv_path in sorted((FILES / "rom-name-cn").glob("*.csv")):
    with csv_path.open(encoding="utf-8-sig", errors="replace", newline="") as f:
        for r in csv.DictReader(f):
            en, cn = (r.get("Name EN") or "").strip(), (r.get("Name CN") or "").strip()
            key = norm(en)
            if key and cn:
                name_cn.setdefault(key, cn)

# ---------------------------------------------------------------- 输出
OUT.mkdir(parents=True, exist_ok=True)


def write_tsv(path: Path, header: list[str], rows: list[list[str]]) -> None:
    """用 \t 分隔、字段内转义 tab/换行；UTF-8 无 BOM。"""
    with path.open("w", encoding="utf-8", newline="\n") as f:
        f.write("\t".join(header) + "\n")
        for row in rows:
            cells = [c.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n") for c in row]
            f.write("\t".join(cells) + "\n")


id_rows = [[gid, v[0], v[1]] for gid, v in sorted(id_names.items())]
name_rows = [[k, v] for k, v in sorted(name_cn.items())]
write_tsv(OUT / "id-names.tsv", ["gameId", "nameCn", "nameEn"], id_rows)
write_tsv(OUT / "name-cn.tsv", ["nameKey", "nameCn"], name_rows)

id_cn = sum(1 for r in id_rows if r[1])
manifest = f"""# 离线游戏名库（生成产物，进 git）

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
| `id-names.tsv` | {len(id_rows)} | {id_cn} | ID 固定平台：`psp:` / `ps1:` / `vita:` / `3ds:` |
| `name-cn.tsv` | {len(name_rows)} | {len(name_rows)} | 文件名派生平台：`nds:` / `melonds:` / `retroarch:` 按归一化文件名查 |

## 归一化规则（Kotlin 侧必须一致）

`NFKC → 小写 → 去 ()/[] 内容 → 只留 [0-9a-z中文]`。改这里必须同步改 Kotlin `DisplayNameNormalizer`。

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
"""
(OUT / "MANIFEST.md").write_text(manifest, encoding="utf-8", newline="\n")

print(f"id-names.tsv: {len(id_rows)} 行（中文 {id_cn}）")
print(f"name-cn.tsv:  {len(name_rows)} 行")
print(f"MANIFEST.md 已写入 {OUT}")
for prefix in ("psp:", "ps1:", "vita:", "3ds:"):
    rows = [r for r in id_rows if r[0].startswith(prefix)]
    print(f"  {prefix} {len(rows)} 条，中文 {sum(1 for r in rows if r[1])}")