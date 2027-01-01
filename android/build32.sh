#!/bin/bash
# 32-bit ARM (armeabi-v7a) build of mic_tee for the Max station.
# audioserver + audio HAL are ELF32, so the effect library must be ELF32 too.
set -eu
cd /mnt/d/YaJarvis-Max/yt120/pr289wt/android
CLANG=/mnt/c/Users/Pro100-Adm/AppData/Local/Android/Sdk/ndk/27.0.12077973/toolchains/llvm/prebuilt/windows-x86_64/bin/clang.exe
"$CLANG" --target=armv7a-linux-androideabi28 \
  -std=gnu11 -O2 -Wall -Wextra -Werror \
  -shared -fPIC -fvisibility=hidden \
  -DMIC_TEE_SOCKET='"/data/user/0/local.yajarvis.max/files/mic.sock"' \
  -DMIC_TEE_RAW_SOCKET='"/data/user/0/local.yajarvis.max/files/raw_mic.sock"' \
  -DMIC_TEE_NEAR_SOCKET='"/tmp/jarvisd/near_mic.sock"' \
  -Wl,-soname,libyandexvqe.so \
  -o libyandexvqe.so.32 \
  mic_tee.c -ldl -lm
echo "BUILD OK"