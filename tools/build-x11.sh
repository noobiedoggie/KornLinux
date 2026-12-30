#!/bin/bash
# Compile l'écran graphique (serveur X de Termux:X11, GPL 3) pour Android : tools/build-x11.sh
set -euo pipefail
# Dépendances sur le PC : NDK 28.2, cmake, ninja, bison, patch, python3, git, curl.
cd "$(dirname "$0")/.."
OUT=$PWD/app/src/main/jniLibs/arm64-v8a
W=$PWD/build/native/x11
UBUNTU=http://archive.ubuntu.com/ubuntu/pool/main
rm -rf "$W"; mkdir -p "$W" "$OUT"

# clone <dépôt> <commit> <dossier>
clone() { git init -q "$3"; git -C "$3" fetch -q --depth 1 "https://github.com/$1" "$2"; git -C "$3" checkout -q FETCH_HEAD; }
clone termux/termux-x11 13d796df32cb83b35921b6263f724ced82d7a03c "$W/src"
CPP=$W/src/lorie/src/main/cpp
clone XQuartz/xorg-server f57878217f12788daa3845ef7cd6b6676f2d755b "$CPP/xserver"
clone anholt/libepoxy c84bc9459357a40e46e2fec0408d04fbdde2c973 "$CPP/libepoxy"

# Les autres bibliothèques viennent des archives officielles publiées par Ubuntu.
fetch() { # <chemin> <sha256> <dossier>
  curl -sSf --retry 5 --retry-all-errors "$UBUNTU/$1" -o "$W/archive"
  echo "$2  $W/archive" | sha256sum -c --quiet
  mkdir -p "$3"; tar -xf "$W/archive" -C "$3" --strip-components=1
}
fetch libf/libfontenc/libfontenc_1.1.10.orig.tar.gz 39ef163e175406a04858a144be1082d5eb9e060345490657f9e393b55be5dfff "$CPP/libfontenc"
fetch libx/libx11/libx11_1.8.14.orig.tar.gz ebb8a58549ddde50aa2e742b3b256557f451053d173be8dbfc2e8ac078eee1d6 "$CPP/libx11"
fetch libx/libxau/libxau_1.0.11.orig.tar.gz 3a321aaceb803577a4776a5efe78836eb095a9e44bbc7a465d29463e1a14f189 "$CPP/libxau"
fetch libx/libxcvt/libxcvt_0.1.3.orig.tar.xz a929998a8767de7dfa36d6da4751cdbeef34ed630714f2f4a767b351f2442e01 "$CPP/libxcvt"
fetch libx/libxdmcp/libxdmcp_1.1.5.orig.tar.gz 31a7abc4f129dcf6f27ae912c3eedcb94d25ad2e8f317f69df6eda0bc4e4f2f3 "$CPP/libxdmcp"
fetch libx/libxfont/libxfont_2.0.10.orig.tar.gz f43ccbc4c65f24ee1d5130cf96e0f2146f34c41461d461625804df995809f5e5 "$CPP/libxfont"
fetch libx/libxkbfile/libxkbfile_1.1.0.orig.tar.gz 2a92adda3992aa7cbad758ef0b8dfeaedebb49338b772c64ddf369d78c1c51d3 "$CPP/libxkbfile"
fetch libx/libxshmfence/libxshmfence_1.3.3.orig.tar.gz 6233ccd9fa80198835efc3039cdf8086ab2b218b17e77ebdb0a19913fcee58d3 "$CPP/libxshmfence"
fetch x/xtrans/xtrans_1.6.0.orig.tar.gz 936b74c60b19c317c3f3cb1b114575032528dbdaf428740483200ea874c2ca0a "$CPP/libxtrans"
fetch p/pixman/pixman_0.46.4.orig.tar.gz d09c44ebc3bd5bee7021c79f922fe8fb2fb57f7320f55e97ff9914d2346a591c "$CPP/pixman"
fetch x/xorgproto/xorgproto_2025.1.orig.tar.gz d6f89f65bafb8c9b735e0515882b8a1511e8e864dde5e9513e191629369f2256 "$CPP/xorgproto"
fetch x/x11-xkb-utils/x11-xkb-utils_7.7+9.tar.xz 27ae7efb512f3b816c66b7c7290f28de4ae811972e06c5e27a9124d2eab766d4 "$W/xkb-utils"
rmdir "$CPP/xkbcomp" 2>/dev/null || true; mv "$W/xkb-utils/xkbcomp" "$CPP/xkbcomp"
# Ubuntu publie la version 1.4.7 : sans ces deux lignes de la 1.5, que la retouche supprime ensuite, elle ne s'applique pas.
python3 - "$CPP/xkbcomp/xkbcomp.c" <<'PY2'
import pathlib, sys
f = pathlib.Path(sys.argv[1]); s = f.read_text()
for a, b in (
    ('(strcmp(argv[i], "-help") == 0))\n', '(strcmp(argv[i], "-help") == 0)\n                 || (strcmp(argv[i], "--help") == 0))\n'),
    ('else if (strcmp(argv[i], "-version") == 0)\n', 'else if ((strcmp(argv[i], "-version") == 0) ||\n                 (strcmp(argv[i], "--version") == 0))\n'),
):
    assert s.count(a) == 1, a
    s = s.replace(a, b)
f.write_text(s)
PY2

# Cinq touches plus récentes que les définitions publiées par Ubuntu, absentes des téléphones.
sed -i -E '/XF86XK_(ElectronicPrivacyScreenOn|ElectronicPrivacyScreenOff|ActionOnSelection|ContextualInsert|ContextualQuery) /d' "$CPP/lorie/xserver/InitInput.c"

# KornLinux envoie tous les gestes comme ceux d'une souris : sans écran tactile déclaré, les sites et les logiciels voient un PC.
sed -i -E '/^    (lorieTouch = |[A-Za-z]+\((NULL, )?lorieTouch, )/d' "$CPP/lorie/xserver/InitInput.c"
! grep -E '^    .*\blorieTouch\b' "$CPP/lorie/xserver/InitInput.c"

# Le port réseau de Termux:X11 ne sert qu'à prévenir une autre appli : ici tout est dans la même.
sed -i 's/^    host->setDocumentTag(tag);$/&\n    if (host) return;/' "$CPP/lorie/cmdentrypoint.cpp"
grep -q "if (host) return;" "$CPP/lorie/cmdentrypoint.cpp"

# Numéros des appels de l'interface AIDL, dans l'ordre du fichier.
mkdir -p "$W/aidl"
python3 - "$W/src/lorie/src/main/aidl/com/termux/x11" "$W/aidl" <<'PY'
import pathlib, re, sys
for f in pathlib.Path(sys.argv[1]).glob("*.aidl"):
    codes = "".join(f"    {f.stem}_{m} = {i},\n" for i, m in enumerate(re.findall(r"(\w+)\(.*\);", f.read_text()), 1))
    pathlib.Path(sys.argv[2], f.stem + ".h").write_text(
        f'#pragma once\n#define {f.stem}_DESCRIPTOR "com.termux.x11.{f.stem}"\nenum {{\n{codes}}};\n')
PY

NDK=$ANDROID_HOME/ndk/28.2.13676358
cmake -S "$CPP" -B "$W/build" -G Ninja -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-30 -DANDROID_STL=c++_static \
  -DLOADER="$W/src/shell-loader/src/main/c/loader.cpp" -DAIDL_HEADERS="$W/aidl" -DAPPLICATION_ID=org.kornlinux > "$W/cmake.log"
cmake --build "$W/build" --target Xlorie
"$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip" -o "$OUT/libXlorie.so" "$W/build/libXlorie.so"
ls -l "$OUT/libXlorie.so"
