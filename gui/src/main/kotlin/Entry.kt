package com.fulljdeobf

import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import com.fulljdeobf.gui.DesktopPlatform
import com.fulljdeobf.gui.GuiApp

/**
 * Merged entry point for the single fat jar: `--gui` launches the Compose
 * desktop UI (optionally with an initial input path), otherwise the CLI runs.
 * Keeping both in one jar means `java -jar full-java-deobfuscation-<v>.jar
 * --gui` opens the GUI directly.
 */
fun main(args: Array<String>) {
    val guiIdx = args.indexOf("--gui")
    if (guiIdx >= 0) {
        // Optional initial input path: `--gui [input]`
        val initial = args.getOrNull(guiIdx + 1)
            ?.takeIf { !it.startsWith("-") } ?: ""
        gui(initial)
    } else {
        com.fulljdeobf.Main.main(args)
    }
}

private fun gui(initialInput: String) {
    application {
        Window(
            onCloseRequest = ::exitApplication,
            title = "Full Java Deobfuscation",
        ) {
            GuiApp(DesktopPlatform(), initialInput)
        }
    }
}
