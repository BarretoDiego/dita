#!/usr/bin/env python3
"""Gera android/app/src/main/assets/emoji_sources.tsv a partir de emoji.tsv.

Cada linha: emoji \t nome em inglês (CLDR) \t código OpenMoji \t código Noto animado \t caminho do Fluent Emoji 3D.
Campos vazios: a fonte não tem aquele emoji.

Uso: gen_emoji_sources.py <openmoji.json> <noto api.json> <fluent tree.json>
  openmoji.json: https://cdn.jsdelivr.net/npm/openmoji@15.1.0/data/openmoji.json
  noto api.json: https://googlefonts.github.io/noto-emoji-animation/data/api.json
  fluent tree.json: https://api.github.com/repos/microsoft/fluentui-emoji/git/trees/<FLUENT_SHA>?recursive=1
    (o mesmo commit fixado em StickerSources.FLUENT_SHA)
"""
import json, re, sys, pathlib

ROOT = pathlib.Path(__file__).resolve().parent.parent
ASSETS = ROOT / "android/app/src/main/assets"

om = json.load(open(sys.argv[1], encoding="utf-8"))
noto = {i["codepoint"] for i in json.load(open(sys.argv[2], encoding="utf-8"))["icons"]}

tree = json.load(open(sys.argv[3], encoding="utf-8"))["tree"]
def norm(s): return re.sub(r"[^a-z0-9]", "", s.lower())
fluent = {}
for t in tree:
    path = t["path"]
    if re.search(r"/3D/[^/]+_3d\.png$|/Default/3D/[^/]+_3d_default\.png$", path):
        fluent.setdefault(norm(path.split("/")[1]), path.removeprefix("assets/"))

def strip(s): return s.replace("️", "")
by_char = {}
for e in om:
    if e["group"] in ("extras-openmoji", "extras-unicode") or e["skintone"]:
        continue
    by_char.setdefault(strip(e["emoji"]), e)

def noto_cp(ch):
    for c in (ch, strip(ch)):
        cp = "_".join(f"{ord(x):x}" for x in c)
        if cp in noto: return cp
    return ""

rows = []
for line in (ASSETS / "emoji.tsv").read_text(encoding="utf-8").splitlines():
    ch = line.split("\t")[1]
    e = by_char.get(strip(ch))
    rows.append("\t".join([ch, e["annotation"] if e else "", e["hexcode"] if e else "", noto_cp(ch),
                            fluent.get(norm(e["annotation"]), "") if e else ""]))
(ASSETS / "emoji_sources.tsv").write_text("\n".join(rows) + "\n", encoding="utf-8")
print(len(rows), "linhas;", sum(1 for r in rows if r.split("\t")[1]), "com nome;", sum(1 for r in rows if r.split("\t")[3]), "no Noto;", sum(1 for r in rows if r.split("\t")[4]), "no Fluent")
