#!/usr/bin/env python3
"""抽检 names/ 产物能否回溯到原始数据（不 import build_name_db.py，避免自己验自己）。

用法（仓库根）：python savesync/tools/verify_name_db.py [--n 1000]

口径：
  1. 从 id-names.tsv 按平台分层随机抽 N 条（固定 seed，可复现）；
  2. 用原始数据独立复现生成规则，逐条比对 gameId / nameEn / nameCn 三个字段；
  3. 附带全量键差集，以及 name-cn.tsv 的全量回溯。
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
    return bool(re.search(r"[\u4e00-\u9fff]", s or ""))


FIRMWARE_TAG = re.compile(r"\s*\([0-9]+\.[0-9]+\+?[^)]*\)\s*\[[0-9]+\.[0-9]+\]\s*$")


def strip_firmware_tag(name: str) -> str:
    return FIRMWARE_TAG.sub("", name or "").strip()


def strip_serial(serial: str) -> str:
    return serial.replace("-", "").strip().upper()


def read_tsv(path: Path) -> list[dict[str, str]]:
    with path.open(encoding="utf-8", errors="replace", newline="") as f:
        return list(csv.DictReader(f, delimiter="\t"))


def read_name_csv(path: Path, *, setdefault: bool = False) -> dict[str, str]:
    out: dict[str, str] = {}
    with path.open(encoding="utf-8-sig", errors="replace", newline="") as f:
        for r in csv.DictReader(f):
            en, cn = (r.get("Name EN") or "").strip(), (r.get("Name CN") or "").strip()
            key = norm(en)
            if key and cn:
                if setdefault:
                    out.setdefault(key, cn)
                else:
                    out[key] = cn
    return out


# ---------------------------------------------------------------- 原始数据复现
orig: dict[str, tuple[str, str]] = {}  # gameId -> (nameEn, nameCn)

psp_cn = read_name_csv(FILES / "rom-name-cn/Sony - PlayStation Portable.csv")
for serial, en in json.loads((FILES / SOURCES["psp"]).read_text(encoding="utf-8")).items():
    orig.setdefault("psp:" + strip_serial(serial), (en, psp_cn.get(norm(en), "")))

ps1_cn = read_name_csv(FILES / "rom-name-cn/Sony - PlayStation.csv")
for serial, en in json.loads((FILES / SOURCES["ps1"]).read_text(encoding="utf-8")).items():
    orig.setdefault("ps1:" + serial.strip().upper(), (en, ps1_cn.get(norm(en), "")))

for r in read_tsv(FILES / SOURCES["vita"]):
    tid = (r.get("Title ID") or "").strip().upper()
    if not re.fullmatch(r"[A-Z0-9]{9}", tid):
        continue
    en = strip_firmware_tag((r.get("Name") or "").strip())
    original = strip_firmware_tag((r.get("Original Name") or "").strip())
    native = original if has_cjk(original) else ""
    orig.setdefault("vita:" + tid, (en, native))

cn3 = read_name_csv(FILES / "rom-name-cn/Nintendo - Nintendo 3DS.csv")
for t in json.loads((FILES / SOURCES["3ds"]).read_text(encoding="utf-8")).get("titles", []):
    for rels in (t.get("releases") or {}).values():
        for rel in rels:
            base = rel.get("base") or {}
            tid = (base.get("tid") or "").lower()
            if not re.fullmatch(r"00040000[0-9a-f]{8}", tid):
                continue
            name = (base.get("name") or "").strip()
            native = cn3.get(norm(name), "") or (name if has_cjk(name) else "")
            orig.setdefault("3ds:" + tid, (name, native))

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
            exp_en = exp_cn = ""
        else:
            exp_en, exp_cn = expected
            if r["nameEn"] != exp_en:
                status = "英文名不符"
            elif r["nameCn"] != exp_cn:
                status = "中文名不符"
            else:
                status = "一致"
        sample.append({
            "platform": p, "gameId": gid,
            "nameEn": r["nameEn"], "nameCn": r["nameCn"],
            "expectedEn": exp_en, "expectedCn": exp_cn,
            "status": status, "source": SOURCES[p],
        })

counts = Counter((s["platform"], s["status"]) for s in sample)

# ---------------------------------------------------------------- 全量差集
prod_keys = {r["gameId"] for r in rows}
extra = sorted(prod_keys - orig.keys())
missing = sorted(orig.keys() - prod_keys)

generic_cn: dict[str, str] = {}
for path in sorted((FILES / "rom-name-cn").glob("*.csv")):
    for k, v in read_name_csv(path, setdefault=True).items():
        generic_cn.setdefault(k, v)
name_cn_rows = read_tsv(NAMES / "name-cn.tsv")
nc_bad = [r for r in name_cn_rows if generic_cn.get(r["nameKey"], "") != r["nameCn"]]

# ---------------------------------------------------------------- 输出
sample_path = ROOT / f"savesync/tools/name-db-sample{N}.json"
sample_path.write_text(json.dumps(sample, ensure_ascii=False, indent=1), encoding="utf-8", newline="\n")

statuses = ("一致", "英文名不符", "中文名不符", "键不在原始数据")
lines = [
    "# 游戏名产物库 ↔ 原始数据校验",
    "",
    f"> 从 `id-names.tsv`（{len(rows)} 行）按平台分层随机抽 **{N}** 条，seed `{SEED}`；",
    "> 用原始数据独立复现生成规则，逐条比对 `gameId` / `nameEn` / `nameCn`。",
    "> 校验脚本 `savesync/tools/verify_name_db.py`，样本 `savesync/tools/name-db-sample%d.json`。" % N,
    "",
    "## 结果",
    "",
    "| 平台 | 抽样 | 一致 | 英文名不符 | 中文名不符 | 键不在原始数据 |",
    "|---|---:|---:|---:|---:|---:|",
]
for p in PLATFORMS:
    lines.append(
        f"| {p} | {quota[p]} | {counts[(p,'一致')]} | {counts[(p,'英文名不符')]} | "
        f"{counts[(p,'中文名不符')]} | {counts[(p,'键不在原始数据')]} |"
    )
tot = Counter(s["status"] for s in sample)
lines.append(
    f"| **合计** | **{len(sample)}** | **{tot['一致']}** | **{tot['英文名不符']}** | "
    f"**{tot['中文名不符']}** | **{tot['键不在原始数据']}** |"
)
lines += [
    "",
    "## 全量差集（附加）",
    "",
    f"- 原始可复现键 {len(orig)}，产物键 {len(prod_keys)}：产物多 {len(extra)} 条，原始有而产物缺 {len(missing)} 条。",
    f"- `name-cn.tsv` {len(name_cn_rows)} 行，与 43 个原始 CSV 归一化映射不一致 {len(nc_bad)} 行。",
]
if extra:
    lines.append(f"- 产物多出的键（前 10）：{', '.join(extra[:10])}")
if missing:
    lines.append(f"- 产物缺失的键（前 10）：{', '.join(missing[:10])}")
lines += ["", "## 不一致明细", ""]
bad = [s for s in sample if s["status"] != "一致"]
if bad:
    lines.append("| 平台 | gameId | 产物 nameEn | 原始 nameEn | 产物 nameCn | 原始 nameCn | 判定 |")
    lines.append("|---|---|---|---|---|---|---|")
    for s in bad[:40]:
        lines.append(
            f"| {s['platform']} | `{s['gameId']}` | {s['nameEn']} | {s['expectedEn']} | "
            f"{s['nameCn']} | {s['expectedCn']} | {s['status']} |"
        )
    if len(bad) > 40:
        lines.append(f"| … | （其余 {len(bad) - 40} 条见样本 JSON） | | | | | |")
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
    "- 判定规则与 `build_name_db.py` 同源，改生成规则时必须同步改本脚本，否则这里会退化成自证。",
]

report = ROOT / f"docs/校验-游戏名映射库-{N}.md"
report.write_text("\n".join(lines) + "\n", encoding="utf-8", newline="\n")

print(f"sample: {N} 条 -> {sample_path}")
print(f"report: {report}")
print("status:", dict(tot))
print(f"extra keys: {len(extra)}, missing keys: {len(missing)}, name-cn mismatches: {len(nc_bad)}")
