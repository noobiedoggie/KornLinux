#!/usr/bin/env python3
"""Prépare le système Ubuntu embarqué dans l'APK : tools/build-rootfs.py [arm64-v8a|x86_64]

L'archive officielle est modifiée en flux, sans être décompressée sur le disque.
"""
import gzip, hashlib, io, os, posixpath, sys, tarfile, urllib.request

ABI = sys.argv[1] if len(sys.argv) > 1 else "arm64-v8a"
ARCH = {"arm64-v8a": "arm64", "x86_64": "amd64"}[ABI]
BASE = "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/"
NAME = f"ubuntu-base-24.04.5-base-{ARCH}.tar.gz"
OUT = os.path.join(os.path.dirname(__file__), "..", "app/src", ABI, "assets")

FILES = {
    "etc/resolv.conf": "nameserver 1.1.1.1\nnameserver 8.8.8.8\n",
    "etc/hosts": "127.0.0.1 localhost\n::1 localhost\n",
    # Sans vrai root, apt ne peut pas passer à l'utilisateur _apt.
    "etc/apt/apt.conf.d/99korn": 'APT::Sandbox::User "root";\n',
    # Sans ça, dpkg attend la mémoire du téléphone après chaque fichier.
    "etc/dpkg/dpkg.cfg.d/korn": "force-unsafe-io\n",
    # Pas de systemd ici : les paquets ne doivent pas lancer leurs services.
    "usr/sbin/policy-rc.d": "#!/bin/sh\nexit 101\n",
}

data = urllib.request.urlopen(BASE + NAME).read()
sums = urllib.request.urlopen(BASE + "SHA256SUMS").read().decode()
if f"{hashlib.sha256(data).hexdigest()} *{NAME}" not in sums:
    sys.exit("Somme SHA-256 incorrecte")

os.makedirs(OUT, exist_ok=True)
seen, links = set(), 0
# Extension .bin : l'outil d'assets d'Android décompresse les .gz tout seul.
with tarfile.open(fileobj=io.BytesIO(data)) as src, \
     gzip.GzipFile(os.path.join(OUT, "rootfs.bin"), "wb", mtime=0) as gz, \
     tarfile.open(fileobj=gz, mode="w", format=tarfile.GNU_FORMAT) as dst:
    for m in src:
        path = posixpath.normpath(m.name)
        # Android fournit /dev ; nos versions remplacent les fichiers d'origine.
        if path.startswith("dev/") or path in FILES:
            continue
        if m.islnk():  # Android interdit les liens physiques aux applis.
            target = posixpath.normpath(m.linkname)
            assert target in seen, target
            m.type, m.linkname = tarfile.SYMTYPE, posixpath.relpath(target, posixpath.dirname(path))
            links += 1
        assert m.isreg() or m.isdir() or m.issym(), path
        seen.add(path)
        m.name = path
        dst.addfile(m, src.extractfile(m) if m.isreg() else None)
    for path, text in FILES.items():
        m = tarfile.TarInfo(path)
        m.size, m.mode = len(text.encode()), 0o755 if text.startswith("#!") else 0o644
        dst.addfile(m, io.BytesIO(text.encode()))
print(f"{ABI}: {len(seen)} entrées, {links} liens physiques convertis")
