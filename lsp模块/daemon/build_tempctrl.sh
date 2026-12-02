#!/bin/sh
# ============================================================================
# tempctrl 构建环境约束（唯一权威说明；其它文件一律指向本段，不得复制）
# ----------------------------------------------------------------------------
# 1. 工具链：NDK r27c 的 aarch64-linux-android21-clang；本地与 GitHub Actions CI 均可编译。
# 2. 不得用 Termux 编译：Termux 的 clang 链接 Termux 自带 libc（非 Android bionic），
#    产物在真机上 PT_TLS 对齐错误不可用（编出来只能看语法错误）。
# 3. 链接方式：NDK 对 API 21+ 默认 -pie 动态链接，刻意不传 -static；
#    依赖设备 /system/lib64/libc.so。静态链接会带出 PT_TLS p_align=8 问题（见第 5 条）。
# 4. -lm 必需：动态链接下 libm 是独立的 libm.so，代码用了 powf，删掉会 undefined symbol。
# 5. patch_tls.py 在编译后执行（CI 或本地 build_local_apk.sh）：PT_TLS p_align < 64 时改写为 64；
#    无 PT_TLS 段或已满足 >= 64 时为空操作（可安全重复执行）。
# 6. 本文件是编译参数的唯一来源，build.yml 与文档只调用本脚本，勿在别处复制命令行。
# ============================================================================
#
# 用法: CC=<clang 完整路径> sh build_tempctrl.sh <源码路径> <输出路径>
# 例:   CC=/opt/ndk/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android21-clang \
#         sh "lsp模块/daemon/build_tempctrl.sh" "lsp模块/daemon/tempctrl.c" tempctrl
# 例（本地 Windows NDK）:
#       CC=D:/tools/android-ndk-r27c/toolchains/llvm/prebuilt/windows-x86_64/bin/aarch64-linux-android21-clang.cmd \
#         sh "lsp模块/daemon/build_tempctrl.sh" "lsp模块/daemon/tempctrl.c" tempctrl
#       编译后执行 python lsp模块/daemon/patch_tls.py tempctrl（build_local_apk.sh 已封装全流程）
set -e

if [ -z "$CC" ]; then
    echo "error: 环境变量 CC 未设置（应指向 NDK 的 aarch64-linux-android21-clang）" >&2
    exit 1
fi

if [ -z "$1" ]; then
    echo "error: 缺少参数 1：源码路径" >&2
    exit 1
fi

if [ -z "$2" ]; then
    echo "error: 缺少参数 2：输出路径" >&2
    exit 1
fi

SRC="$1"
OUT="$2"

# -Oz 代替 -O2：体积优先（守护程序是 5s 周期的轻负载循环，性能余量充足）；
# --icf=safe：lld 的安全等同代码折叠，只合并确定等价的函数，不做 --icf=all 的激进合并。
# --hash-style=gnu 去 SysV .hash；--pack-dyn-relocs=android 压缩 .rela（需 API 23+，minSdk 25 满足）；
# -fno-ident 去编译器版本串。三者合计约 -1.9KB。
"$CC" \
    -Oz \
    -fno-ident \
    -ffunction-sections -fdata-sections \
    -Wl,--gc-sections -Wl,--strip-all -Wl,--icf=safe \
    -Wl,--hash-style=gnu -Wl,--pack-dyn-relocs=android \
    -fno-unwind-tables -fno-asynchronous-unwind-tables \
    -o "$OUT" "$SRC" -lm

# --strip-sections 不是链接器参数：用 llvm-objcopy 后处理删除节头表（程序头保留，加载器不受影响），
# 再省约 2.2KB。找不到 objcopy（或显式 OBJCOPY=空）时跳过，只损失体积、不影响运行。
OBJCOPY="${OBJCOPY:-}"
if [ -z "$OBJCOPY" ]; then
    for cand in "$(dirname "$CC")/llvm-objcopy" "$(dirname "$CC")/llvm-objcopy.exe"; do
        if [ -x "$cand" ]; then OBJCOPY="$cand"; break; fi
    done
fi
if [ -n "$OBJCOPY" ]; then
    "$OBJCOPY" --strip-sections "$OUT" "$OUT.stripped"
    mv "$OUT.stripped" "$OUT"
    chmod 755 "$OUT" 2>/dev/null || true
else
    echo "warning: llvm-objcopy not found; skip --strip-sections" >&2
fi
