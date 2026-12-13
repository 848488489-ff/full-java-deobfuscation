package com.fulljdeobf.gui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.fullasm.classfile.ClassNode
import com.fullasm.classfile.ClassParser
import com.fulljdeobf.Deobfuscator
import com.fulljdeobf.io.Io
import com.fulljdeobf.transform.ClassRestorer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.util.LinkedHashMap

/** Desktop file pickers. Kept abstract so the UI is testable. */
interface Platform {
    /** Let the user pick an input file (jar / class / dir); null when cancelled. */
    suspend fun pickInput(): String?

    /** Let the user pick an output path; null when cancelled. */
    suspend fun pickOutput(suggested: String): String?
}

/**
 * Compose desktop front-end for the deobfuscator. Layout is a single column
 * (inputs, options, log, run button) so the log can never overlap the controls;
 * the log is a [LazyColumn] that takes the remaining space via [weight].
 */
@Composable
fun GuiApp(platform: Platform, initialInput: String = "") {
    MaterialTheme {
        var lang by remember { mutableStateOf(GuiLang.AUTO) }
        var aboutOpen by remember { mutableStateOf(false) }
        val input = remember { mutableStateOf(initialInput) }
        val output = remember { mutableStateOf("") }
        val sourcefile = remember { mutableStateOf(false) }
        val dynamic = remember { mutableStateOf(false) }
        val log = remember { mutableStateListOf<String>() }
        val running = remember { mutableStateOf(false) }
        val status = remember { mutableStateOf("") }
        val scope = rememberCoroutineScope()

        fun tr(key: String): String = GuiText.tr(lang, key)

        Scaffold(
            topBar = {
                Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                    Text(
                        tr("app.title"),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(tr("gui.lang"), style = MaterialTheme.typography.bodyMedium)
                        Spacer(Modifier.width(6.dp))
                        LangSelector(lang) { lang = it }
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = { aboutOpen = true }) { Text(tr("menu.about")) }
                    }
                }
            },
        ) { pad ->
            Column(Modifier.padding(pad).fillMaxSize()) {
                DeobfPanel(
                    tr = ::tr,
                    input = input,
                    output = output,
                    sourcefile = sourcefile,
                    dynamic = dynamic,
                    log = log,
                    running = running,
                    status = status,
                    scope = scope,
                    pickInput = { scope.launch { platform.pickInput()?.let { input.value = it } } },
                    pickOutput = { scope.launch { platform.pickOutput("deobfuscated.jar")?.let { output.value = it } } },
                )
                StatusBar(running.value, status.value)
            }
        }

        if (aboutOpen) {
            AboutDialog(tr = ::tr, onDismiss = { aboutOpen = false })
        }
    }
}

@Composable
private fun LangSelector(lang: GuiLang, onSelect: (GuiLang) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }) { Text(GuiText.nativeName(lang)) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            for (l in listOf(GuiLang.AUTO, GuiLang.ZH, GuiLang.EN)) {
                DropdownMenuItem(
                    text = { Text(GuiText.nativeName(l)) },
                    onClick = { onSelect(l); open = false },
                )
            }
        }
    }
}

@Composable
private fun DeobfPanel(
    tr: (String) -> String,
    input: androidx.compose.runtime.MutableState<String>,
    output: androidx.compose.runtime.MutableState<String>,
    sourcefile: androidx.compose.runtime.MutableState<Boolean>,
    dynamic: androidx.compose.runtime.MutableState<Boolean>,
    log: SnapshotStateList<String>,
    running: androidx.compose.runtime.MutableState<Boolean>,
    status: androidx.compose.runtime.MutableState<String>,
    scope: CoroutineScope,
    pickInput: () -> Unit,
    pickOutput: () -> Unit,
) {
    Column(Modifier.fillMaxSize().padding(12.dp)) {
        PathRow(tr("gui.input"), input, pickInput)
        Spacer(Modifier.height(4.dp))
        PathRow(tr("gui.output"), output, pickOutput)
        Spacer(Modifier.height(8.dp))
        CheckRow(tr("gui.sourcefile"), sourcefile.value) { sourcefile.value = it }
        CheckRow(tr("gui.dynamic"), dynamic.value) { dynamic.value = it }
        Spacer(Modifier.height(8.dp))
        LogArea(log, Modifier.weight(1f))
        Spacer(Modifier.height(8.dp))
        Button(
            onClick = {
                val inP = input.value.trim()
                val outP = output.value.trim()
                if (inP.isEmpty() || outP.isEmpty()) {
                    log.add(tr("error.paths"))
                    return@Button
                }
                scope.launch {
                    running.value = true
                    status.value = tr("gui.progress")
                    try {
                        log.add(tr("gui.progress"))
                        val lines = withContext(Dispatchers.IO) {
                            deobfuscate(inP, outP, sourcefile.value, dynamic.value, tr)
                        }
                        log.addAll(lines)
                        status.value = tr("done")
                    } catch (e: Exception) {
                        log.add(tr("error.open") + ": " + (e.message ?: e.toString()))
                        status.value = tr("error.open")
                    } finally {
                        running.value = false
                    }
                }
            },
            modifier = Modifier.fillMaxWidth(),
        ) { Text(tr("gui.go")) }
    }
}

@Composable
private fun StatusBar(busy: Boolean, status: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        LinearProgressIndicator(
            progress = { if (busy) 0.5f else 0f },
            modifier = Modifier.weight(1f),
        )
        Text(status, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun PathRow(
    label: String,
    value: androidx.compose.runtime.MutableState<String>,
    onBrowse: () -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.width(150.dp), style = MaterialTheme.typography.bodyMedium)
        OutlinedTextField(
            value = value.value,
            onValueChange = { value.value = it },
            modifier = Modifier.weight(1f),
            singleLine = true,
        )
        Spacer(Modifier.width(8.dp))
        OutlinedButton(onClick = onBrowse) { Text("…") }
    }
}

@Composable
private fun CheckRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = checked, onCheckedChange = { onChange(it) })
        Text(label)
    }
}

@Composable
private fun LogArea(log: SnapshotStateList<String>, modifier: Modifier = Modifier) {
    val state = rememberLazyListState()
    LaunchedEffect(log.size) {
        if (log.isNotEmpty()) state.animateScrollToItem(log.size - 1)
    }
    Box(modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        LazyColumn(state = state) {
            items(log.size) { i ->
                Text(
                    log[i],
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.padding(vertical = 1.dp),
                )
            }
        }
    }
}

@Composable
private fun AboutDialog(tr: (String) -> String, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("app.title")) },
        text = {
            Column {
                Text("v1.1", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "Static JVM-interpreter deobfuscator for obfuscator-scrambled bytecode.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    "https://github.com/848488489-ff/full-java-deobfuscation",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(tr("about.close")) }
        },
    )
}

/**
 * Run the full pipeline on the worker thread: read, deobfuscate, write.
 * Returns the human-readable log lines; Compose state is only touched on the
 * main thread after this returns.
 */
private fun deobfuscate(
    inputPath: String,
    outputPath: String,
    sourcefile: Boolean,
    dynamic: Boolean,
    tr: (String) -> String,
): List<String> {
    val classes = LinkedHashMap<String, ClassNode>()
    val resources = LinkedHashMap<String, ByteArray>()
    val inFile = File(inputPath)
    if (inFile.isDirectory) {
        Io.readDir(inFile, classes, resources)
    } else if (Io.isZip(inFile)) {
        Io.readJar(inFile, classes, resources)
    } else if (inputPath.lowercase().endsWith(".class")) {
        val b = Files.readAllBytes(inFile.toPath())
        classes[Io.mainClass(b)] = ClassParser.parse(b)
    } else {
        throw IllegalArgumentException(tr("unsupported.input") + inputPath)
    }

    val lines = ArrayList<String>()
    lines.add(tr("parsed") + classes.size + tr("classes"))

    val d = Deobfuscator(classes, sourcefile)
    if (dynamic && !inFile.isDirectory) {
        val dyn = com.fulljdeobf.dyn.DynamicDump.capture(inFile, 30000L)
        d.injectDynamic(dyn)
        lines.add(tr("dynamic.captured") + dyn.size)
    }
    d.run()
    lines.add(tr("string.rewrites") + d.stringRewrites)
    lines.add(tr("sourcefile.applied") + d.sourceFileApplied)
    if (sourcefile) {
        lines.add(tr("classes.renamed") + d.classesRenamed)
        val mf = resources["META-INF/MANIFEST.MF"]
        if (mf != null) {
            val nf = ClassRestorer.rewriteManifest(mf, d.nameMap)
            if (nf != null) {
                resources["META-INF/MANIFEST.MF"] = nf
            }
        }
    }

    val outFile = File(outputPath)
    if (inFile.isDirectory || outputPath.lowercase().endsWith(".class")) {
        Io.writeDir(outFile, classes)
    } else {
        Io.writeJar(outFile, classes, resources)
    }
    lines.add(tr("output.jar") + outFile.absolutePath)
    lines.add(tr("done"))
    return lines
}
