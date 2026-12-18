#!/usr/bin/env python3
"""生成离线游戏名查找库（App 启动时读进 Map，查不到兜底原 ID）。

输入：archive/name-db-raw/ 下四类第三方原始数据（不进 git，见根 .gitignore）。
输出：composeResources/files/names/ 下三份产物（进 git）：
  - id-names.tsv        gameId → 中文名 / 英文名 / 日文名（ID 固定的平台）
  - name-localized.tsv  归一化英文名 → 中文名 / 英文名 / 日文名（文件名派生的平台）
  - MANIFEST.md         来源、许可证、生成命令、条目数

重要：归一化规则必须与 Kotlin 侧 GameNames.normalize 完全一致，否则 join 不上：
  NFKC -> 小写 -> 去 ()/[] 内容 -> 只留 [0-9a-z中文]。

语言列不是翻译：只取原始数据里明确带地区标记的名字（NPS 的 Region、3dsdb 的
release region），没有来源就留空，由运行时按「当前语言 → 英文 → 中文 → 日文」兜底。
"""
from __future__ import annotations

import csv
import json
import re
import unicodedata
from pathlib import Path

# 仓库根：本文件在 <root>/savesync/tools/ 下
ROOT = Path(__file__).resolve().parents[2]
RAW = ROOT / "archive/name-db-raw"
FILES = ROOT / "savesync/composeApp/src/commonMain/composeResources/files"
OUT = FILES / "names"

# 只保留 App 实际支持的平台，避免把 21MB 里用不上的 40 多个平台打进包
WANTED_GAMEDB = {"PSP", "PSX", "PS2", "Switch"}


def norm(s: str) -> str:
    """与 Kotlin GameNames.normalize 同源：NFKC + 小写 + 去括号 + 只留字母数字中文。"""
    s = unicodedata.normalize("NFKC", s).lower()
    s = re.sub(r"\([^)]*\)|\[[^\]]*\]", "", s)
    return re.sub(r"[^0-9a-z\u4e00-\u9fff]+", "", s)


def has_cjk(s: str) -> bool:
    return bool(re.search(r"[\u4e00-\u9fff\u3040-\u30ff]", s or ""))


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


def read_name_csv(path: Path) -> dict[str, tuple[str, str]]:
    """归一化英文名 → (原名, 中文名)。原名用于 name-localized.tsv 的英文列。"""
    out: dict[str, tuple[str, str]] = {}
    with path.open(encoding="utf-8-sig", errors="replace", newline="") as f:
        for r in csv.DictReader(f):
            en, cn = (r.get("Name EN") or "").strip(), (r.get("Name CN") or "").strip()
            key = norm(en)
            if key and cn:
                out.setdefault(key, (en, cn))
    return out


# ---------------------------------------------------------------- id-names.tsv
# gameId -> [中文名, 英文名, 日文名]；先写英文，再用中文/日文填，保证各列都有
id_names: dict[str, list[str]] = {}


def put_id(game_id: str, *, zh: str = "", en: str = "", ja: str = "") -> None:
    row = id_names.setdefault(game_id, ["", "", ""])
    if en and not row[1]:
        row[1] = en
    if zh and not row[0]:
        row[0] = zh
    if ja and not row[2]:
        row[2] = ja


# 1) PSP：GameDB serial -> 英文名；rom-name-cn 英文名 -> 中文名（无日文来源）
psp_cn = read_name_csv(RAW / "rom-name-cn/Sony - PlayStation Portable.csv")
for serial, en in json.loads((RAW / "gamedb/PSP.titles.json").read_text(encoding="utf-8")).items():
    gid = "psp:" + strip_serial(serial)
    hit = psp_cn.get(norm(en), ("", ""))
    put_id(gid, zh=hit[1], en=en)

# 2) PS1：GameDB 的 serial 直接对上 DuckStation 快照键（记忆卡键是标题，走 name-localized）
ps1_cn = read_name_csv(RAW / "rom-name-cn/Sony - PlayStation.csv")
for serial, en in json.loads((RAW / "gamedb/PSX.titles.json").read_text(encoding="utf-8")).items():
    hit = ps1_cn.get(norm(en), ("", ""))
    put_id("ps1:" + serial.strip().upper(), zh=hit[1], en=en)

# 3) Vita：NPS 的 Original Name 带地区标记，Name 是英文名。
# Region=JP 的原名归日文列，其他地区（多为 ASIA 繁中）的 CJK 原名归中文列。
for r in read_tsv(RAW / "nopaystation/PSV_GAMES.tsv"):
    tid = (r.get("Title ID") or "").strip().upper()
    if not re.fullmatch(r"[A-Z0-9]{9}", tid):
        continue
    en = strip_firmware_tag((r.get("Name") or "").strip())
    original = strip_firmware_tag((r.get("Original Name") or "").strip())
    put_id("vita:" + tid, en=en)  # 英文名先落行，不能因为没有 CJK 原名就丢掉整条
    if not has_cjk(original):
        continue
    region = (r.get("Region") or "").strip().upper()
    put_id("vita:" + tid, ja=original if region == "JP" else "",
           zh=original if region != "JP" else "")

# 4) 3DS：3dsdb catalog 的 base tid 是完整 16 位，release 自带地区。
# en 沿用首次出现的 base name（与旧产物一致），中文优先 rom-name-cn，
# 日文取 JP 地区且含 CJK 的 base name；不凭字形猜语言。
catalog = json.loads((RAW / "3dsdb/title_catalog.json").read_text(encoding="utf-8"))
cn3 = read_name_csv(RAW / "rom-name-cn/Nintendo - Nintendo 3DS.csv")
for t in catalog.get("titles", []):
    for rels in (t.get("releases") or {}).values():
        for rel in rels:
            base = rel.get("base") or {}
            tid = (base.get("tid") or "").lower()
            if not re.fullmatch(r"00040000[0-9a-f]{8}", tid):
                continue  # 只认本体，跳过更新/DLC/DSiWare
            name = (base.get("name") or "").strip()
            region = (base.get("region") or "").strip().upper()
            if not id_names.get("3ds:" + tid, ["", "", ""])[1]:
                # 首次出现的标题即旧产物的 nameEn，保持键和英文名稳定
                hit = cn3.get(norm(name), ("", ""))
                native_zh = hit[1] if hit[1] else (name if has_cjk(name) and region != "JP" else "")
                native_ja = name if has_cjk(name) and region == "JP" else ""
                put_id("3ds:" + tid, zh=native_zh, en=name, ja=native_ja)
            elif region == "JP" and has_cjk(name):
                put_id("3ds:" + tid, ja=name)
            elif region in {"CN", "HK", "TW"} and has_cjk(name):
                put_id("3ds:" + tid, zh=name)

# ---------------------------------------------------------------- name-localized.tsv
# 归一化英文名 -> [中文名, 英文名, 日文名]，给文件名派生 gameId 的平台在运行时查
name_localized: dict[str, list[str]] = {}
for csv_path in sorted((RAW / "rom-name-cn").glob("*.csv")):
    for key, (en, cn) in read_name_csv(csv_path).items():
        row = name_localized.setdefault(key, ["", "", ""])
        if not row[0]:
            row[0] = cn
        if not row[1]:
            row[1] = en
        # rom-name-cn 只有中英两列，日文列留空，运行时按语言优先级兜底

# ---------------------------------------------------------------- 输出
OUT.mkdir(parents=True, exist_ok=True)


def write_tsv(path: Path, header: list[str], rows: list[list[str]]) -> None:
    """用 \t 分隔、字段内转义 tab/换行；UTF-8 无 BOM。"""
    with path.open("w", encoding="utf-8", newline="\n") as f:
        f.write("\t".join(header) + "\n")
        for row in rows:
            cells = [c.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n") for c in row]
            f.write("\t".join(cells) + "\n")


id_rows = [[gid, *v] for gid, v in sorted(id_names.items())]
name_rows = [[k, *v] for k, v in sorted(name_localized.items())]
write_tsv(OUT / "id-names.tsv", ["gameId", "nameZh", "nameEn", "nameJa"], id_rows)
write_tsv(OUT / "name-localized.tsv", ["nameKey", "nameZh", "nameEn", "nameJa"], name_rows)

id_zh = sum(1 for r in id_rows if r[1])
id_ja = sum(1 for r in id_rows if r[3])
manifest = f"""# 离线游戏名库（生成产物，进 git）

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
| `id-names.tsv` | {len(id_rows)} | {id_zh} | {id_ja} | ID 固定平台：`psp:` / `ps1:` / `vita:` / `3ds:` |
| `name-localized.tsv` | {len(name_rows)} | {len(name_rows)} | 0 | 文件名派生平台：`nds:` / `melonds:` / `retroarch:` 按归一化文件名查 |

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
"""
(OUT / "MANIFEST.md").write_text(manifest, encoding="utf-8", newline="\n")

print(f"id-names.tsv: {len(id_rows)} 行（中文 {id_zh}，日文 {id_ja}）")
print(f"name-localized.tsv: {len(name_rows)} 行")
print(f"MANIFEST.md 已写入 {OUT}")
for prefix in ("psp:", "ps1:", "vita:", "3ds:"):
    rows = [r for r in id_rows if r[0].startswith(prefix)]
    print(f"  {prefix} {len(rows)} 条，中文 {sum(1 for r in rows if r[1])}，日文 {sum(1 for r in rows if r[3])}")
