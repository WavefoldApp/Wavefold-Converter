#!/usr/bin/env bash
# Reproducible offline audio converter. Build only MP3/FLAC and copied cover art.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
repo="$(cd "$here/../.." && pwd)"
work="${WORK:-$repo/build/converter}"
mkdir -p "$work"
work="$(cd "$work" && pwd)"
ndk="${ANDROID_NDK:-${ANDROID_HOME:?Set ANDROID_NDK or ANDROID_HOME}/ndk/27.0.12077973}"
tc="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin"
jobs="${JOBS:-2}"
ff=ffmpeg-8.0.4
lame=lame_3.100.orig
fetch() {
    local filename=$1 url=$2 digest=$3
    if [[ ! -f "$work/$filename" ]]; then curl --fail --location --retry 2 "$url" -o "$work/$filename"; fi
    (cd "$work"; printf '%s  %s\n' "$digest" "$filename" | sha256sum -c -)
}
fetch "$ff.tar.xz" "https://ffmpeg.org/releases/$ff.tar.xz" 4ac09a40b68b0d5328c195b264ed92021d821bfc26dfba80c3be25c47aec2e3a
fetch "$lame.tar.gz" "https://deb.debian.org/debian/pool/main/l/lame/$lame.tar.gz" ddfe36cab873794038ae2c1210557ad34857a4b6bdc515785d1da9e175b1da1e
for abi in ${ABIS:-arm64-v8a armeabi-v7a x86_64}; do
    case "$abi" in
        arm64-v8a) triple=aarch64-linux-android; host=aarch64-linux-android; arch=aarch64 ;;
        armeabi-v7a) triple=armv7a-linux-androideabi; host=arm-linux-androideabi; arch=arm ;;
        x86_64) triple=x86_64-linux-android; host=$triple; arch=x86_64 ;;
        *) echo "Unsupported ABI $abi" >&2; exit 1 ;;
    esac
    build="$work/$abi"
    mkdir -p "$build"
    prefix="$build/prefix"
    [[ -d "$build/lame-3.100" ]] || tar -xf "$work/$lame.tar.gz" -C "$build"
    [[ -d "$build/$ff" ]] || tar -xf "$work/$ff.tar.xz" -C "$build"
    cc="$tc/${triple}26-clang"
    (
        cd "$build/lame-3.100"
        CC="$cc" AR="$tc/llvm-ar" RANLIB="$tc/llvm-ranlib" STRIP="$tc/llvm-strip" \
            CFLAGS="-O2 -fPIC" ./configure --host="$host" --prefix="$prefix" --disable-shared --enable-static \
            --disable-frontend --disable-decoder --disable-gtktest --disable-nasm
        make -j"$jobs"
        make install
    )
    (
        cd "$build/$ff"
        PKG_CONFIG_LIBDIR="$prefix/lib/pkgconfig" ./configure \
           --prefix="$prefix" --target-os=android --arch="$arch" --enable-cross-compile \
           --cc="$cc" --cxx="$tc/${triple}26-clang++" --ar="$tc/llvm-ar" --nm="$tc/llvm-nm" \
           --ranlib="$tc/llvm-ranlib" --strip="$tc/llvm-strip" \
           --extra-cflags="-I$prefix/include -fPIC -O2" \
           --extra-ldflags="-L$prefix/lib -Wl,-z,max-page-size=16384 -pie" \
           --enable-gpl --enable-version3 --enable-static --disable-shared \
           --disable-autodetect --enable-zlib --disable-network --disable-doc --disable-debug --disable-avdevice \
           --disable-ffplay --disable-ffprobe --disable-x86asm --disable-everything \
           --enable-ffmpeg --enable-libmp3lame --enable-avfilter --enable-avformat --enable-swresample \
           --enable-protocol=file,pipe --enable-demuxer=mp3,flac --enable-muxer=mp3,flac \
           --enable-decoder=mp3,mp3float,flac,png,mjpeg \
           --enable-encoder=libmp3lame,flac --enable-parser=mpegaudio,flac,png,mjpeg \
           --enable-filter=aresample,aformat,anull,atrim,format,trim
        make -j"$jobs" ffmpeg
        out="$repo/app/src/main/jniLibs/$abi/libwavefoldconvert.so"
        mkdir -p "$(dirname "$out")"
        cp ffmpeg "$out"
        "$tc/llvm-strip" --strip-unneeded "$out"
        "$tc/llvm-readelf" -h "$out" | grep -E 'Type:|Machine:'
        "$tc/llvm-readelf" -l "$out" | grep -E 'INTERP|LOAD'
    )
done
