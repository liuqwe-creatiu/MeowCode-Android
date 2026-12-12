#!/usr/bin/env bash
# 下载 arm64 Android 版 PRoot 及其依赖，改名为 lib*.so 放入 jniLibs，
# 使其随 APK 安装到 nativeLibraryDir（Android 10+ 只有这里允许执行二进制）。
# 仅在构建时使用 Termux 软件仓库里编译好的二进制，运行时不依赖 Termux App。
# 依赖：curl、ar/readelf(binutils)、tar、xz、python3
set -euo pipefail

REPO="${TERMUX_REPO:-https://packages.termux.dev/apt/termux-main}"
ARCH=aarch64
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$ROOT/app/src/main/jniLibs/arm64-v8a"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

for tool in curl ar tar python3 readelf; do
  command -v "$tool" >/dev/null || { echo "缺少 $tool，请先安装" >&2; exit 1; }
done

echo "==> 获取软件包索引"
curl -fsSL "$REPO/dists/stable/main/binary-$ARCH/Packages" -o "$WORK/Packages"

fetch() {
  local pkg="$1" file
  file=$(awk -v p="$pkg" '$1=="Package:"{c=$2} $1=="Filename:" && c==p {print $2; exit}' "$WORK/Packages")
  [ -n "$file" ] || { echo "找不到 $pkg" >&2; exit 1; }
  echo "==> 下载 $file"
  curl -fsSL "$REPO/$file" -o "$WORK/$pkg.deb"
  mkdir -p "$WORK/$pkg"
  (cd "$WORK/$pkg" && ar x "../$pkg.deb" && tar xf data.tar.*)
}

fetch proot
fetch libtalloc
fetch libandroid-shmem

P="$WORK/proot/data/data/com.termux/files/usr"
T="$WORK/libtalloc/data/data/com.termux/files/usr"
S="$WORK/libandroid-shmem/data/data/com.termux/files/usr"

mkdir -p "$OUT"
cp "$P/bin/proot"              "$OUT/libproot.so"
cp "$P/libexec/proot/loader"   "$OUT/libproot-loader.so"
[ -f "$P/libexec/proot/loader32" ] && cp "$P/libexec/proot/loader32" "$OUT/libproot-loader32.so"
# 依赖库改用 App 专属文件名，并且库文件本身不经 patchelf 重写
# （patchelf 会重排 ELF 段，在部分手机上导致 "cannot locate symbol" 或
#  "empty/missing DT_HASH/DT_GNU_HASH"）。只原地改写动态段里的字符串。
rm -f "$OUT"/libtalloc.so "$OUT"/libandroid-shmem.so "$OUT"/liblstalloc.so "$OUT"/liblsshmem.so
cp "$(readlink -f "$T/lib/libtalloc.so.2")" "$OUT/liblstalloc.so"
cp "$S/lib/libandroid-shmem.so" "$OUT/liblsshmem.so"

PATCH="$ROOT/scripts/patch-elf-strings.py"
python3 "$PATCH" "$OUT/libproot.so" \
  needed:libtalloc.so.2=liblstalloc.so \
  needed:libandroid-shmem.so=liblsshmem.so \
  'runpath:/data/data/com.termux/files/usr/lib=$ORIGIN'
python3 "$PATCH" "$OUT/liblstalloc.so" \
  soname:libtalloc.so.2=liblstalloc.so \
  'runpath:/data/data/com.termux/files/usr/lib=$ORIGIN'
python3 "$PATCH" "$OUT/liblsshmem.so" \
  'runpath:/data/data/com.termux/files/usr/lib=$ORIGIN'

# 校验：libproot.so 只依赖 App 自带库和系统库
NEEDED=$(readelf -d "$OUT/libproot.so" | sed -n 's/.*NEEDED.*\[\(.*\)\]/\1/p')
echo "libproot.so NEEDED: $(echo $NEEDED)"
for n in $NEEDED; do
  case "$n" in
    liblstalloc.so|liblsshmem.so|libc.so|libdl.so|libm.so|liblog.so) ;;
    *) echo "意外的依赖 $n" >&2; exit 1 ;;
  esac
done
chmod 755 "$OUT"/*.so

echo "==> 完成："
ls -l "$OUT"
