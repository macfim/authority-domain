"""
Generate the "Bilingual German-English" resource pack for the Authority profile.

Every string is dual-labelled `Deutsch (English)` by merging Minecraft's de_de.json
and en_us.json. Overrides BOTH lang files so it works whichever game language is set.
Purely client display -- no gameplay / rewind interaction (see MODS.md running note 10).

Usage:
    python tools/merge_lang.py [<mc-version>]     # default: 26.1.2

It resolves the asset index and the de_de hash per version automatically, so it keeps
working after a Minecraft update. Only bump PACK_FORMAT if the resource-pack format
number changes (was 84 for 26.1.x -- check any current pack's pack.mcmeta).
"""
import json, zipfile, os, sys

MC = r"C:\Users\bough\AppData\Roaming\.minecraft"
VERSION = sys.argv[1] if len(sys.argv) > 1 else "26.1.2"
PACK_NAME = "Bilingual German-English"
PACK_FORMAT = 84

jar = os.path.join(MC, "versions", VERSION, VERSION + ".jar")
ver_json = os.path.join(MC, "versions", VERSION, VERSION + ".json")

# en_us ships inside the client jar.
with zipfile.ZipFile(jar) as z:
    en = json.loads(z.read("assets/minecraft/lang/en_us.json").decode("utf-8"))

# de_de is a hashed asset -- resolve index id from the version json, then the hash.
with open(ver_json, encoding="utf-8") as f:
    index_id = json.load(f)["assetIndex"]["id"]
with open(os.path.join(MC, "assets", "indexes", index_id + ".json"), encoding="utf-8") as f:
    de_hash = json.load(f)["objects"]["minecraft/lang/de_de.json"]["hash"]
with open(os.path.join(MC, "assets", "objects", de_hash[:2], de_hash), encoding="utf-8") as f:
    de = json.load(f)

merged = {}
both = same = de_only = en_only = 0
for k in sorted(set(en) | set(de)):
    d, e = de.get(k), en.get(k)
    if d is not None and e is not None:
        if d.strip() == e.strip():
            merged[k] = d; same += 1
        else:
            merged[k] = f"{d} ({e})"; both += 1
    elif d is not None:
        merged[k] = d; de_only += 1
    else:
        merged[k] = e; en_only += 1

lang_json = json.dumps(merged, ensure_ascii=False, indent=2)
mcmeta = json.dumps({"pack": {
    "pack_format": PACK_FORMAT,
    "min_format": PACK_FORMAT,
    "max_format": 2147483647,
    "description": "§6Bilingual §fDeutsch §7(English)§r\nLernhilfe • alle Texte zweisprachig",
}}, ensure_ascii=False, indent=2)

# Emit straight to a .zip in the resourcepacks folder (pack.mcmeta at zip root).
out_zip = os.path.join(MC, "resourcepacks", PACK_NAME + ".zip")
with zipfile.ZipFile(out_zip, "w", zipfile.ZIP_DEFLATED) as z:
    z.writestr("pack.mcmeta", mcmeta)
    for name in ("de_de.json", "en_us.json"):
        z.writestr(f"assets/minecraft/lang/{name}", lang_json)

print(f"version    : {VERSION}  (index {index_id}, de hash {de_hash[:12]}...)")
print(f"keys total : {len(merged)}")
print(f"  bilingual: {both}")
print(f"  identical: {same} (proper nouns etc.)")
print(f"  de only  : {de_only}")
print(f"  en only  : {en_only}")
print("wrote      :", out_zip)
