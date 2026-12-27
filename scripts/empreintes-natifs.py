#!/usr/bin/env python3
"""Recalcule les empreintes des packs de natifs inscrites dans le mod.

Usage : python -I scripts/empreintes-natifs.py <pack.zip> [<pack.zip> ...]

Les zips sont seulement lus : rien n'est extrait ni exécuté. Ne l'utiliser que sur des packs
dont on connaît la provenance, puisque le mod fera confiance à ce qui est inscrit ici.
"""
import hashlib
import re
import sys
import zipfile
from pathlib import Path

DEST = Path(__file__).resolve().parent.parent / "src/main/resources/net/ostore/ultralight/natives"
NAME = re.compile(r"ultralight-natives-([a-z]+-[a-z0-9]+)\.zip")


def sha256(stream):
    h = hashlib.sha256()
    for block in iter(lambda: stream.read(1 << 20), b""):
        h.update(block)
    return h.hexdigest()


def manifest(path):
    match = NAME.fullmatch(path.name)
    if not match:
        sys.exit(f"Nom de pack inattendu : {path.name}")
    with path.open("rb") as f:
        lines = [f"{sha256(f)}  {path.name}"]
    files = {}
    with zipfile.ZipFile(path) as z:
        for info in z.infolist():
            if info.is_dir():
                continue
            name = info.filename
            if not name.startswith(("bin/", "resources/")) or ".." in name.split("/") or name in files:
                sys.exit(f"Entrée refusée dans {path.name} : {name}")
            with z.open(info) as f:
                files[name] = sha256(f)
    lines += [f"{digest}  {name}" for name, digest in sorted(files.items())]
    return match.group(1), "\n".join(lines) + "\n"


if len(sys.argv) < 2:
    sys.exit(__doc__)
DEST.mkdir(parents=True, exist_ok=True)
for argument in sys.argv[1:]:
    platform, text = manifest(Path(argument))
    (DEST / f"{platform}.sha256").write_bytes(text.encode("utf-8"))
    print(f"{platform} : {text.split()[0]} ({text.count(chr(10)) - 1} fichiers)")
