package ir.parham.apkbuilder

import android.app.Activity
import android.content.Intent
import android.content.ContentValues
import android.os.Build
import android.provider.MediaStore
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.FileInputStream
import java.util.Locale
import java.util.zip.ZipInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class MainActivity : Activity() {
    private lateinit var report: TextView
    private lateinit var chooseButton: Button
    private lateinit var buildButton: Button
    private var importedProjectReady = false
    private val requestZip = 4102

    private val maxExpandedBytes = 250L * 1024L * 1024L
    private val maxSingleFileBytes = 50L * 1024L * 1024L
    private val maxEntries = 10_000

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 28, 24, 24)
            setBackgroundColor(0xFFF4F6FA.toInt())
        }

        val title = TextView(this).apply {
            text = "PARHAM APK BUILDER"
            textSize = 25f
            setTextColor(0xFF17233B.toInt())
            gravity = Gravity.CENTER
        }

        val subtitle = TextView(this).apply {
            text = "نسخه 0.5.0 | کامپایل آزمایشی محلی پروژه"
            textSize = 15f
            setTextColor(0xFF52627A.toInt())
            gravity = Gravity.CENTER
            setPadding(0, 10, 0, 20)
        }

        chooseButton = Button(this).apply {
            text = "انتخاب فایل ZIP سورس"
            setOnClickListener {
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "application/zip"
                }
                startActivityForResult(intent, requestZip)
            }
        }

        buildButton = Button(this).apply {
            text = "شروع کامپایل واقعی محلی (آزمایشی)"
            isEnabled = false
            setOnClickListener { exportAndStartLocalBuild() }
        }

        report = TextView(this).apply {
            textSize = 15f
            setTextColor(0xFF263247.toInt())
            text = "برای شروع، فایل ZIP پروژه اندروید را انتخاب کن.\n\nدر این نسخه، ZIP به‌صورت آفلاین بررسی و در فضای خصوصی برنامه استخراج می‌شود تا برای مرحله بعد آماده باشد."
            setPadding(4, 20, 4, 12)
        }

        root.addView(title, LinearLayout.LayoutParams(-1, -2))
        root.addView(subtitle, LinearLayout.LayoutParams(-1, -2))
        root.addView(chooseButton, LinearLayout.LayoutParams(-1, -2))
        root.addView(buildButton, LinearLayout.LayoutParams(-1, -2))
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(report)
        }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
    }

    @Deprecated("Deprecated by Android, retained for compatibility with the minimum SDK")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == requestZip && resultCode == RESULT_OK) {
            data?.data?.let { inspectAndPrepare(it) }
        }
    }

    private fun inspectAndPrepare(uri: Uri) {
        chooseButton.isEnabled = false
        report.text = "در حال بررسی و آماده‌سازی ZIP...\nلطفاً برنامه را نبند."
        Thread {
            try {
                val temporaryDirectory = File(filesDir, "project-import.tmp")
                val finalDirectory = File(filesDir, "imported-project")
                temporaryDirectory.deleteRecursively()
                if (!temporaryDirectory.mkdirs()) {
                    throw IllegalStateException("ساخت پوشه موقت برنامه ناموفق بود.")
                }

                val extracted = extractSafely(uri, temporaryDirectory)
                val rootPrefix = findProjectRoot(extracted.second)
                val projectFiles = extracted.second.mapNotNull { path ->
                    if (rootPrefix.isEmpty()) path else path.removePrefix(rootPrefix).takeIf { path.startsWith(rootPrefix) }
                }.filter { it.isNotBlank() }.toSet()

                val settings = projectFiles.any {
                    it == "settings.gradle" || it == "settings.gradle.kts"
                }
                val rootBuild = projectFiles.any {
                    it == "build.gradle" || it == "build.gradle.kts"
                }
                val wrapper = projectFiles.any { it == "gradlew" }
                val wrapperJar = projectFiles.any { it == "gradle/wrapper/gradle-wrapper.jar" }
                val wrapperProperties = projectFiles.firstOrNull {
                    it == "gradle/wrapper/gradle-wrapper.properties"
                }
                val manifest = projectFiles.any { it.endsWith("src/main/AndroidManifest.xml") }
                val appBuild = projectFiles.firstOrNull {
                    it == "app/build.gradle" || it == "app/build.gradle.kts"
                }
                val kotlinCount = projectFiles.count { it.endsWith(".kt") }
                val javaCount = projectFiles.count { it.endsWith(".java") }
                val xmlCount = projectFiles.count { it.endsWith(".xml") }
                val moduleBuildFiles = projectFiles.count {
                    (it.endsWith("/build.gradle") || it.endsWith("/build.gradle.kts")) &&
                        it != "build.gradle" && it != "build.gradle.kts"
                }

                val wrapperVersion = wrapperProperties?.let { relative ->
                    val file = File(temporaryDirectory, rootPrefix + relative)
                    Regex("gradle-([0-9]+(?:\\.[0-9]+)+)-").find(file.readText())?.groupValues?.getOrNull(1)
                }

                val appConfig = appBuild?.let { relative ->
                    val file = File(temporaryDirectory, rootPrefix + relative)
                    if (file.length() <= 2L * 1024L * 1024L) file.readText() else ""
                }.orEmpty()

                val gradleScripts = projectFiles.filter {
                    it.endsWith(".gradle") || it.endsWith(".gradle.kts")
                }
                val gradleText = gradleScripts.mapNotNull { relative ->
                    val file = File(temporaryDirectory, rootPrefix + relative)
                    if (file.isFile && file.length() <= 2L * 1024L * 1024L) file.readText() else null
                }.joinToString("\n")
                val repositories = listOf("google()", "mavenCentral()", "mavenLocal()", "maven {").count { gradleText.contains(it) }
                val javaTarget = Regex("""(?:jvmTarget\s*=\s*["\x27]?([0-9.]+)|VERSION_([0-9]+))""").find(gradleText)?.let { it.groupValues[1].ifBlank { it.groupValues[2] } }
                val buildTypes = Regex("""buildTypes\s*\{""").findAll(gradleText).count()
                val productFlavors = Regex("""productFlavors\s*\{""").findAll(gradleText).count()
                val signingConfigured = gradleText.contains("signingConfig")
                val hasNdk = gradleText.contains("ndkVersion") || projectFiles.any { it.endsWith("CMakeLists.txt") || it.endsWith("Android.mk") }
                val settingsPath = projectFiles.firstOrNull {
                    it == "settings.gradle" || it == "settings.gradle.kts"
                }
                val settingsText = settingsPath?.let {
                    val file = File(temporaryDirectory, rootPrefix + it)
                    if (file.length() <= 2L * 1024L * 1024L) file.readText() else ""
                }.orEmpty()
                val rootBuildPath = projectFiles.firstOrNull {
                    it == "build.gradle" || it == "build.gradle.kts"
                }
                val rootBuildText = rootBuildPath?.let {
                    val file = File(temporaryDirectory, rootPrefix + it)
                    if (file.length() <= 2L * 1024L * 1024L) file.readText() else ""
                }.orEmpty()



                val compileSdk = Regex("""compileSdk(?:Version)?\s*(?:=\s*)?([0-9]+)""")
                    .find(appConfig)?.groupValues?.getOrNull(1)
                val minSdk = Regex("""minSdk(?:Version)?\s*(?:=\s*)?([0-9]+)""")
                    .find(appConfig)?.groupValues?.getOrNull(1)
                val namespace = Regex("""namespace\s*=\s*["']([^"']+)["']""")
                    .find(appConfig)?.groupValues?.getOrNull(1)
                val applicationId = Regex("""applicationId\s*=\s*["']([^"']+)["']""")
                    .find(appConfig)?.groupValues?.getOrNull(1)

                val includedModules = Regex("""include\s*\(?([^\n]+)""")
                    .findAll(settingsText)
                    .flatMap { match ->
                        Regex("""["'](:[^"']+)["']""").findAll(match.value)
                    }
                    .map { it.groupValues[1] }
                    .distinct()
                    .toList()
                val dependencyCount = Regex("""(?:implementation|api|compileOnly|runtimeOnly|kapt|ksp)\s*\(""")
                    .findAll(gradleText).count() +
                    Regex("""(?:implementation|api|compileOnly|runtimeOnly|kapt|ksp)\s+["']""")
                        .findAll(gradleText).count()
                val pluginIds = Regex("""id\s*\(\s*["']([^"']+)["']\s*\)|id\s+["']([^"']+)["']""")
                    .findAll(gradleText)
                    .mapNotNull { it.groupValues.drop(1).firstOrNull { value -> value.isNotBlank() } }
                    .distinct()
                    .toList()
                val agpVersion = Regex("""com\.android\.application["']?\s*\)?\s*version\s*["']([^"']+)["']""")
                    .find(rootBuildText)?.groupValues?.getOrNull(1)
                    ?: Regex("""com\.android\.tools\.build:gradle:([^"'\s]+)""")
                        .find(gradleText)?.groupValues?.getOrNull(1)
                val kotlinPluginVersion = Regex("""org\.jetbrains\.kotlin\.android["']?\s*\)?\s*version\s*["']([^"']+)["']""")
                    .find(rootBuildText)?.groupValues?.getOrNull(1)
                    ?: Regex("""kotlin\s*\(\s*["']android["']\s*\)\s*version\s*["']([^"']+)["']""")
                        .find(rootBuildText)?.groupValues?.getOrNull(1)
                val composeEnabled = Regex("""buildFeatures\s*\{[^}]*compose\s*=\s*true""", RegexOption.DOT_MATCHES_ALL)
                    .containsMatchIn(appConfig) || gradleText.contains("androidx.compose")
                val versionCatalog = projectFiles.contains("gradle/libs.versions.toml")
                val localProperties = projectFiles.contains("local.properties")
                val hasResources = projectFiles.any { it.startsWith("app/src/main/res/") }
                val hasAssets = projectFiles.any { it.startsWith("app/src/main/assets/") }
                val hasTests = projectFiles.any {
                    it.contains("/src/test/") || it.contains("/src/androidTest/")
                }
                val hasNativeCode = projectFiles.any {
                    it.endsWith(".cpp") || it.endsWith(".c") || it.endsWith(".h")
                }
                val isFlutter = projectFiles.contains("pubspec.yaml")
                val isReactNative = projectFiles.contains("package.json") &&
                    projectFiles.any { it.endsWith(".tsx") || it.endsWith(".jsx") }
                val rootProjectName = Regex("""rootProject\.name\s*=\s*["']([^"']+)["']""")
                    .find(settingsText)?.groupValues?.getOrNull(1)
                val gradleDistribution = wrapperProperties?.let { relative ->
                    val file = File(temporaryDirectory, rootPrefix + relative)
                    if (file.length() <= 64L * 1024L) {
                        Regex("""distributionUrl=.*gradle-([0-9]+(?:\.[0-9]+)+)-""")
                            .find(file.readText())?.groupValues?.getOrNull(1)
                    } else null
                }
                val findings = mutableListOf<String>()
                if (!wrapper) findings.add("Gradle Wrapper وجود ندارد؛ اجرای قابل‌تکرار ساخت دشوارتر می‌شود.")
                if (wrapper && !wrapperJar) findings.add("اسکریپت gradlew هست اما gradle-wrapper.jar پیدا نشد.")
                if (wrapperProperties == null) findings.add("gradle-wrapper.properties پیدا نشد.")
                if (!rootBuild) findings.add("فایل build.gradle ریشه پیدا نشد؛ ساختار پروژه را بررسی کن.")
                if (appBuild == null) findings.add("ماژول app با نام استاندارد پیدا نشد.")
                if (!manifest) findings.add("AndroidManifest در مسیر استاندارد src/main پیدا نشد.")
                if (compileSdk == null) findings.add("compileSdk از فایل تنظیمات app خوانده نشد.")
                if (pluginIds.isEmpty()) findings.add("شناسه افزونه‌های Gradle از فایل‌ها استخراج نشد.")
                if (isFlutter) findings.add("این پروژه نشانه‌های Flutter دارد؛ موتور فعلی برای آن آماده نیست.")
                if (isReactNative) findings.add("این پروژه نشانه‌های React Native دارد؛ موتور فعلی برای آن آماده نیست.")
                if (hasNativeCode) findings.add("کد C/C++ دیده شد؛ برای ساخت آن معمولاً Android NDK لازم است.")
                if (localProperties) findings.add("local.properties وجود دارد؛ مقدارهای آن عمداً در گزارش نمایش داده نمی‌شوند.")
                if (repositories == 0) findings.add("مخزن وابستگی استانداردی مثل google() یا mavenCentral() شناسایی نشد.")
                if (hasNdk) findings.add("پروژه احتمالاً به Android NDK یا ابزارهای CMake نیاز دارد.")
                if (signingConfigured) findings.add("تنظیم امضای سفارشی شناسایی شد؛ مقادیر حساس در گزارش نمایش داده نمی‌شوند.")

                if (finalDirectory.exists() && !finalDirectory.deleteRecursively()) {
                    throw IllegalStateException("پاک‌سازی پروژه قبلی ناموفق بود.")
                }
                if (!temporaryDirectory.renameTo(finalDirectory)) {
                    throw IllegalStateException("انتقال پروژه استخراج‌شده به پوشه نهایی ناموفق بود.")
                }

                val ready = settings && manifest && appBuild != null
                val resultText = buildString {
                    appendLine("گزارش آماده‌سازی نسخه 0.5.0")
                    appendLine("==============================")
                    appendLine("تعداد فایل‌ها: ${extracted.first}")
                    appendLine("حجم داده بازشده: ${formatBytes(extracted.third)}")
                    appendLine("فایل‌های Kotlin: ${kotlinCount}")
                    appendLine("فایل‌های Java: ${javaCount}")
                    appendLine("فایل‌های XML: ${xmlCount}")
                    appendLine("ماژول‌های دارای فایل Gradle: ${moduleBuildFiles}")
                    appendLine()
                    appendLine("تشخیص ساختار پروژه")
                    appendLine(if (settings) "✓ فایل تنظیمات Gradle پیدا شد" else "✗ فایل settings.gradle پیدا نشد")
                    appendLine(if (rootBuild) "✓ فایل build.gradle ریشه پیدا شد" else "• فایل build.gradle ریشه پیدا نشد")
                    appendLine(if (wrapper) "✓ اسکریپت Gradle Wrapper پیدا شد" else "• اسکریپت gradlew پیدا نشد")
                    appendLine(if (wrapperJar) "✓ فایل Gradle Wrapper JAR پیدا شد" else "• فایل gradle-wrapper.jar پیدا نشد")
                    appendLine(if (manifest) "✓ AndroidManifest.xml پیدا شد" else "✗ AndroidManifest.xml پیدا نشد")
                    appendLine(if (appBuild != null) "✓ تنظیمات ماژول app پیدا شد" else "✗ تنظیمات ماژول app پیدا نشد")
                    appendLine()
                    appendLine("اطلاعات قابل استخراج")
                    appendLine("نسخه Gradle Wrapper: ${wrapperVersion ?: "مشخص نیست"}")
                    appendLine("compileSdk: ${compileSdk ?: "مشخص نیست"}")
                    appendLine("minSdk: ${minSdk ?: "مشخص نیست"}")
                    appendLine("namespace: ${namespace ?: "مشخص نیست"}")
                    appendLine("applicationId: ${applicationId ?: "مشخص نیست"}")
                    appendLine("نام پروژه: " + (rootProjectName ?: "مشخص نیست"))
                    appendLine("نسخه Android Gradle Plugin: " + (agpVersion ?: "مشخص نیست"))
                    appendLine("نسخه Kotlin Plugin: " + (kotlinPluginVersion ?: "مشخص نیست"))
                    appendLine("ماژول‌های معرفی‌شده در settings: " + (includedModules.joinToString().ifBlank { "قابل تشخیص نیست" }))
                    appendLine("تعداد وابستگی‌های اعلام‌شده: " + dependencyCount)
                    appendLine("افزونه‌های شناسایی‌شده: " + (pluginIds.joinToString().ifBlank { "مشخص نیست" }))
                    appendLine("Compose: " + if (composeEnabled) "احتمالاً فعال است" else "نشانه‌ای پیدا نشد")
                    appendLine("Version Catalog: " + if (versionCatalog) "وجود دارد" else "وجود ندارد")
                    appendLine("پوشه منابع res: " + if (hasResources) "وجود دارد" else "پیدا نشد")
                    appendLine("پوشه assets: " + if (hasAssets) "وجود دارد" else "پیدا نشد")
                    appendLine("فایل‌های تست: " + if (hasTests) "وجود دارد" else "پیدا نشد")
                    appendLine("کد بومی C/C++: " + if (hasNativeCode) "وجود دارد" else "پیدا نشد")
                    appendLine("نسخه Gradle از distributionUrl: " + (gradleDistribution ?: "مشخص نیست"))
                    appendLine("مخازن وابستگی شناسایی‌شده: " + repositories)
                    appendLine("هدف Java/JVM قابل استخراج: " + (javaTarget ?: "مشخص نیست"))
                    appendLine("بلوک‌های buildTypes: " + buildTypes)
                    appendLine("بلوک‌های productFlavors: " + productFlavors)
                    appendLine("تنظیم امضای سفارشی: " + if (signingConfigured) "شناسایی شد؛ جزئیات پنهان است" else "شناسایی نشد")
                    appendLine("نیاز احتمالی به NDK/CMake: " + if (hasNdk) "بله" else "نشانه‌ای پیدا نشد")
                    appendLine("فایل‌های اسکریپت Gradle بررسی‌شده: " + gradleScripts.size)
                    appendLine()
                    appendLine(if (ready) "✓ ساختار پایه پروژه Android Gradle شناسایی شد."
                    else "⚠ بعضی فایل‌های ضروری پروژه استاندارد پیدا نشدند.")
                    appendLine()
                    appendLine("آماده‌سازی محلی")
                    appendLine("✓ فایل‌ها در فضای خصوصی برنامه استخراج و ذخیره شدند.")
                    appendLine("مسیر داخلی: files/imported-project")
                    appendLine("فایل ZIP به هیچ سروری ارسال نشد.")
                    appendLine()
                    appendLine("وضعیت کامپایل")
                    appendLine("موتور کامپایل درون APK تعبیه نشده است؛ نسخه 0.5.0 می‌تواند پروژه را به موتور محلی Termux بسپارد.")
                    appendLine("نتیجه: با نصب و تنظیم Termux می‌توان دکمه کامپایل محلی را اجرا کرد؛ بدون موتور Termux کامپایل انجام نمی‌شود.")
                    appendLine("بررسی‌های بالا تحلیل ایستا هستند و جای اجرای واقعی Gradle را نمی‌گیرند.")
                    appendLine()
                    appendLine("هشدارها و موارد قابل بررسی")
                    if (findings.isEmpty()) appendLine("هشدار واضحی از بررسی ایستا پیدا نشد.")
                    else findings.forEachIndexed { index, finding ->
                        appendLine((index + 1).toString() + ". " + finding)
                    }
                    appendLine()
                    appendLine("نسخه 0.5.0 مسیر آزمایشی اجرای assembleDebug از طریق Termux را اضافه می‌کند؛ نتیجه واقعی به سازگاری پروژه و گوشی بستگی دارد.")
                }

                runOnUiThread {
                    report.text = resultText
                    importedProjectReady = true
                    buildButton.isEnabled = true
                    chooseButton.isEnabled = true
                }
            } catch (e: Exception) {
                File(filesDir, "project-import.tmp").deleteRecursively()
                runOnUiThread {
                    report.text = "بررسی یا استخراج ناموفق بود:\n${e.message ?: "خطای ناشناخته"}\n\nفایل قبلی برنامه حفظ می‌شود."
                    chooseButton.isEnabled = true
                }
            }
        }.start()
    }

    private fun exportAndStartLocalBuild() {
        if (!importedProjectReady) { report.text = "ابتدا فایل ZIP پروژه را انتخاب و بررسی کن."; return }
        if (Build.VERSION.SDK_INT < 29) { report.text = "این مسیر آزمایشی فعلاً به Android 10 یا جدیدتر نیاز دارد."; return }
        if (checkSelfPermission("com.termux.permission.RUN_COMMAND") != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf("com.termux.permission.RUN_COMMAND"), 4103)
            report.text = "مجوز اجرای فرمان برای PARHAM APK BUILDER را تأیید کن؛ سپس دوباره دکمه کامپایل را بزن."
            return
        }
        try { packageManager.getPackageInfo("com.termux", 0) } catch (_: Exception) {
            report.text = "برای موتور کامپایل محلی، ابتدا برنامه Termux را نصب کن. سورس روی گوشی می‌ماند و به سرور ارسال نمی‌شود."; return
        }
        buildButton.isEnabled = false
        report.text = "در حال آماده‌سازی بسته پروژه برای موتور محلی..."
        Thread {
            var outputUri: Uri? = null
            try {
                val projectRoot = File(filesDir, "imported-project")
                if (!projectRoot.isDirectory) throw IllegalStateException("پروژه استخراج‌شده پیدا نشد.")
                val fileName = "PARHAM-APK-BUILDER-input-" + System.currentTimeMillis() + ".zip"
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                    put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/PARHAM-APK-BUILDER")
                }
                outputUri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("ساخت فایل ZIP در پوشه Downloads ناموفق بود.")
                contentResolver.openOutputStream(outputUri!!).use { raw ->
                    requireNotNull(raw) { "امکان نوشتن فایل ZIP وجود ندارد." }
                    ZipOutputStream(raw).use { zip ->
                        projectRoot.walkTopDown().filter { it.isFile }.forEach { file ->
                            val relative = file.relativeTo(projectRoot).invariantSeparatorsPath
                            zip.putNextEntry(ZipEntry(relative))
                            FileInputStream(file).use { input -> input.copyTo(zip) }
                            zip.closeEntry()
                        }
                    }
                }
                val command = """
                    set -Eeuo pipefail
                    if [ ! -d "${'/storage/downloads" ]; then termux-setup-storage; fi
                    mkdir -p "$HOME/storage/downloads"
                    LOG="$HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "${'" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads" ]; then termux-setup-storage; fi
                    mkdir -p "${'/storage/downloads"
                    LOG="$HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads" ]; then termux-setup-storage; fi
                    mkdir -p "${'/storage/downloads"
                    LOG="$HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads" ]; then termux-setup-storage; fi
                    mkdir -p "${'/storage/downloads"
                    LOG="$HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads" ]; then termux-setup-storage; fi
                    mkdir -p "${'/storage/downloads"
                    LOG="$HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "${'" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads" ]; then termux-setup-storage; fi
                    mkdir -p "${'/storage/downloads"
                    LOG="$HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads" ]; then termux-setup-storage; fi
                    mkdir -p "${'/storage/downloads"
                    LOG="$HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "${'" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads" ]; then termux-setup-storage; fi
                    mkdir -p "${'/storage/downloads"
                    LOG="$HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads" ]; then termux-setup-storage; fi
                    mkdir -p "${'/storage/downloads"
                    LOG="$HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "${'" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads" ]; then termux-setup-storage; fi
                    mkdir -p "${'/storage/downloads"
                    LOG="$HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads" ]; then termux-setup-storage; fi
                    mkdir -p "${'/storage/downloads"
                    LOG="$HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "${'" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads" ]; then termux-setup-storage; fi
                    mkdir -p "${'/storage/downloads"
                    LOG="$HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads" ]; then termux-setup-storage; fi
                    mkdir -p "${'/storage/downloads"
                    LOG="$HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads" ]; then termux-setup-storage; fi
                    mkdir -p "${'/storage/downloads"
                    LOG="$HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "${'" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads" ]; then termux-setup-storage; fi
                    mkdir -p "${'/storage/downloads"
                    LOG="$HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "${'" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads" ]; then termux-setup-storage; fi
                    mkdir -p "${'/storage/downloads"
                    LOG="$HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "${'" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads" ]; then termux-setup-storage; fi
                    mkdir -p "${'/storage/downloads"
                    LOG="$HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads" ]; then termux-setup-storage; fi
                    mkdir -p "${'/storage/downloads"
                    LOG="$HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "${'" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "${'" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "${'" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "${'" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "${'" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "${'" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads"
                    LOG="${'/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "${'" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "${'" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "${'" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "$LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "${'" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "$HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER-build.log"
                    exec > "${'" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "${'" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "$code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}code" >> "$LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG" 2>&1
                    trap 'code=$?; printf "\\nBUILD_EXIT_CODE=%s\\n" "${'" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}code" >> "${'"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
}LOG"' EXIT
                    pkg update -y
                    pkg install -y git unzip
                    if [ ! -d "${'/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "$HOME/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" ]; then
                      git clone https://github.com/parhammirmohammadi1390-cloud/PARHAM-APK-BUILDER.git "${'/PARHAM-APK-BUILDER"
                    else cd "$HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    else cd "${'/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "$HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER" && git pull --ff-only; fi
                    cd "${'/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "$HOME/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/PARHAM-APK-BUILDER"
                    bash termux-local/install.sh
                    source "${'/.parham-apk-builder-env"
                    rm -rf "$HOME/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/.parham-apk-builder-env"
                    rm -rf "${'/parham-apk-builder-input"
                    mkdir -p "$HOME/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    mkdir -p "${'/parham-apk-builder-input"
                    unzip -q "$HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    unzip -q "${'/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "$HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/storage/downloads/PARHAM-APK-BUILDER/$fileName" -d "${'/parham-apk-builder-input"
                    bash termux-local/build.sh "$HOME/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                    bash termux-local/build.sh "${'/parham-apk-builder-input"
}HOME/parham-apk-builder-input"
                """.trimIndent()
                val intent = Intent("com.termux.RUN_COMMAND").apply {
                    setClassName("com.termux", "com.termux.app.RunCommandService")
                    putExtra("com.termux.RUN_COMMAND_PATH", "/data/data/com.termux/files/usr/bin/bash")
                    putExtra("com.termux.RUN_COMMAND_ARGUMENTS", arrayOf("-lc", command))
                    putExtra("com.termux.RUN_COMMAND_WORKDIR", "/data/data/com.termux/files/home")
                    putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
                }
                runOnUiThread {
                    try {
                        startService(intent)
                        report.text = "فرمان کامپایل به Termux سپرده شد. نصب اولیه ابزارها ممکن است چندصد مگابایت دانلود داشته باشد. گزارش در Downloads/PARHAM-APK-BUILDER-build.log و APK موفق در Downloads قرار می‌گیرد. این مسیر آزمایشی است."
                    } catch (e: Exception) {
                        report.text = "بسته پروژه ذخیره شد، اما Termux اجازه اجرای فرمان را نداد. گزینه Allow external apps را در تنظیمات Termux فعال کن. جزئیات: " + (e.message ?: "خطای ناشناخته")
                        buildButton.isEnabled = true
                    }
                }
            } catch (e: Exception) {
                outputUri?.let { contentResolver.delete(it, null, null) }
                runOnUiThread {
                    report.text = "آماده‌سازی موتور محلی ناموفق بود: " + (e.message ?: "خطای ناشناخته")
                    buildButton.isEnabled = true
                }
            }
        }.start()
    }

    private fun extractSafely(uri: Uri, destination: File): Triple<Int, Set<String>, Long> {
        val rootCanonical = destination.canonicalFile
        val paths = linkedSetOf<String>()
        var count = 0
        var totalBytes = 0L

        contentResolver.openInputStream(uri).use { rawInput ->
            requireNotNull(rawInput) { "امکان خواندن فایل انتخاب‌شده وجود ندارد." }
            ZipInputStream(BufferedInputStream(rawInput)).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    count++
                    if (count > maxEntries) {
                        throw IllegalArgumentException("تعداد فایل‌های ZIP بیشتر از حد مجاز است.")
                    }

                    val normalized = entry.name.replace('\\', '/')
                    val parts = normalized.split('/')
                    if (normalized.startsWith("/") ||
                        Regex("^[A-Za-z]:").containsMatchIn(normalized) ||
                        parts.any { it == ".." || it == "." }) {
                        throw SecurityException("مسیر ناامن داخل ZIP شناسایی شد: $normalized")
                    }

                    val relative = normalized.trimEnd('/')
                    if (relative.isNotEmpty()) {
                        val output = File(destination, relative)
                        val canonical = output.canonicalFile
                        if (canonical.path != rootCanonical.path &&
                            !canonical.path.startsWith(rootCanonical.path + File.separator)) {
                            throw SecurityException("مسیر فایل از پوشه مقصد خارج می‌شود.")
                        }

                        if (entry.isDirectory) {
                            if (!canonical.exists() && !canonical.mkdirs()) {
                                throw IllegalStateException("ساخت پوشه ناموفق بود: $relative")
                            }
                        } else {
                            if (!paths.add(relative)) {
                                throw IllegalArgumentException("نام فایل تکراری داخل ZIP پیدا شد: $relative")
                            }
                            if (entry.size > maxSingleFileBytes) {
                                throw IllegalArgumentException("یک فایل ZIP از سقف ۵۰ مگابایت بزرگ‌تر است.")
                            }
                            canonical.parentFile?.let {
                                if (!it.exists() && !it.mkdirs()) {
                                    throw IllegalStateException("ساخت پوشه فایل ناموفق بود.")
                                }
                            }
                            FileOutputStream(canonical).use { outputStream ->
                                val buffer = ByteArray(8192)
                                var fileBytes = 0L
                                while (true) {
                                    val read = zip.read(buffer)
                                    if (read < 0) break
                                    fileBytes += read
                                    totalBytes += read
                                    if (fileBytes > maxSingleFileBytes || totalBytes > maxExpandedBytes) {
                                        throw IllegalArgumentException("حجم داده بازشده از محدودیت امنیتی عبور کرد.")
                                    }
                                    outputStream.write(buffer, 0, read)
                                }
                            }
                        }
                    }
                    zip.closeEntry()
                    entry = zip.nextEntry
                }
            }
        }
        return Triple(count, paths, totalBytes)
    }

    private fun findProjectRoot(paths: Set<String>): String {
        val settings = paths.filter {
            it.substringAfterLast('/') == "settings.gradle" ||
                it.substringAfterLast('/') == "settings.gradle.kts"
        }
        val selected = settings.minByOrNull { it.count { char -> char == '/' } } ?: return ""
        val parent = selected.substringBeforeLast('/', "")
        return if (parent.isEmpty()) "" else "$parent/"
    }

    private fun formatBytes(bytes: Long): String {
        return if (bytes < 1024L * 1024L) {
            "${bytes / 1024L} KB"
        } else {
            String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
        }
    }
}
