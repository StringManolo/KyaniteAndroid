#!/usr/bin/env python3
"""Fetch the X keyboard data (xkeyboard-config, usr/share/X11/xkb) from Termux's apt repo: the X server needs it as
XKB_CONFIG_ROOT. sha256-checked against the repo index.

  fetch_xkb.py build-gui/xkb
"""
import gzip, hashlib, lzma, shutil, subprocess, sys, tempfile, urllib.request
from pathlib import Path

REPO = "https://packages.termux.dev/apt/termux-x11"
PKG = "xkeyboard-config"


def fetch(url):
    with urllib.request.urlopen(url, timeout=300) as r:
        return r.read()


def index(arch):
    base = f"{REPO}/dists/x11/main/binary-{arch}/Packages"
    for ext, dec in ((".xz", lzma.decompress), (".gz", gzip.decompress), ("", lambda b: b)):
        try:
            return dec(fetch(base + ext)).decode()
        except Exception as e:  # noqa
            print(f"index{ext} failed: {e}")
    return None


def find(arch):
    idx = index(arch)
    if not idx:
        return None
    for block in idx.split("\n\n"):
        f = {}
        for line in block.splitlines():
            if ":" in line and not line.startswith(" "):
                k, v = line.split(":", 1)
                f[k.strip()] = v.strip()
        if f.get("Package") == PKG:
            return f
    return None


def main():
    out = Path(sys.argv[1]).resolve()
    f = None
    for arch in ("aarch64", "all", "arm"):
        f = find(arch)
        if f:
            break
    if not f:
        sys.exit(f"{PKG} not found in the Termux repo")
    data = fetch(f"{REPO}/{f['Filename']}")
    got = hashlib.sha256(data).hexdigest()
    if got != f.get("SHA256"):
        sys.exit(f"sha256 mismatch for {PKG}: {got} != {f.get('SHA256')}")
    work = Path(tempfile.mkdtemp())
    (work / "x").mkdir()
    (work / "p.deb").write_bytes(data)
    subprocess.check_call(["dpkg-deb", "-x", str(work / "p.deb"), str(work / "x")])

    # La ruta real puede ser share/X11/xkb (symlink) o share/xkeyboard-config-2
    candidates = list((work / "x").glob("**/share/X11/xkb")) + \
                 list((work / "x").glob("**/share/xkeyboard-config-2"))
    src = None
    for p in candidates:
        real = p.resolve() if p.is_symlink() else p
        if (real / "rules").exists():
            src = real
            break
    if not src:
        sys.exit("usr/share/X11/xkb (o share/xkeyboard-config-2) not found in the package")

    shutil.rmtree(out, ignore_errors=True)
    shutil.copytree(src, out, symlinks=False)
    Path("build-info").mkdir(exist_ok=True)
    with open("build-info/termux-provenance.txt", "a") as p:
        p.write(f"{PKG} {f.get('Version')} sha256={got} {REPO}/{f['Filename']}\n")
    print("xkb ->", out)


if __name__ == "__main__":
    main()
