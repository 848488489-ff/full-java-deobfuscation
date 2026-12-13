package com.fulljdeobf.gui

import java.util.Locale

/** GUI language mode, matching the CLI's {@code --lang} convention. */
enum class GuiLang { AUTO, ZH, EN }

/**
 * Bilingual (English / Chinese) message catalog for the Compose GUI.
 * Mirrors the keys of the Java {@code com.fulljdeobf.i18n.Lang} so CLI and GUI
 * stay consistent; AUTO resolves against the system default locale.
 */
object GuiText {

    private val MSG: Map<String, Array<String>> = mapOf(
        "app.title" to arrayOf("Full Java Deobfuscation", "全 Java 反混淆"),
        "gui.title" to arrayOf("Full Java Deobfuscation", "全 Java 反混淆"),
        "gui.input" to arrayOf("Input (jar/dir/class):", "输入（jar/目录/类）："),
        "gui.output" to arrayOf("Output:", "输出："),
        "gui.lang" to arrayOf("Language:", "语言："),
        "gui.go" to arrayOf("Deobfuscate", "反混淆"),
        "gui.sourcefile" to arrayOf("Restore class names from SourceFile", "从 SourceFile 还原类名"),
        "gui.dynamic" to arrayOf("Capture statics dynamically (risky: runs target)", "动态捕获静态值（有风险：运行目标）"),
        "gui.choose" to arrayOf("Browse…", "浏览…"),
        "gui.progress" to arrayOf("working…", "处理中…"),
        "parsed" to arrayOf("parsed ", "已解析 "),
        "classes" to arrayOf(" classes", " 个类"),
        "string.rewrites" to arrayOf("string/constant rewrites: ", "字符串/常量重写："),
        "sourcefile.applied" to arrayOf("source-file attributes applied: ", "源文件属性已应用："),
        "classes.renamed" to arrayOf("classes renamed from SourceFile: ", "由 SourceFile 还原的类名："),
        "output.jar" to arrayOf("output: ", "输出："),
        "done" to arrayOf("done", "完成"),
        "unsupported.input" to arrayOf("unsupported input (expected .jar or directory): ",
                "不支持的输入（应为 .jar 或目录）："),
        "menu.about" to arrayOf("About", "关于"),
        "about.close" to arrayOf("Close", "关闭"),
        "error.paths" to arrayOf("Please choose both input and output.", "请同时选择输入与输出。"),
        "error.open" to arrayOf("Error", "错误"),
    )

    /** Resolve a key for the given language. Unknown keys return the key. */
    fun tr(lang: GuiLang, key: String): String {
        val p = MSG[key] ?: return key
        return if (isZh(lang)) p[1] else p[0]
    }

    fun isZh(lang: GuiLang): Boolean = when (lang) {
        GuiLang.ZH -> true
        GuiLang.EN -> false
        GuiLang.AUTO -> Locale.getDefault().language.lowercase().startsWith("zh")
    }

    /** Human-readable selector label. */
    fun nativeName(lang: GuiLang): String = when (lang) {
        GuiLang.AUTO -> "Auto (system)"
        GuiLang.ZH -> "中文"
        GuiLang.EN -> "English"
    }
}
