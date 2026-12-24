#!/usr/bin/env bash
# Usage: build-tor.sh arm64-v8a|armeabi-v7a . Builds the newest stable Tor as jniLibs/<abi>/libtor.so
set -euo pipefail
ABI=$1; API=24; ROOT=$PWD; W=$ROOT/build/tor-$ABI; P=$W/prefix
NDK=${ANDROID_NDK_HOME:-$ANDROID_NDK_LATEST_HOME}; export ANDROID_NDK_ROOT=$NDK
T=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin; export PATH=$T:$PATH
case $ABI in arm64-v8a) H=aarch64-linux-android; C=$H; O=android-arm64; A=6;;
  armeabi-v7a) H=arm-linux-androideabi; C=armv7a-linux-androideabi; O=android-arm; A=5;; *) exit 1;; esac
latest(){ git ls-remote --tags --refs "$1" | grep -oE "refs/tags/$2$" | cut -d/ -f3 | sort -V | tail -1; }
get(){ local t; t=$(latest "$2" "$3"); echo "$1: $t"; git clone -q --depth 1 -b "$t" "$2" "$W/$1"; }
rm -rf "$W"; mkdir -p "$W"
get openssl https://github.com/openssl/openssl.git 'openssl-3\.5\.[0-9]+'
get libevent https://github.com/libevent/libevent.git 'release-2\.1\.[0-9]+-stable'
get zlib https://github.com/madler/zlib.git 'v[0-9]+(\.[0-9]+)+'
get tor https://gitlab.torproject.org/tpo/core/tor.git 'tor-[0-9]+(\.[0-9]+){3}'
export CC=$T/$C$API-clang AR=$T/llvm-ar RANLIB=$T/llvm-ranlib CFLAGS="-fPIC -O2"
export LDFLAGS="-Wl,-z,max-page-size=16384"
cd $W/openssl; env -u CC ./Configure $O no-shared no-tests -D__ANDROID_API__=$API --prefix=$P --libdir=lib; make -s -j$(nproc); make -s install_sw
cd $W/zlib; ./configure --static --prefix=$P; make -s -j$(nproc); make -s install
cd $W/libevent; ./autogen.sh; ./configure --host=$H --prefix=$P --disable-shared --disable-samples CPPFLAGS=-I$P/include LDFLAGS="$LDFLAGS -L$P/lib"; make -s -j$(nproc); make -s install
cd $W/tor; ./autogen.sh
# From tb4a: Bionic needs an aligned TLS segment.
printf '.section .tdata,"awT",%%progbits\n.p2align %s\n.zero %s\n' $A $((1<<A)) > tls.S; $CC -c tls.S -o tls.o
./configure --host=$H --disable-asciidoc --disable-tool-name-check --disable-lzma --disable-zstd --disable-unittests \
  --enable-static-openssl --enable-static-libevent --enable-static-zlib \
  --with-openssl-dir=$P --with-libevent-dir=$P --with-zlib-dir=$P LIBS="$PWD/tls.o"
make -s -j$(nproc)
install -D src/app/tor $ROOT/app/src/main/jniLibs/$ABI/libtor.so
$T/llvm-strip $ROOT/app/src/main/jniLibs/$ABI/libtor.so
