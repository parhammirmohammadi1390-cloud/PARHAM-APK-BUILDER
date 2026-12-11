# PARHAM APK BUILDER – Android Local (Termux)

این بخش برای ساخت APK **روی خود گوشی اندرویدی** طراحی شده و از سرور یا Docker استفاده نمی‌کند.

## وضعیت پشتیبانی

- دستگاه: Android با معماری ARM64 (aarch64) و Termux
- پروژه: اپلیکیشن Android استاندارد مبتنی بر Gradle که فایل `gradlew` دارد
- خروجی: APK نسخه Debug
- پروژه‌های دارای NDK/CMake، فایل‌های AIDL، Flutter، React Native، Cordova یا وابستگی‌های خاص ممکن است به تنظیمات اضافه نیاز داشته باشند و تضمین‌شده نیستند.
- ساخت پروژه‌های بزرگ روی گوشی کم‌حافظه ممکن است کند شود یا به‌علت کمبود RAM/فضا متوقف شود.

## 1) آماده‌سازی

1. Termux را از منبع رسمی پروژه نصب کن، نه نسخه قدیمی و ناسازگار فروشگاه Play.
2. Termux را باز کن و دسترسی حافظه را بده:
   `termux-setup-storage`
3. مخزن را دریافت کن:

```bash
pkg install git -y
git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git
cd PARHAM-APK-BUILDER
```

## 2) نصب ابزار ساخت

```bash
bash termux-local/install.sh
source "$HOME/.parham-apk-builder-env"
```

نصب اولیه چندصد مگابایت دانلود دارد و فضای بیشتری برای Gradle و پروژه‌ها لازم می‌شود. نصب‌کننده فقط روی ARM64 اجرا می‌شود.

## 3) آماده‌کردن سورس

فایل ZIP پروژه را در گوشی استخراج کن. پوشه اصلی باید فایل `gradlew` داشته باشد و معمولاً شامل `settings.gradle` یا `settings.gradle.kts` و پوشه `app` است.

اگر پروژه ZIP است، ابتدا آن را استخراج کن. فایل ZIP را مستقیماً به اسکریپت نده.

## 4) ساخت APK

مسیر پروژه را به اسکریپت بده:

```bash
source "$HOME/.parham-apk-builder-env"
bash ~/PARHAM-APK-BUILDER/termux-local/build.sh "/مسیر/پوشه/پروژه"
```

برای پروژه‌ای که در پوشه Download استخراج شده، مسیر معمولاً چیزی شبیه این است:

```bash
bash ~/PARHAM-APK-BUILDER/termux-local/build.sh "$HOME/storage/downloads/MyAndroidProject"
```

اگر ساخت موفق باشد، APK در پوشه Downloads گوشی کپی می‌شود.

## نکات مهم

- این ابزار یک سازنده عمومی برای «هر نوع سورس» نیست. فعلاً Gradle Android اولویت دارد.
- خروجی Debug است و برای انتشار عمومی، امضای Release و بررسی امنیتی جداگانه لازم است.
- بعضی ابزارهای رسمی Android SDK برای Linux فقط x86_64 هستند. نصب‌کننده ابزارهای بومی موجود در Termux را برای ابزارهای رایج جایگزین می‌کند؛ بااین‌حال همه پروژه‌ها روی همه گوشی‌ها قابل ساخت نیستند.
- نصب‌کننده از مخازن بسته‌های Termux و فایل رسمی Android command-line tools استفاده می‌کند. پیش از اجرا، محتوای اسکریپت را می‌توانی بخوانی.
- این نسخه هنوز روی دستگاه واقعی و طی ساخت چند پروژه مختلف آزمایش کامل نشده است. پس تا قبل از تست عملی، آن را نسخه آزمایشی بدان.

## عیب‌یابی

- `Permission denied`: اجرا کن `chmod +x gradlew` یا اسکریپت را با `bash` اجرا کن.
- `SDK location not found`: دوباره اجرا کن `source "$HOME/.parham-apk-builder-env"`.
- `AAPT2` یا ابزارهای بومی: مطمئن شو بسته‌های Termux نصب شده‌اند و مسیر `$PREFIX/bin` در PATH است.
- `OutOfMemoryError`: برنامه‌های پس‌زمینه را ببند و پروژه کوچک‌تری را امتحان کن.
