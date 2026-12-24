"""playitd に静的に組み込まれる crate のライセンス全文をまとめる。使い方: licenses.py metadata.json playitのLICENSE"""
import collections, json, pathlib, sys

meta = json.load(open(sys.argv[1]))
packages = {p["id"]: p for p in meta["packages"]}
nodes = {n["id"]: n for n in meta["resolve"]["nodes"]}

seen, todo = set(), [i for i, p in packages.items() if p["name"] == "playitd"]
while todo:
    i = todo.pop()
    if i in seen:
        continue
    seen.add(i)
    for d in nodes[i]["deps"]:
        # ビルドやテストだけに使うものは配布物に入らない
        if any(k["kind"] is None for k in d["dep_kinds"]):
            todo.append(d["pkg"])

print("playit-agent (https://github.com/playit-cloud/playit-agent)\n")
print(open(sys.argv[2]).read().strip())
texts = collections.defaultdict(list)
missing = []
for i in seen:
    p = packages[i]
    if p["source"] is None:
        continue
    name = f"{p['name']} {p['version']} ({p['license']})"
    root = pathlib.Path(p["manifest_path"]).parent
    files = sorted(f for f in root.iterdir() if f.is_file() and f.name.upper().startswith(("LICENSE", "LICENCE", "COPYING", "NOTICE", "COPYRIGHT")))
    if not files:
        missing.append(name)
    for f in files:
        texts[f.read_text(errors="replace").strip()].append(name)
for text, names in sorted(texts.items(), key=lambda t: sorted(t[1])):
    print("\n\n" + "=" * 60 + "\n" + "\n".join(sorted(names)) + "\n\n" + text)
if missing:
    print("\n\n" + "=" * 60 + "\nNo license file in the package; see its page on crates.io:\n" + "\n".join(sorted(missing)))
