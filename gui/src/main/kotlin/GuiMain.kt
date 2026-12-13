package com.fulljdeobf.gui

import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import javax.swing.SwingUtilities

/**
 * Desktop entry point for the Compose GUI. The Java 8 deobfuscation core is
 * reused as-is; this module only adds the Compose desktop shell.
 */
fun main(args: Array<String>) {
    application {
        Window(
            onCloseRequest = ::exitApplication,
            title = "Full Java Deobfuscation",
        ) {
            GuiApp(DesktopPlatform())
        }
    }
}

/**
 * Desktop [Platform]: files are resolved to local paths and the pickers use the
 * native OS dialog (java.awt.FileDialog) rather than the Swing JFileChooser.
 */
class DesktopPlatform : Platform {

    override suspend fun pickInput(): String? = withContext(Dispatchers.IO) {
        pick("Open", FileDialog.LOAD, null)
    }

    override suspend fun pickOutput(suggested: String): String? = withContext(Dispatchers.IO) {
        pick("Save", FileDialog.SAVE, suggested)
    }

    private fun pick(title: String, mode: Int, suggested: String?): String? {
        var ref: String? = null
        SwingUtilities.invokeAndWait {
            val d = FileDialog(null as Frame?, title, mode)
            if (suggested != null) {
                d.file = suggested
            }
            d.isVisible = true
            val dir = d.directory
            val name = d.file
            if (name != null && dir != null) {
                ref = File(dir, name).absolutePath
            }
            d.dispose()
        }
        return ref
    }
}
