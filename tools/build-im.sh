#!/bin/bash
# Compile ce qui prévient KornLinux depuis Linux : champs de texte (GTK 3 et Electron), et fenêtres réduites ou fermées.
# Il faut gcc-aarch64-linux-gnu et les en-têtes de GTK 3 (libgtk-3-dev, ou GTK_CFLAGS=-I… pour d'autres).
set -e
cd "$(dirname "$0")/.."
OUT=app/src/main/assets/linux/usr/local/lib/korn/im-korn.so
# Les fonctions de GTK viennent du logiciel qui charge le module : rien à lier ici.
aarch64-linux-gnu-gcc -shared -fPIC -Os -s -Wall -Wno-unused-function ${GTK_CFLAGS:-$(pkg-config --cflags gtk+-3.0)} \
  tools/im-korn.c -o "$OUT"

# libX11 vient d'Ubuntu, dans le téléphone : pour compiler, des fonctions vides aux mêmes noms suffisent.
STUB=$(mktemp -d); trap 'rm -rf "$STUB"' EXIT
grep -oE '\bX[A-Z][A-Za-z]+\(' tools/korn-windows.c | sort -u | sed 's/(/(void) {}/; s/^/void /' > "$STUB/x11.c"
aarch64-linux-gnu-gcc -shared -fPIC "$STUB/x11.c" -Wl,-soname,libX11.so.6 -o "$STUB/libX11.so"
WINDOWS=app/src/main/assets/linux/usr/local/bin/korn-windows
aarch64-linux-gnu-gcc -Os -s -Wall ${X11_CFLAGS:-$(pkg-config --cflags x11)} tools/korn-windows.c -o "$WINDOWS" -L"$STUB" -lX11
ls -l "$OUT" "$WINDOWS"
