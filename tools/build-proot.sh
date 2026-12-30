#!/bin/bash
# Compile PRoot (version Termux) et son loader pour Android : tools/build-proot.sh [arm64-v8a|x86_64]
set -euo pipefail
# Dépendances sur le PC : NDK 28.2, gawk, make, git, curl.
ABI=${1:-arm64-v8a}
case $ABI in arm64-v8a) T=aarch64;; x86_64) T=x86_64;; *) echo "ABI inconnue: $ABI"; exit 1;; esac
PROOT_COMMIT=2977dee
TALLOC=talloc-2.4.2
TALLOC_SHA=85ecf9e465e20f98f9950a52e9a411e14320bc555fa257d87697b7e7a9b1d8a6

cd "$(dirname "$0")/.."
BIN=$ANDROID_HOME/ndk/28.2.13676358/toolchains/llvm/prebuilt/linux-x86_64/bin
OUT=$PWD/app/src/main/jniLibs/$ABI
W=$PWD/build/native/$ABI
rm -rf "$W"; mkdir -p "$W" "$OUT"

curl -sSfL "http://archive.ubuntu.com/ubuntu/pool/main/t/talloc/talloc_2.4.2.orig.tar.gz" -o "$W/talloc.tgz"
echo "$TALLOC_SHA  $W/talloc.tgz" | sha256sum -c --quiet
tar -xzf "$W/talloc.tgz" -C "$W"
git clone -q https://github.com/termux/proot.git "$W/proot"
git -C "$W/proot" checkout -q $PROOT_COMMIT

export CC="$BIN/$T-linux-android30-clang" STRIP="$BIN/llvm-strip" OBJCOPY="$BIN/llvm-objcopy" OBJDUMP="$BIN/llvm-objdump"

# talloc tient en un seul fichier : inutile de lancer tout le système de build de Samba.
cat > "$W/config.h" <<C
#define _GNU_SOURCE 1
$(for h in STDINT INTTYPES STRING STRINGS STDBOOL UNISTD SYS_TYPES SYS_TIME SYS_PARAM LIMITS DLFCN; do echo "#define HAVE_${h}_H 1"; done)
$(for f in BOOL _BOOL INTPTR_T UINTPTR_T PTRDIFF_T VA_COPY MEMMOVE MEMCPY MEMSET MEMSET_EXPLICIT MEMMEM STRDUP STRNDUP STRNLEN STRERROR STRTOLL STRTOULL STRTOK_R STRCASESTR STRLCPY STRLCAT STRSEP STRPTIME ASPRINTF VASPRINTF VSNPRINTF SNPRINTF DPRINTF VDPRINTF C99_VSNPRINTF SETENV UNSETENV SETEUID SETEGID SETRESUID SETRESGID CHOWN LCHOWN LINK READLINK SYMLINK REALPATH MKDTEMP MKSTEMP FTRUNCATE PREAD PWRITE POLL SOCKETPAIR INITGROUPS USLEEP UTIME UTIMES TIMEGM RENAME WAITPID DLOPEN DLSYM DLCLOSE DLERROR CONSTRUCTOR_ATTRIBUTE VISIBILITY_ATTR; do echo "#define HAVE_$f 1"; done)
#define TALLOC_BUILD_VERSION_MAJOR 2
#define TALLOC_BUILD_VERSION_MINOR 4
#define TALLOC_BUILD_VERSION_RELEASE 2
C
$CC -O2 -fPIC -w -D__STDC_WANT_LIB_EXT1__=1 -I"$W" -I"$W/$TALLOC/lib/replace" -I"$W/$TALLOC" -c "$W/$TALLOC/talloc.c" -o "$W/talloc.o"
"$BIN/llvm-ar" rcs "$W/libtalloc.a" "$W/talloc.o"

make -s -j"$(nproc)" -C "$W/proot/src" V=1 PROOT_UNBUNDLE_LOADER=/nonexistent \
  CPPFLAGS="-D_FILE_OFFSET_BITS=64 -D_GNU_SOURCE -I. -I$W/proot/src/ -I$W/$TALLOC" \
  LDFLAGS="-L$W -ltalloc -Wl,-z,noexecstack -Wl,-z,max-page-size=16384" proot

# Android n'extrait et n'autorise à exécuter que les fichiers nommés lib*.so.
"$STRIP" -o "$OUT/libproot.so" "$W/proot/src/proot"
"$STRIP" -o "$OUT/libproot-loader.so" "$W/proot/src/loader/loader"
ls -l "$OUT"
