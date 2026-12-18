#!/usr/bin/env python3
"""抽检 names/ 产物能否回溯到原始数据（不 import build_name_db.py，避免自己验自己）。

用法（仓库根）：python savesync/tools/verify_name_db.py [--n 1000]

口径：
  1. 从 id-names.tsv 按平台分层随机抽 N 条（固定 seed，可复现）；
  2. 用 archive/name-db-raw/ 的原始数据独立复现生成规则，逐条比对
     gameId / nameEn / nameZh / nameJa 四个字段；
  3. 附带全量键差集，以及 name-localized.tsv 的全量回溯。
规则必须与 savesync/tools/build_name_db.py 保持同步；改那边必须同步改这里。
"""
from __future__ import annotations

import argparse
import csv
import json
import random
import re
import unicodedata
from collections import Counter, defaultdict
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
RAW = ROOT / "archive/name-db-raw"
FILES = ROOT / "savesync/composeApp/src/commonMain/composeResources/files"
NAMES = FILES / "names"
SEED = 20261218
PLATFORMS = ("psp", "ps1", "vita", "3ds")
SOURCES = {
    "psp": "gamedb/PSP.titles.json",
    "ps1": "gamedb/PSX.titles.json",
    "vita": "nopaystation/PSV_GAMES.tsv",
    "3ds": "3dsdb/title_catalog.json",
}


def norm(s: str) -> str:
    s = unicodedata.normalize("NFKC", s).lower()
    s = re.sub(r"\([^)]*\)|\[[^\]]*\]", "", s)
    return re.sub(r"[^0-9a-z\u4e00-\u9fff]+", "", s)


def has_cjk(s: str) -> bool:
    return bool(re.search(r"[\u4e00-\u9fff\u3040-\u30ff]", s or ""))


KANA_LETTER = re.compile(r"[\u3041-\u3096\u30a1-\u30fa\u31f0-\u31ff]")
HANGUL = re.compile(r"[\uac00-\ud7af]")
HAN = re.compile(r"[\u4e00-\u9fff]")


def is_chinese_text(s: str) -> bool:
    return bool(HAN.search(s or "")) and not KANA_LETTER.search(s or "") and not HANGUL.search(s or "")


VITA_STORE_SUFFIX = re.compile(r"\s*製品版(\s*[（(][^）)]*[）)])?\s*$")


def clean_vita_zh(s: str) -> str:
    s = VITA_STORE_SUFFIX.sub("", s or "").strip()
    return s if is_chinese_text(s) else ""


FIRMWARE_TAG = re.compile(r"\s*\([0-9]+\.[0-9]+\+?[^)]*\)\s*\[[0-9]+\.[0-9]+\]\s*$")


def strip_firmware_tag(name: str) -> str:
    return FIRMWARE_TAG.sub("", name or "").strip()


def strip_serial(serial: str) -> str:
    return serial.replace("-", "").strip().upper()


def read_tsv(path: Path) -> list[dict[str, str]]:
    with path.open(encoding="utf-8", errors="replace", newline="") as f:
        return list(csv.DictReader(f, delimiter="\t"))


def read_name_csv(path: Path) -> dict[str, tuple[str, str]]:
    out: dict[str, tuple[str, str]] = {}
    with path.open(encoding="utf-8-sig", errors="replace", newline="") as f:
        for r in csv.DictReader(f):
            en, cn = (r.get("Name EN") or "").strip(), (r.get("Name CN") or "").strip()
            key = norm(en)
            if key and cn:
                out.setdefault(key, (en, cn))
    return out


def put(box: dict, gid: str, *, en: str = "", zh: str = "", ja: str = "") -> None:
    row = box.setdefault(gid, ["", "", ""])  # zh, en, ja
    if en and not row[1]:
        row[1] = en
    if zh and not row[0]:
        row[0] = zh
    if ja and not row[2]:
        row[2] = ja


# ---------------------------------------------------------------- 原始数据复现
orig: dict[str, list[str]] = {}

psp_cn = read_name_csv(RAW / "rom-name-cn/Sony - PlayStation Portable.csv")
for serial, en in json.loads((RAW / SOURCES["psp"]).read_text(encoding="utf-8")).items():
    hit = psp_cn.get(norm(en), ("", ""))
    put(orig, "psp:" + strip_serial(serial), en=en, zh=hit[1])

for r in read_tsv(RAW / "nopaystation/PSP_GAMES.tsv"):
    tid = (r.get("Title ID") or "").strip().upper()
    if not re.fullmatch(r"[A-Z0-9]{9}", tid):
        continue
    gid = "psp:" + tid
    if gid not in orig:
        continue
    name = strip_firmware_tag((r.get("Name") or "").strip())
    region = (r.get("Region") or "").strip().upper()
    if region == "JP" and has_cjk(name):
        put(orig, gid, ja=name)
    elif region == "ASIA" and is_chinese_text(name) and "體驗版" not in name and "體驗版" not in name:
        put(orig, gid, zh=name)

ps1_cn = read_name_csv(RAW / "rom-name-cn/Sony - PlayStation.csv")
for serial, en in json.loads((RAW / SOURCES["ps1"]).read_text(encoding="utf-8")).items():
    hit = ps1_cn.get(norm(en), ("", ""))
    put(orig, "ps1:" + serial.strip().upper(), en=en, zh=hit[1])

psx_ja: dict[str, set[str]] = {}
for r in read_tsv(RAW / "nopaystation/PSX_GAMES.tsv"):
    if (r.get("Region") or "").strip().upper() != "JP":
        continue
    name = strip_firmware_tag((r.get("Name") or "").strip())
    original = strip_firmware_tag((r.get("Original Name") or "").strip())
    if has_cjk(original) and name:
        psx_ja.setdefault(norm(name), set()).add(original)
for gid, row in orig.items():
    if gid.startswith("ps1:") and row[1] and not row[2]:
        cands = psx_ja.get(norm(row[1]), set())
        if len(cands) == 1:
            row[2] = next(iter(cands))

for r in read_tsv(RAW / SOURCES["vita"]):
    tid = (r.get("Title ID") or "").strip().upper()
    if not re.fullmatch(r"[A-Z0-9]{9}", tid):
        continue
    en = strip_firmware_tag((r.get("Name") or "").strip())
    original = strip_firmware_tag((r.get("Original Name") or "").strip())
    put(orig, "vita:" + tid, en=en)
    if not has_cjk(original):
        continue
    region = (r.get("Region") or "").strip().upper()
    if region == "JP":
        put(orig, "vita:" + tid, ja=original)
    else:
        zh = clean_vita_zh(original)
        if zh:
            put(orig, "vita:" + tid, zh=zh)

cn3 = read_name_csv(RAW / "rom-name-cn/Nintendo - Nintendo 3DS.csv")
for t in json.loads((RAW / SOURCES["3ds"]).read_text(encoding="utf-8")).get("titles", []):
    for rels in (t.get("releases") or {}).values():
        for rel in rels:
            base = rel.get("base") or {}
            tid = (base.get("tid") or "").lower()
            if not re.fullmatch(r"00040000[0-9a-f]{8}", tid):
                continue
            name = (base.get("name") or "").strip()
            region = (base.get("region") or "").strip().upper()
            gid = "3ds:" + tid
            if not orig.get(gid, ["", "", ""])[1]:
                hit = cn3.get(norm(name), ("", ""))
                native_zh = hit[1] if hit[1] else (name if has_cjk(name) and region != "JP" else "")
                native_ja = name if has_cjk(name) and region == "JP" else ""
                put(orig, gid, zh=native_zh, en=name, ja=native_ja)
            elif region == "JP" and has_cjk(name):
                put(orig, gid, ja=name)
            elif region in {"CN", "HK", "TW"} and has_cjk(name):
                put(orig, gid, zh=name)

# ---------------------------------------------------------------- 抽样与逐条比对
rows = read_tsv(NAMES / "id-names.tsv")
by = defaultdict(list)
for r in rows:
    by[r["gameId"].split(":", 1)[0]].append(r)

parser = argparse.ArgumentParser()
parser.add_argument("--n", type=int, default=1000)
args = parser.parse_args()
N = args.n

quota = {p: round(N * len(by[p]) / len(rows)) for p in PLATFORMS}
while sum(quota.values()) < N:
    quota[max(PLATFORMS, key=lambda p: len(by[p]) - quota[p])] += 1
while sum(quota.values()) > N:
    quota[max(PLATFORMS, key=lambda p: quota[p])] -= 1

rnd = random.Random(SEED)
sample = []
for p in PLATFORMS:
    for r in rnd.sample(by[p], quota[p]):
        gid = r["gameId"]
        expected = orig.get(gid)
        if expected is None:
            status = "键不在原始数据"
            exp = ["", "", ""]
        else:
            exp = expected
            if r["nameEn"] != exp[1]:
                status = "英文名不符"
            elif r["nameZh"] != exp[0]:
                status = "中文名不符"
            elif r["nameJa"] != exp[2]:
                status = "日文名不符"
            else:
                status = "一致"
        sample.append({
            "platform": p, "gameId": gid,
            "nameEn": r["nameEn"], "nameZh": r["nameZh"], "nameJa": r["nameJa"],
            "expectedEn": exp[1], "expectedZh": exp[0], "expectedJa": exp[2],
            "status": status, "source": SOURCES[p],
        })

counts = Counter((s["platform"], s["status"]) for s in sample)

# ---------------------------------------------------------------- 全量差集
prod_keys = {r["gameId"] for r in rows}
extra = sorted(prod_keys - orig.keys())
missing = sorted(orig.keys() - prod_keys)

generic: dict[str, list[str]] = {}
for path in sorted((RAW / "rom-name-cn").glob("*.csv")):
    for k, (en, cn) in read_name_csv(path).items():
        generic.setdefault(k, [cn, en])


def add_ja_join(mp: dict[str, set[str]], en: str, ja: str) -> None:
    key = norm(en)
    if key and has_cjk(ja):
        mp.setdefault(key, set()).add(ja)


name_ja_join: dict[str, set[str]] = {}
for r in read_tsv(RAW / "nopaystation/PSP_GAMES.tsv"):
    if (r.get("Region") or "").strip().upper() == "JP":
        nm = strip_firmware_tag((r.get("Name") or "").strip())
        add_ja_join(name_ja_join, nm, nm)
for r in read_tsv(RAW / "nopaystation/PSX_GAMES.tsv"):
    if (r.get("Region") or "").strip().upper() == "JP":
        add_ja_join(name_ja_join, strip_firmware_tag((r.get("Name") or "").strip()),
                    strip_firmware_tag((r.get("Original Name") or "").strip()))
for r in read_tsv(RAW / "nopaystation/PSV_GAMES.tsv"):
    if (r.get("Region") or "").strip().upper() == "JP":
        add_ja_join(name_ja_join, strip_firmware_tag((r.get("Name") or "").strip()),
                    strip_firmware_tag((r.get("Original Name") or "").strip()))
for t in json.loads((RAW / SOURCES["3ds"]).read_text(encoding="utf-8")).get("titles", []):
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
            add_ja_join(name_ja_join, en_name, ja_name)

name_rows = read_tsv(NAMES / "name-localized.tsv")


def loc_ja(key: str) -> str:
    cands = name_ja_join.get(key, set())
    return next(iter(cands)) if len(cands) == 1 else ""


nc_bad = [
    r for r in name_rows
    if generic.get(r["nameKey"], ["", ""])[0] != r["nameZh"]
    or generic.get(r["nameKey"], ["", ""])[1] != r["nameEn"]
    or loc_ja(r["nameKey"]) != r["nameJa"]
]

# ---------------------------------------------------------------- 输出
sample_path = ROOT / f"savesync/tools/name-db-sample{N}.json"
sample_path.write_text(json.dumps(sample, ensure_ascii=False, indent=1), encoding="utf-8", newline="\n")

statuses = ("一致", "英文名不符", "中文名不符", "日文名不符", "键不在原始数据")
lines = [
    "# 游戏名产物库 ↔ 原始数据校验",
    "",
    f"> 从 `id-names.tsv`（{len(rows)} 行）按平台分层随机抽 **{N}** 条，seed `{SEED}`；",
    "> 用原始数据独立复现生成规则，逐条比对 `gameId` / `nameEn` / `nameZh` / `nameJa`。",
    "> 校验脚本 `savesync/tools/verify_name_db.py`，样本 `savesync/tools/name-db-sample%d.json`。" % N,
    "",
    "## 结果",
    "",
    "| 平台 | 抽样 | 一致 | 英文名不符 | 中文名不符 | 日文名不符 | 键不在原始数据 |",
    "|---|---:|---:|---:|---:|---:|---:|",
]
for p in PLATFORMS:
    lines.append(
        f"| {p} | {quota[p]} | {counts[(p,'一致')]} | {counts[(p,'英文名不符')]} | "
        f"{counts[(p,'中文名不符')]} | {counts[(p,'日文名不符')]} | {counts[(p,'键不在原始数据')]} |"
    )
tot = Counter(s["status"] for s in sample)
lines.append(
    f"| **合计** | **{len(sample)}** | **{tot['一致']}** | **{tot['英文名不符']}** | "
    f"**{tot['中文名不符']}** | **{tot['日文名不符']}** | **{tot['键不在原始数据']}** |"
)
lines += [
    "",
    "## 全量差集（附加）",
    "",
    f"- 原始可复现键 {len(orig)}，产物键 {len(prod_keys)}：产物多 {len(extra)} 条，原始有而产物缺 {len(missing)} 条。",
    f"- `name-localized.tsv` {len(name_rows)} 行，与 43 个原始 CSV 的中英列 + NPS/3dsdb 日文归并规则不一致 {len(nc_bad)} 行。",
]
if extra:
    lines.append(f"- 产物多出的键（前 10）：{', '.join(extra[:10])}")
if missing:
    lines.append(f"- 产物缺失的键（前 10）：{', '.join(missing[:10])}")
lines += ["", "## 不一致明细", ""]
bad = [s for s in sample if s["status"] != "一致"]
if bad:
    lines.append("| 平台 | gameId | 产物 En/Zh/Ja | 原始 En/Zh/Ja | 判定 |")
    lines.append("|---|---|---|---|---|")
    for s in bad[:40]:
        got = f"{s['nameEn']} / {s['nameZh']} / {s['nameJa']}"
        exp = f"{s['expectedEn']} / {s['expectedZh']} / {s['expectedJa']}"
        lines.append(f"| {s['platform']} | `{s['gameId']}` | {got} | {exp} | {s['status']} |")
    if len(bad) > 40:
        lines.append(f"| … | （其余 {len(bad) - 40} 条见样本 JSON） | | | |")
else:
    lines.append(f"抽样的 {N} 条全部能在原始数据里逐字段复现，无不一致。")

lines += [
    "",
    "## 校验边界",
    "",
    "- 本次比对的是**产物 ↔ 原始数据**：检查生成链路有没有走样（手改产物、原始数据更新后未重生成、join 规则漂移）。",
    "- **不代表原始数据本身正确**。GameDB 混入 PS2 serial、3DS 注入 TID 这类源头噪声，另见",
    "  `docs/抽检-游戏名映射库-100.md` 的互联网交叉核对；那 100 条里确认的 1 条错配",
    "  （`psp:SLPM62365`）仍保留在产物中——PSP 的键是 `SAVEDATA/<目录名>`，按形状过滤会误删自制游戏。",
    "- 日文列只来自原始数据里明确带 `Region=JP` 的名字（PS1 与 `name-localized` 走归一化英文名精确 join，",
    "  多个不同日文名并存时跳过），没有来源时留空，**不是机器翻译**；跨平台按英文名 join 的条目",
    "  仍可能受同名游戏影响，属于已知口径限制。",
    "- 判定规则与 `build_name_db.py` 同源，改生成规则时必须同步改本脚本，否则这里会退化成自证。",
]

report = ROOT / f"docs/校验-游戏名映射库-{N}.md"
report.write_text("\n".join(lines) + "\n", encoding="utf-8", newline="\n")

print(f"sample: {N} 条 -> {sample_path}")
print(f"report: {report}")
print("status:", dict(tot))
print(f"extra keys: {len(extra)}, missing keys: {len(missing)}, name-localized mismatches: {len(nc_bad)}")
