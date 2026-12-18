#!/usr/bin/env python3
"""生成离线游戏名查找库（App 启动时读进 Map，查不到兜底原 ID / 文件名）。

输入：archive/name-db-raw/ 下四类第三方原始数据（不进 git，见根 .gitignore）。
输出（进 git）：
  - savesync/composeApp/src/androidMain/assets/game-names.tsv
      平台 / ID / 归一化文件名 -> 中文名 / 英文名 / 日文名（单文件，直接作为 Android asset 进 APK）
  - savesync/tools/name-db-MANIFEST.md
      来源、许可证、生成命令、条目数

列定义（0.3.36 起合并 id-names.tsv + name-localized.tsv）：
  platform  id  nameKey  nameZh  nameEn  nameJa
  - ID 行：platform = psp/ps1/vita/3ds，id = 平台内 ID（运行时拼 `platform:id`），nameKey 空
  - 文件名行：platform = 源 CSV 所属平台 ID，id 空（源无标题 ID，不编造），
    nameKey = 归一化英文名
  同一英文名在不同平台各占一行，互不覆盖。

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
# 产物直接放进标准 Android assets 目录（0.3.38 起）：
# 不再经 composeResources，避免 Compose 的 copyComposeResourcesToAndroidAssets
# 把同一份 TSV 再复制一遍进 APK（assets 根 + composeResources/... 双份）。
OUT = ROOT / "savesync/composeApp/src/androidMain/assets"
OUT_FILE = OUT / "game-names.tsv"
MANIFEST_FILE = ROOT / "savesync/tools/name-db-MANIFEST.md"

# rom-name-cn 的 43 个 CSV -> 产物 platform 列。
CSV_PLATFORMS: dict[str, str] = {
    "Arcade - CPS1": "cps1",
    "Arcade - CPS2": "cps2",
    "Arcade - CPS3": "cps3",
    "Arcade - NEOGEO": "neogeo",
    "Atari - Atari 2600": "atari2600",
    "Atari - Atari 5200": "atari5200",
    "Atari - Atari 7800": "atari7800",
    "Bandai - WonderSwan Color": "wonderswancolor",
    "Bandai - WonderSwan": "wonderswan",
    "Microsoft - MSX": "msx",
    "Microsoft - MSX2": "msx2",
    "NEC - PC Engine - TurboGrafx-16": "pcengine",
    "NEC - PC Engine CD & TurboGrafx CD": "pcenginecd",
    "NEC - PC Engine SuperGrafx": "supergrafx",
    "Nintendo - Family Computer Disk System": "fds",
    "Nintendo - Game & Watch": "gameandwatch",
    "Nintendo - Game Boy Advance": "gba",
    "Nintendo - Game Boy Color": "gbc",
    "Nintendo - Game Boy": "gb",
    "Nintendo - GameCube": "gc",
    "Nintendo - New Nintendo 3DS": "n3ds",
    "Nintendo - Nintendo 3DS": "3ds",
    "Nintendo - Nintendo 64": "n64",
    "Nintendo - Nintendo DS": "nds",
    "Nintendo - Nintendo Entertainment System": "nes",
    "Nintendo - Pokemon Mini": "pokemini",
    "Nintendo - Sufami Turbo": "sufamiturbo",
    "Nintendo - Super Nintendo Entertainment System": "snes",
    "Nintendo - Virtual Boy": "virtualboy",
    "Nintendo - Wii U": "wiiu",
    "Nintendo - Wii": "wii",
    "Panasonic - 3DO Interactive Multiplayer": "3do",
    "SNK - NeoGeo Pocket Color": "ngpc",
    "SNK - NeoGeo Pocket": "ngp",
    "Sega - 32X": "sega32x",
    "Sega - Dreamcast": "dreamcast",
    "Sega - Game Gear": "gamegear",
    "Sega - Master System - Mark III": "mastersystem",
    "Sega - Mega CD & Sega CD": "segacd",
    "Sega - Mega Drive - Genesis": "megadrive",
    "Sega - Saturn": "saturn",
    "Sony - PlayStation Portable": "psp",
    "Sony - PlayStation": "ps1",
}


def norm(s: str) -> str:
    """与 Kotlin GameNames.normalize 同源：NFKC + 小写 + 去括号 + 只留字母数字中文。"""
    s = unicodedata.normalize("NFKC", s).lower()
    s = re.sub(r"\([^)]*\)|\[[^\]]*\]", "", s)
    return re.sub(r"[^0-9a-z\u4e00-\u9fff]+", "", s)


def has_cjk(s: str) -> bool:
    return bool(re.search(r"[\u4e00-\u9fff\u3040-\u30ff]", s or ""))


# 假名/韩文按「字母」判，不把日文中点 `・`（U+30FB）误算成假名，
# 否则「真・三國無雙」这类中文名会被误判成日文。
KANA_LETTER = re.compile(r"[\u3041-\u3096\u30a1-\u30fa\u31f0-\u31ff]")
HANGUL = re.compile(r"[\uac00-\ud7af]")
HAN = re.compile(r"[\u4e00-\u9fff]")


def is_chinese_text(s: str) -> bool:
    """含汉字，且不含假名/韩文（纯中文/繁体商品名）。"""
    return bool(HAN.search(s or "")) and not KANA_LETTER.search(s or "") and not HANGUL.search(s or "")


VITA_STORE_SUFFIX = re.compile(r"\s*製品版(\s*[（(][^）)]*[）)])?\s*$")


def clean_vita_zh(s: str) -> str:
    """NPS 亚洲区 Original Name 常带「製品版」(中英韓文版) 商店后缀。

    去掉后缀后仍须是含汉字且无假名/韩文的名字；纯英文/纯「製品版」一律留空，
    避免把商店商品名或日文原名误填进中文列。
    """
    s = VITA_STORE_SUFFIX.sub("", s or "").strip()
    return s if is_chinese_text(s) else ""


# NPS 的 Name 会把模拟器固件要求贴在标题尾部，如
# `VALKYRIA ANATOMIA REVOLUTION (3.61+!) [3.63]`。只剥这一段成对的尾部标注，
# 不动标题里真正的版本号（如 `Disney Infinity 2.0`），也不动其他括号内容。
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
    """归一化英文名 → (原名, 中文名)。原名用于 nameEn。"""
    out: dict[str, tuple[str, str]] = {}
    with path.open(encoding="utf-8-sig", errors="replace", newline="") as f:
        for r in csv.DictReader(f):
            en, cn = (r.get("Name EN") or "").strip(), (r.get("Name CN") or "").strip()
            key = norm(en)
            if key and cn:
                out.setdefault(key, (en, cn))
    return out


# ---------------------------------------------------------------- ID 行
# 完整 gameId -> [中文名, 英文名, 日文名]；先写英文，再用中文/日文填，保证各列都有
id_names: dict[str, list[str]] = {}


def put_id(game_id: str, *, zh: str = "", en: str = "", ja: str = "") -> None:
    row = id_names.setdefault(game_id, ["", "", ""])
    if en and not row[1]:
        row[1] = en
    if zh and not row[0]:
        row[0] = zh
    if ja and not row[2]:
        row[2] = ja


# 1) PSP：GameDB serial -> 英文名；rom-name-cn 英文名 -> 中文名。
# 日文/中文补充：NPS PSP_GAMES 的 Region=JP 的 CJK Name 进日文列，
# Region=ASIA 的纯中文商品名（去体验版后缀）补中文列；只补已有键，不新增。
psp_cn = read_name_csv(RAW / "rom-name-cn/Sony - PlayStation Portable.csv")
for serial, en in json.loads((RAW / "gamedb/PSP.titles.json").read_text(encoding="utf-8")).items():
    gid = "psp:" + strip_serial(serial)
    hit = psp_cn.get(norm(en), ("", ""))
    put_id(gid, zh=hit[1], en=en)

for r in read_tsv(RAW / "nopaystation/PSP_GAMES.tsv"):
    tid = (r.get("Title ID") or "").strip().upper()
    if not re.fullmatch(r"[A-Z0-9]{9}", tid):
        continue
    gid = "psp:" + tid
    if gid not in id_names:
        continue
    name = strip_firmware_tag((r.get("Name") or "").strip())
    region = (r.get("Region") or "").strip().upper()
    if region == "JP" and has_cjk(name):
        put_id(gid, ja=name)
    elif region == "ASIA" and is_chinese_text(name) and "體驗版" not in name and "体验版" not in name:
        put_id(gid, zh=name)

# 2) PS1：GameDB 的 serial 直接对上 DuckStation 快照键（记忆卡键是标题，走 platform+nameKey）。
ps1_cn = read_name_csv(RAW / "rom-name-cn/Sony - PlayStation.csv")
for serial, en in json.loads((RAW / "gamedb/PSX.titles.json").read_text(encoding="utf-8")).items():
    hit = ps1_cn.get(norm(en), ("", ""))
    put_id("ps1:" + serial.strip().upper(), zh=hit[1], en=en)

# PS1 日文补充：NPS 的 PSX 商品编号（NP*）不在 GameDB 键里，无法按 ID 直连；
# 改用「归一化英文名完全相等」join，且同一英文名只对应唯一日文原名时才填。
psx_ja: dict[str, set[str]] = {}
for r in read_tsv(RAW / "nopaystation/PSX_GAMES.tsv"):
    if (r.get("Region") or "").strip().upper() != "JP":
        continue
    name = strip_firmware_tag((r.get("Name") or "").strip())
    original = strip_firmware_tag((r.get("Original Name") or "").strip())
    if has_cjk(original) and name:
        psx_ja.setdefault(norm(name), set()).add(original)
for gid, row in id_names.items():
    if gid.startswith("ps1:") and row[1] and not row[2]:
        cands = psx_ja.get(norm(row[1]), set())
        if len(cands) == 1:
            row[2] = next(iter(cands))

# 3) Vita：NPS 的 Original Name 带地区标记，Name 是英文名。
# Region=JP 的原名归日文列，其他地区（多为 ASIA 繁中）去商店后缀后为纯中文才归中文列。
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
    if region == "JP":
        put_id("vita:" + tid, ja=original)
    else:
        zh = clean_vita_zh(original)
        if zh:
            put_id("vita:" + tid, zh=zh)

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

# ---------------------------------------------------------------- 文件名派生行
# (platform, nameKey) -> [中文名, 英文名, 日文名]。平台来自 CSV 所属主机，
# 同名游戏在不同平台各占一行，不再被首见覆盖。
name_localized: dict[tuple[str, str], list[str]] = {}
for csv_path in sorted((RAW / "rom-name-cn").glob("*.csv")):
    platform = CSV_PLATFORMS.get(csv_path.stem)
    if platform is None:
        raise SystemExit(f"未映射的 rom-name-cn 文件: {csv_path.name}")
    for key, (en, cn) in read_name_csv(csv_path).items():
        row = name_localized.setdefault((platform, key), ["", "", ""])
        if not row[0]:
            row[0] = cn
        if not row[1]:
            row[1] = en

# 日文补充：rom-name-cn 只有中英两列，日文列从 NPS 与 3dsdb 的
# 「英文名 → 日文原名」按归一化英文名精确 join；同一平台同一键出现多个
# 不同日文名（地区版/重制版撞名）时跳过该键，宁缺勿错。
name_ja_join: dict[tuple[str, str], set[str]] = {}


def add_ja_join(platform: str, en: str, ja: str) -> None:
    key = norm(en)
    if key and has_cjk(ja):
        name_ja_join.setdefault((platform, key), set()).add(ja)


for r in read_tsv(RAW / "nopaystation/PSP_GAMES.tsv"):
    if (r.get("Region") or "").strip().upper() == "JP":
        nm = strip_firmware_tag((r.get("Name") or "").strip())
        add_ja_join("psp", nm, nm)

for r in read_tsv(RAW / "nopaystation/PSX_GAMES.tsv"):
    if (r.get("Region") or "").strip().upper() == "JP":
        add_ja_join("ps1", strip_firmware_tag((r.get("Name") or "").strip()),
                    strip_firmware_tag((r.get("Original Name") or "").strip()))

for r in read_tsv(RAW / "nopaystation/PSV_GAMES.tsv"):
    if (r.get("Region") or "").strip().upper() == "JP":
        add_ja_join("vita", strip_firmware_tag((r.get("Name") or "").strip()),
                    strip_firmware_tag((r.get("Original Name") or "").strip()))

for t in catalog.get("titles", []):
    jp_names, en_names = set(), set()
    for reg, rels in (t.get("releases") or {}).items():
        for rel in rels:
            base = rel.get("base") or {}
            tid = (base.get("tid") or "").lower()
            if not re.fullmatch(r"00040000[0-9a-f]{8}", tid):
                continue
            nm = (base.get("name") or "").strip()
            if reg == "JP" and has_cjk(nm):
                jp_names.add(nm)
            elif reg in {"US", "EU"} and nm:
                en_names.add(nm)
    for en_name in en_names:
        for ja_name in jp_names:
            add_ja_join("3ds", en_name, ja_name)
            add_ja_join("n3ds", en_name, ja_name)

for (platform, key), row in name_localized.items():
    if row[2]:
        continue
    cands = name_ja_join.get((platform, key), set())
    if len(cands) == 1:
        row[2] = next(iter(cands))

# ---------------------------------------------------------------- 输出
OUT.mkdir(parents=True, exist_ok=True)
MANIFEST_FILE.parent.mkdir(parents=True, exist_ok=True)
for stale in (OUT / "id-names.tsv", OUT / "name-localized.tsv", OUT / "MANIFEST.md",
              OUT.parent.parent / "commonMain/composeResources/files/names/id-names.tsv",
              OUT.parent.parent / "commonMain/composeResources/files/names/name-localized.tsv"):
    stale.unlink(missing_ok=True)


def write_tsv(path: Path, header: list[str], rows: list[list[str]]) -> None:
    """用 \t 分隔、字段内转义 tab/换行；UTF-8 无 BOM。"""
    with path.open("w", encoding="utf-8", newline="\n") as f:
        f.write("\t".join(header) + "\n")
        for row in rows:
            cells = [c.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n") for c in row]
            f.write("\t".join(cells) + "\n")


id_rows: list[list[str]] = []
for gid, names in id_names.items():
    platform, gid_part = gid.split(":", 1)
    id_rows.append([platform, gid_part, "", *names])

name_rows: list[list[str]] = [
    [platform, "", key, *names] for (platform, key), names in name_localized.items()
]

all_rows = id_rows + name_rows
all_rows.sort(key=lambda r: (r[0], 0 if r[1] else 1, r[1] or r[2]))

write_tsv(
    OUT_FILE,
    ["platform", "id", "nameKey", "nameZh", "nameEn", "nameJa"],
    all_rows,
)

id_zh = sum(1 for r in id_rows if r[3])
id_ja = sum(1 for r in id_rows if r[5])
loc_zh = sum(1 for r in name_rows if r[3])
loc_ja = sum(1 for r in name_rows if r[5])
all_zh = id_zh + loc_zh
all_ja = id_ja + loc_ja
id_en = sum(1 for r in id_rows if r[4])
loc_en = sum(1 for r in name_rows if r[4])
all_en = id_en + loc_en
# 英文列里完全不含拉丁字母的是 CJK 原名兜底（源数据该 ID 只有日/中文名），不是伪造英文名
id_en_cjk = sum(1 for r in id_rows if r[4] and not re.search(r"[A-Za-z]", r[4]))
loc_platforms = sorted({r[0] for r in name_rows})

manifest = f"""# 离线游戏名库（生成产物，进 git）

由 `savesync/tools/build_name_db.py` 从第三方原始数据生成。原始数据归档在 `archive/name-db-raw/`，
不进 git（见根 `.gitignore`）。本文件与 `savesync/composeApp/src/androidMain/assets/game-names.tsv`
都是**生成产物**，随源码分发（TSV 直接打进 APK assets，不进 composeResources），因此保留下列来源署名。

## 生成命令

```bash
python savesync/tools/build_name_db.py
```

前提：先按 `docs/游戏名映射库.md` 下载原始数据到 `archive/name-db-raw/` 下四个子目录。

## 产物

单文件 `game-names.tsv`：`platform ⇥ id ⇥ nameKey ⇥ nameZh ⇥ nameEn ⇥ nameJa`，共 {len(all_rows)} 行
（中文 {all_zh}、英文 {all_en}、日文 {all_ja}；英文非空的 {all_en} 行里 {all_en - id_en_cjk} 行含拉丁字母、
{id_en_cjk} 行 ID 行是 CJK 原名兜底）。

| 行类型 | 行数 | 有中文名 | 有英文名 | 有日文名 | 键 |
|---|---:|---:|---:|---:|---|
| ID 固定（`psp`/`ps1`/`vita`/`3ds`） | {len(id_rows)} | {id_zh} | {id_en}（含 {id_en_cjk} 行 CJK 原名） | {id_ja} | `platform` + `id`，`nameKey` 留空 |
| 文件名派生（{", ".join(f"`{p}`" for p in loc_platforms)}） | {len(name_rows)} | {loc_zh} | {loc_en} | {loc_ja} | `platform` + `nameKey`，`id` 留空（源无标题 ID，不编造） |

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
| 3DS title ID→原生名 | [ghost-land/3dsdb](https://github.com/ghost-land/3dsdb) | 见仓库 LICENSE |
| Vita Title ID→原名/英文名 | [NoPayStation](https://nopaystation.org/) | 见站点说明 |
| 英文名→中文名 | [yingw/rom-name-cn](https://github.com/yingw/rom-name-cn)（原始库；TonnyD0 的 fork 内容与其完全一致） | 仓库未附 LICENSE 文件，仅署名来源 |

查不到一律兜底显示原 gameId / 文件名，不编造名字。
"""
MANIFEST_FILE.write_text(manifest, encoding="utf-8", newline="\n")

print(f"game-names.tsv: {len(all_rows)} 行（ID {len(id_rows)} / 文件名 {len(name_rows)}；"
      f"中文 {all_zh}，日文 {all_ja}）")
print(f"MANIFEST 已写入 {MANIFEST_FILE}")
for prefix in ("psp:", "ps1:", "vita:", "3ds:"):
    rows = [r for r in all_rows if r[0] == prefix[:-1] and r[1]]
    print(f"  {prefix} {len(rows)} 条，中文 {sum(1 for r in rows if r[3])}，日文 {sum(1 for r in rows if r[5])}")
for p in loc_platforms:
    rows = [r for r in name_rows if r[0] == p]
    if p in ("nds", "ps1", "psp", "3ds", "n3ds", "snes"):
        print(f"  {p} 文件名 {len(rows)} 条，中文 {sum(1 for r in rows if r[3])}，日文 {sum(1 for r in rows if r[5])}")
