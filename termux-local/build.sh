#!/data/data/com.termux/files/usr/bin/bash
set -Eeuo pipefail

PROJECT_DIR="${1:-$PWD}"
PROJECT_DIR="$(realpath "$PROJECT_DIR")"

fail() { printf '\n[BUILD FAILED] %s\n' "$*" >&2; exit 1; }

[[ -d "$PROJECT_DIR" ]] || fail "پوشه پروژه پیدا نشد: $PROJECT_DIR"
[[ -f "$PROJECT_DIR/gradlew" ]] || fail "فایل gradlew پیدا نشد. فقط پروژه‌های Android مبتنی بر Gradle پشتیبانی می‌شوند."
[[ -n "${ANDROID_HOME:-}" && -d "$ANDROID_HOME/platforms" ]] || fail "Android SDK نصب نیست. ابتدا install.sh را اجرا و محیط را فعال کن."
[[ "$(uname -m)" == "aarch64" ]] || fail "این نسخه فقط برای ARM64 است."

if find "$PROJECT_DIR" -type f -name '*.aidl' -print -quit | grep -q . && ! command -v aidl >/dev/null 2>&1; then
  printf '[WARNING] پروژه فایل AIDL دارد، اما ابزار aidl بومی در Termux پیدا نشد. ساخت ممکن است شکست بخورد.\n' >&2
fi

if find "$PROJECT_DIR" -type f \( -name 'CMakeLists.txt' -o -name '*.c' -o -name '*.cpp' \) -print -quit | grep -q .; then
  printf '[WARNING] پروژه احتمالاً کد بومی C/C++ دارد و ممکن است به NDK/CMake نیاز داشته باشد.\n' >&2
fi

chmod +x "$PROJECT_DIR/gradlew"
cd "$PROJECT_DIR"

printf '\n[PARHAM APK BUILDER] شروع ساخت نسخه Debug...\n'
printf '[INFO] پروژه: %s\n\n' "$PROJECT_DIR"

./gradlew --no-daemon --stacktrace assembleDebug

APK="$(find "$PROJECT_DIR" -type f -path '*/build/outputs/apk/*/debug/*.apk' -print | head -n 1)"
[[ -n "$APK" ]] || fail "Gradle موفق شد اما فایل APK در مسیر معمول پیدا نشد."

OUT="$HOME/storage/downloads"
mkdir -p "$OUT"
DEST="$OUT/$(basename "$APK")"
cp -f "$APK" "$DEST"

printf '\n[SUCCESS] ساخت APK تمام شد.\n'
printf 'فایل خروجی: %s\n' "$DEST"
