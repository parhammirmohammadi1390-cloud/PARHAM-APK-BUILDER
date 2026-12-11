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
import java.util.zip.ZipInputStream

class MainActivity : Activity() {
    private lateinit var report: TextView
    private val requestZip = 4102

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
            text = "تحلیل‌گر آفلاین پروژه‌های اندروید"
            textSize = 16f
            gravity = Gravity.CENTER
            setPadding(0, 10, 0, 22)
        }
        val choose = Button(this).apply {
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
            text = "برای شروع، فایل ZIP پروژه اندروید را انتخاب کن.\\n\\nاین نسخه ساختار پروژه را آفلاین بررسی می‌کند."
            setPadding(4, 20, 4, 12)
        }
        root.addView(title, LinearLayout.LayoutParams(-1, -2))
        root.addView(subtitle, LinearLayout.LayoutParams(-1, -2))
        root.addView(choose, LinearLayout.LayoutParams(-1, -2))
        val scroll = ScrollView(this).apply { addView(report) }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
    }

    @Deprecated("Deprecated by Android, retained for compatibility with the minimum SDK")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == requestZip && resultCode == RESULT_OK) {
            data?.data?.let { inspectZip(it) }
        }
    }

    private fun inspectZip(uri: Uri) {
        report.text = "در حال بررسی فایل..."
        Thread {
            try {
                val entries = mutableListOf<String>()
                var totalBytes = 0L
                var unsafe = false
                contentResolver.openInputStream(uri).use { input ->
                    requireNotNull(input) { "امکان خواندن فایل وجود ندارد." }
                    ZipInputStream(input).use { zip ->
                        var entry = zip.nextEntry
                        while (entry != null) {
                            val name = entry.name.replace('\\\\', '/')
                            if (name.startsWith("/") || name.split('/').any { it == ".." }) unsafe = true
                            if (!entry.isDirectory) {
                                entries.add(name)
                                val buffer = ByteArray(8192)
                                while (true) {
                                    val count = zip.read(buffer)
                                    if (count < 0) break
                                    totalBytes += count
                                    if (totalBytes > 250L * 1024 * 1024) {
                                        throw IllegalArgumentException("حجم داده بازشده بیش از ۲۵۰ مگابایت است.")
                                    }
                                }
                            }
                            zip.closeEntry()
                            entry = zip.nextEntry
                        }
                    }
                }

                val names = entries.toSet()
                val settings = names.any { it.substringAfterLast('/') == "settings.gradle" || it.substringAfterLast('/') == "settings.gradle.kts" }
                val wrapper = names.any { it.substringAfterLast('/') == "gradlew" }
                val manifest = names.any { it.endsWith("src/main/AndroidManifest.xml") }
                val appGradle = names.any { it.endsWith("app/build.gradle") || it.endsWith("app/build.gradle.kts") }
                val kotlin = names.any { it.endsWith(".kt") }
                val java = names.any { it.endsWith(".java") }

                val result = buildString {
                    append("گزارش بررسی سورس\\n====================\\n")
                    append("تعداد فایل‌ها: ${entries.size}\\n")
                    append("حجم داده بازشده: ${totalBytes / 1024} KB\\n\\n")
                    if (unsafe) append("هشدار: مسیر ناامن داخل ZIP پیدا شد.\\n")
                    appendLine("نتیجه تشخیص:")
                    appendLine(if (settings) "✓ فایل تنظیمات Gradle پیدا شد" else "✗ فایل تنظیمات Gradle پیدا نشد")
                    appendLine(if (wrapper) "✓ Gradle Wrapper پیدا شد" else "✗ فایل gradlew پیدا نشد")
                    appendLine(if (manifest) "✓ AndroidManifest.xml پیدا شد" else "✗ AndroidManifest.xml پیدا نشد")
                    appendLine(if (appGradle) "✓ تنظیمات ماژول app پیدا شد" else "✗ تنظیمات ماژول app پیدا نشد")
                    appendLine(if (kotlin) "✓ فایل Kotlin پیدا شد" else "• فایل Kotlin پیدا نشد")
                    appendLine(if (java) "✓ فایل Java پیدا شد" else "• فایل Java پیدا نشد")
                    appendLine()
                    appendLine(if (settings && manifest && appGradle && !unsafe)
                        "این ZIP شبیه یک پروژه Android Gradle است."
                    else "ساختار ZIP برای یک پروژه استاندارد Android Gradle کامل به نظر نمی‌رسد.")
                    appendLine()
                    appendLine("وضعیت موتور کامپایل:")
                    append("کامپایل مستقیم روی گوشی هنوز پیاده‌سازی نشده است. این نسخه فقط تحلیل آفلاین انجام می‌دهد و APK جعلی تولید نمی‌کند.")
                }
                runOnUiThread { report.text = result }
            } catch (e: Exception) {
                runOnUiThread { report.text = "بررسی فایل ناموفق بود:\\n${e.message ?: "خطای ناشناخته"}" }
            }
        }.start()
    }
}
