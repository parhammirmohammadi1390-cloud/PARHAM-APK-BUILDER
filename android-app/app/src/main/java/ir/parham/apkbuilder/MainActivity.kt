package ir.parham.apkbuilder

import android.app.Activity
import android.content.Intent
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
import java.util.Locale
import java.util.zip.ZipInputStream

class MainActivity : Activity() {
    private lateinit var report: TextView
    private lateinit var chooseButton: Button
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
            text = "نسخه 0.2.0 | تحلیل و آماده‌سازی آفلاین پروژه"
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

        report = TextView(this).apply {
            textSize = 15f
            setTextColor(0xFF263247.toInt())
            text = "برای شروع، فایل ZIP پروژه اندروید را انتخاب کن.\n\nدر این نسخه، ZIP به‌صورت آفلاین بررسی و در فضای خصوصی برنامه استخراج می‌شود تا برای مرحله بعد آماده باشد."
            setPadding(4, 20, 4, 12)
        }

        root.addView(title, LinearLayout.LayoutParams(-1, -2))
        root.addView(subtitle, LinearLayout.LayoutParams(-1, -2))
        root.addView(chooseButton, LinearLayout.LayoutParams(-1, -2))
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

                val compileSdk = Regex("""compileSdk(?:Version)?\s*(?:=\s*)?([0-9]+)""")
                    .find(appConfig)?.groupValues?.getOrNull(1)
                val minSdk = Regex("""minSdk(?:Version)?\s*(?:=\s*)?([0-9]+)""")
                    .find(appConfig)?.groupValues?.getOrNull(1)
                val namespace = Regex("""namespace\s*=\s*["']([^"']+)["']""")
                    .find(appConfig)?.groupValues?.getOrNull(1)
                val applicationId = Regex("""applicationId\s*=\s*["']([^"']+)["']""")
                    .find(appConfig)?.groupValues?.getOrNull(1)

                if (finalDirectory.exists() && !finalDirectory.deleteRecursively()) {
                    throw IllegalStateException("پاک‌سازی پروژه قبلی ناموفق بود.")
                }
                if (!temporaryDirectory.renameTo(finalDirectory)) {
                    throw IllegalStateException("انتقال پروژه استخراج‌شده به پوشه نهایی ناموفق بود.")
                }

                val ready = settings && manifest && appBuild != null
                val resultText = buildString {
                    appendLine("گزارش بررسی نسخه 0.2.0")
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
                    appendLine("موتور واقعی JDK + Gradle + Android SDK هنوز در این نسخه تعبیه نشده است؛ بنابراین APK تولید نشده است.")
                    appendLine("نسخه 0.2.0 پروژه را امن‌تر استخراج و برای پیاده‌سازی موتور ساخت آماده می‌کند.")
                }

                runOnUiThread {
                    report.text = resultText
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
