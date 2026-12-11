#!/data/data/com.termux/files/usr/bin/bash
set -Eeuo pipefail

PROJECT_DIR="${1:-$PWD}"
PROJECT_DIR="$(realpath "$PROJECT_DIR")"

fail() { printf '\n[BUILD FAILED] %s\n' "$*" >&2; exit 1; }

[[ -d "$PROJECT_DIR" ]] || fail "پوشه پروژه پیدا نشد: $PROJECT_DIR"
[[ -n "${ANDROID_HOME:-}" && -d "$ANDROID_HOME/platforms" ]] || fail "Android SDK نصب نیست. ابتدا install.sh را اجرا و محیط را فعال کن."
[[ "$(uname -m)" == "aarch64" ]] || fail "این نسخه فقط برای ARM64 است."

if find "$PROJECT_DIR" -type f -name '*.aidl' -print -quit | grep -q . && ! command -v aidl >/dev/null 2>&1; then
  printf '[WARNING] پروژه فایل AIDL دارد، اما ابزار aidl بومی در Termux پیدا نشد. ساخت ممکن است شکست بخورد.\n' >&2
fi

if find "$PROJECT_DIR" -type f \( -name 'CMakeLists.txt' -o -name '*.c' -o -name '*.cpp' \) -print -quit | grep -q .; then
  printf '[WARNING] پروژه احتمالاً کد بومی C/C++ دارد و ممکن است به NDK/CMake نیاز داشته باشد.\n' >&2
fi

cd "$PROJECT_DIR"
GRADLE_CMD=""

if [[ -f "$PROJECT_DIR/gradlew" && -f "$PROJECT_DIR/gradle/wrapper/gradle-wrapper.properties" && -f "$PROJECT_DIR/gradle/wrapper/gradle-wrapper.jar" ]]; then
  chmod +x "$PROJECT_DIR/gradlew"
  GRADLE_CMD="./gradlew"
else
  printf '[INFO] Gradle Wrapper کامل وجود ندارد؛ در حال انتخاب Gradle سازگار...\n'
  AGP_VERSION="$(grep -RhoE 'com\.android\.application[^0-9]*[0-9]+\.[0-9]+\.[0-9]+|com\.android\.tools\.build:gradle:[0-9]+\.[0-9]+\.[0-9]+' . --include='*.gradle' --include='*.gradle.kts' 2>/dev/null | grep -oE '[0-9]+\.[0-9]+\.[0-9]+' | head -n 1 || true)"
  GRADLE_VERSION=""
  case "$AGP_VERSION" in
    8.7.*) GRADLE_VERSION="8.9" ;;
    8.6.*) GRADLE_VERSION="8.7" ;;
    8.5.*) GRADLE_VERSION="8.7" ;;
    8.4.*) GRADLE_VERSION="8.6" ;;
    8.3.*) GRADLE_VERSION="8.4" ;;
    8.2.*) GRADLE_VERSION="8.2" ;;
    8.1.*) GRADLE_VERSION="8.0" ;;
    8.0.*) GRADLE_VERSION="8.0" ;;
  esac

  if [[ -n "$GRADLE_VERSION" ]]; then
    GRADLE_HOME_LOCAL="$HOME/.parham-gradle/gradle-$GRADLE_VERSION"
    if [[ ! -x "$GRADLE_HOME_LOCAL/bin/gradle" ]]; then
      mkdir -p "$HOME/.parham-gradle"
      TMP_ZIP="$HOME/.parham-gradle/gradle-$GRADLE_VERSION-bin.zip"
      wget -q --show-progress "https://services.gradle.org/distributions/gradle-$GRADLE_VERSION-bin.zip" -O "$TMP_ZIP"
      unzip -q -o "$TMP_ZIP" -d "$HOME/.parham-gradle"
      rm -f "$TMP_ZIP"
    fi
    GRADLE_CMD="$GRADLE_HOME_LOCAL/bin/gradle"
  else
    command -v gradle >/dev/null 2>&1 || fail "Gradle Wrapper وجود ندارد و Gradle نصب‌شده هم پیدا نشد."
    GRADLE_CMD="gradle"
    printf '[WARNING] نسخه AGP شناسایی نشد؛ سازگاری Gradle نصب‌شده تضمین نمی‌شود.\n' >&2
  fi
fi

COMPILE_SDK="$(grep -RhoE 'compileSdk(Version)?[[:space:]]*(=[[:space:]]*)?[0-9]+' . --include='*.gradle' --include='*.gradle.kts' 2>/dev/null | grep -oE '[0-9]+' | tail -n 1 || true)"
if [[ -n "$COMPILE_SDK" && -x "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" ]]; then
  "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" --sdk_root="$ANDROID_HOME" "platforms;android-$COMPILE_SDK"
fi

printf '\n[PARHAM APK BUILDER] شروع ساخت نسخه Debug...\n'
printf '[INFO] پروژه: %s\n' "$PROJECT_DIR"
printf '[INFO] Gradle: %s\n\n' "$GRADLE_CMD"

"$GRADLE_CMD" --no-daemon --stacktrace assembleDebug

APK="$(find "$PROJECT_DIR" -type f -path '*/build/outputs/apk/*/debug/*.apk' -print | head -n 1)"
[[ -n "$APK" ]] || fail "Gradle موفق شد اما فایل APK در مسیر معمول پیدا نشد."

OUT="$HOME/storage/downloads"
mkdir -p "$OUT"
DEST="$OUT/$(basename "$APK")"
cp -f "$APK" "$DEST"

printf '\n[SUCCESS] ساخت APK تمام شد.\n'
printf 'فایل خروجی: %s\n' "$DEST"
