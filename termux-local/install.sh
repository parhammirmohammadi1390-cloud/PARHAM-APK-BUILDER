#!/data/data/com.termux/files/usr/bin/bash
set -Eeuo pipefail

fail() { printf '\n[ERROR] %s\n' "$*" >&2; exit 1; }
info() { printf '\n[PARHAM APK BUILDER] %s\n' "$*"; }

[[ -n "${PREFIX:-}" && "$PREFIX" == /data/data/com.termux/files/usr ]] || fail "این نصب‌کننده باید داخل Termux اجرا شود."
[[ "$(uname -m)" == "aarch64" ]] || fail "فعلاً فقط گوشی‌های 64 بیتی ARM64 پشتیبانی می‌شوند. معماری فعلی: $(uname -m)"

info "به‌روزرسانی بسته‌های Termux"
pkg update -y
pkg upgrade -y
pkg install -y openjdk-17 gradle wget unzip aapt aapt2 zipalign apksigner

export JAVA_HOME="$PREFIX/lib/jvm/java-17"
export ANDROID_HOME="$HOME/android-sdk"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
mkdir -p "$ANDROID_HOME/cmdline-tools"

if [[ ! -x "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" ]]; then
  info "دریافت ابزارهای خط فرمان Android SDK"
  tmp="$(mktemp -d)"
  trap 'rm -rf "$tmp"' EXIT
  wget -q --show-progress "https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip" -O "$tmp/cmdline-tools.zip"
  unzip -q "$tmp/cmdline-tools.zip" -d "$tmp/unpacked"
  mkdir -p "$ANDROID_HOME/cmdline-tools/latest"
  cp -a "$tmp/unpacked/cmdline-tools/." "$ANDROID_HOME/cmdline-tools/latest/"
fi

export PATH="$JAVA_HOME/bin:$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$PATH"

info "پذیرفتن مجوزها و نصب پلتفرم Android 35"
yes | sdkmanager --sdk_root="$ANDROID_HOME" --licenses >/dev/null
sdkmanager --sdk_root="$ANDROID_HOME" "platform-tools" "platforms;android-35" "build-tools;35.0.0"

BT="$ANDROID_HOME/build-tools/35.0.0"
mkdir -p "$BT"

# Google distributes several Linux build-tools as x86_64 binaries.
# Replace the commonly used tools with Termux-native ARM64 packages.
for tool in aapt aapt2 zipalign apksigner aidl; do
  if command -v "$tool" >/dev/null 2>&1; then
    rm -f "$BT/$tool"
    ln -s "$(command -v "$tool")" "$BT/$tool"
  fi
done

mkdir -p "$HOME/.gradle"
touch "$HOME/.gradle/gradle.properties"
if ! grep -q '^android.aapt2FromMavenOverride=' "$HOME/.gradle/gradle.properties"; then
  printf '\nandroid.aapt2FromMavenOverride=%s/bin/aapt2\n' "$PREFIX" >> "$HOME/.gradle/gradle.properties"
fi

cat > "$HOME/.parham-apk-builder-env" <<EOF
export JAVA_HOME="$JAVA_HOME"
export ANDROID_HOME="$ANDROID_HOME"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$PATH"
EOF

info "نصب اولیه تمام شد."
printf '\nبرای فعال‌کردن محیط در نشست فعلی اجرا کن:\n'
printf 'source "$HOME/.parham-apk-builder-env"\n'
printf '\nبعد برای ساخت APK:\n'
printf 'bash ~/PARHAM-APK-BUILDER/termux-local/build.sh /مسیر/پروژه\n'
printf '\nتوجه: این ابزار آزمایشی است؛ پروژه‌های دارای NDK، Flutter، React Native یا ابزارهای بومی ناسازگار ممکن است ساخته نشوند.\n'
