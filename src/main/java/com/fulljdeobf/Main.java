package com.fulljdeobf;

import com.fullasm.classfile.ClassNode;
import com.fullasm.classfile.ClassParser;
import com.fulljdeobf.i18n.Lang;
import com.fulljdeobf.io.Io;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Full Java Deobfuscation CLI entry point.
 *
 * <p>Reads a jar, a directory of {@code .class} files, or a single class file,
 * runs the deobfuscation pipeline, and writes the result (jar → jar, dir →
 * dir, class → class). Non-class resources of a jar are copied through
 * unchanged.
 */
public final class Main {

    private Main() {
    }

    public static void main(String[] args) throws Exception {
        // full-asm is no longer bundled: the runtime must supply it externally.
        // Check before any com.fullasm.* symbol is resolved so we can give a
        // precise "add it to your classpath" instruction instead of a
        // NoClassDefFoundError deep inside the pipeline.
        if (!com.fulljdeobf.asm.FullAsmSupport.available()) {
            String found = com.fulljdeobf.asm.FullAsmSupport.locate();
            System.err.println("full-asm is not on the classpath. This build does not bundle full-asm; it must be provided externally.");
            System.err.println("Update full-asm by replacing its jar — no rebuild of full-java-deobfuscation is needed.");
            if (found != null) {
                System.err.println("Found full-asm candidate: " + found);
            } else {
                System.err.println("No full-asm jar found. Put full-asm-*.jar next to this jar or set FULL_ASM_LIB.");
            }
            System.err.println("Run with: java -cp \"<full-asm.jar>" + java.io.File.pathSeparator
                    + "<this jar>\" com.fulljdeobf.Main " + String.join(" ", args));
            return;
        }
        String lang = null;
        String transform = null;
        boolean gui = false;
        boolean sourcefileClasses = false;
        boolean dynamic = false;
        String asmLib = null;
        List<String> libs = new ArrayList<String>();
        String input = null;
        String output = null;
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if (a.equals("--lang") && i + 1 < args.length) {
                lang = args[++i];
            } else if (a.equals("--transform") && i + 1 < args.length) {
                transform = args[++i];
            } else if (a.equals("--sourcefile-classes")) {
                sourcefileClasses = true;
            } else if (a.equals("--dynamic")) {
                dynamic = true;
            } else if (a.equals("--asm-lib") && i + 1 < args.length) {
                asmLib = args[++i];
            } else if (a.equals("--lib") && i + 1 < args.length) {
                libs.add(args[++i]);
            } else if (a.equals("--gui")) {
                gui = true;
            } else if (input == null) {
                input = a;
            } else if (output == null) {
                output = a;
            }
        }
        Lang L = Lang.detect(lang);

        if (gui) {
            System.out.println(L.t("opt.gui.jar"));
            return;
        }
        if (input == null) {
            System.out.println(L.t("app.title") + " " + version());
            System.out.println(L.t("usage"));
            System.out.println(L.t("opt.lang"));
            System.out.println(L.t("opt.gui"));
            System.out.println(L.t("opt.transform"));
            System.out.println(L.t("opt.sourcefile"));
            System.out.println(L.t("opt.dynamic"));
            System.out.println(L.t("opt.asm"));
            System.out.println(L.t("opt.lib"));
            return;
        }
        if (output == null) {
            System.out.println(L.t("no.input"));
            return;
        }

        // ---- read ----
        File in = new File(input);
        if (!in.exists()) {
            System.out.println(L.t("bad.input") + input);
            return;
        }
        Map<String, byte[]> resources = new LinkedHashMap<String, byte[]>();
        Map<String, ClassNode> classes = new LinkedHashMap<String, ClassNode>();
        int classCount = 0;
        if (in.isDirectory()) {
            System.out.println(L.t("input.dir") + in.getAbsolutePath());
            Io.readDir(in, classes, resources);
        } else if (Io.isZip(in)) {
            System.out.println(L.t("input.jar") + in.getAbsolutePath());
            Io.readJar(in, classes, resources);
        } else if (input.toLowerCase().endsWith(".class")) {
            System.out.println(L.t("input.class") + in.getAbsolutePath());
            byte[] b = Files.readAllBytes(in.toPath());
            classes.put(Io.mainClass(b), ClassParser.parse(b));
        } else {
            System.out.println(L.t("unsupported.input") + input);
            return;
        }
        classCount = classes.size();
        System.out.println(L.t("parsed") + classCount + L.t("classes"));

        // ---- load analysis dependencies (--lib) ----
        // Dependencies are parsed into a separate view: they are used only to
        // resolve methods/statics during interpretation (parent classes,
        // library helpers, etc.) and are NOT written back to the output.
        Map<String, ClassNode> libClasses = new LinkedHashMap<String, ClassNode>();
        for (String lib : libs) {
            File lf = new File(lib);
            if (!lf.exists()) {
                System.out.println(L.t("bad.input") + lib);
                return;
            }
            if (lf.isDirectory()) {
                Io.readDir(lf, libClasses, new LinkedHashMap<String, byte[]>());
                System.out.println(L.t("lib.dir") + lf.getAbsolutePath());
            } else if (Io.isZip(lf)) {
                Io.readJar(lf, libClasses, new LinkedHashMap<String, byte[]>());
                System.out.println(L.t("lib.jar") + lf.getAbsolutePath());
            } else if (lib.toLowerCase().endsWith(".class")) {
                byte[] b = Files.readAllBytes(lf.toPath());
                libClasses.put(Io.mainClass(b), ClassParser.parse(b));
                System.out.println(L.t("lib.class") + lf.getAbsolutePath());
            } else {
                System.out.println(L.t("unsupported.input") + lib);
                return;
            }
        }
        System.out.println(L.t("lib.loaded") + libClasses.size());

        // ---- deobfuscate ----
        Deobfuscator d = new Deobfuscator(classes, libClasses, sourcefileClasses);
        d.configureTransforms(transform);
        if (dynamic) {
            // Risky by design: runs the target's <clinit> in a subprocess to
            // capture real static values a static interpreter cannot reach.
            Map<String, com.fulljdeobf.vm.Value> dyn =
                    com.fulljdeobf.dyn.DynamicDump.capture(in, 30000L);
            d.injectDynamic(dyn);
            System.out.println(L.t("dynamic.captured") + dyn.size());
            // Reflection capture of invokedynamic constants: invokes the real
            // bootstrap and CallSite target for every site whose dynamic
            // arguments are constant, folding the exact runtime constant.
            d.captureIndy(in, 30000L);
            System.out.println(L.t("indy.captured") + d.capturedIndyCount());
        }
        d.run();
        System.out.println(L.t("string.rewrites") + d.stringRewrites);
        System.out.println(L.t("flow.rewrites") + d.flowRewrites);
        System.out.println(L.t("opaque.folded") + d.opaqueFolded);
        System.out.println(L.t("switch.folded") + d.switchFolded);
        System.out.println(L.t("dead.blocks") + d.deadBlocks);
        System.out.println(L.t("jumps.threaded") + d.jumpsThreaded);
        System.out.println(L.t("redundant.removed") + d.redundantRemoved);
        System.out.println(L.t("arith.rewrites") + d.arithRewrites);
        System.out.println(L.t("arith.folded") + d.arithConstFolded);
        System.out.println(L.t("arith.algebraic") + d.arithAlgebraic);
        if (d.indyFolded > 0) {
            System.out.println(L.t("indy.folded") + d.indyFolded);
            if (d.indyStrings > 0) {
                System.out.println(L.t("indy.strings") + d.indyStrings);
            }
            if (d.indyInts > 0) {
                System.out.println(L.t("indy.ints") + d.indyInts);
            }
            if (d.indyLongs > 0) {
                System.out.println(L.t("indy.longs") + d.indyLongs);
            }
            if (d.indyArrays > 0) {
                System.out.println(L.t("indy.arrays") + d.indyArrays);
            }
        }
        if (d.bootstrapResolved > 0) {
            System.out.println(L.t("indy.bootstrap") + d.bootstrapResolved);
        }
        System.out.println(L.t("classes.changed") + d.rewrittenClasses);
        System.out.println(L.t("sourcefile.applied") + d.sourceFileApplied);
        if (sourcefileClasses) {
            System.out.println(L.t("classes.renamed") + d.classesRenamed);
        }

        // ---- write ----
        if (sourcefileClasses && !d.nameMap.isEmpty()) {
            byte[] mf = resources.get("META-INF/MANIFEST.MF");
            if (mf != null) {
                byte[] nf = com.fulljdeobf.transform.ClassRestorer.rewriteManifest(mf, d.nameMap);
                if (nf != null) {
                    resources.put("META-INF/MANIFEST.MF", nf);
                }
            }
        }
        // Default to the real ASM write-back when the library is available
        // (located externally, not bundled); --asm-lib overrides the search.
        // Falls back silently to the bundled rewriter when ASM is absent.
        if (asmLib != null) {
            com.fulljdeobf.asm.AsmSupport.configure(asmLib);
        }
        com.fulljdeobf.asm.AsmWriter.Post post =
                com.fulljdeobf.asm.AsmSupport.available()
                        ? com.fulljdeobf.asm.AsmWriter.ASM : null;
        File out = new File(output);
        if (in.isDirectory() || output.endsWith(".class")) {
            Io.writeDir(out, classes, post);
        } else {
            Io.writeJar(out, classes, resources, post);
        }
        System.out.println(L.t("output.jar") + out.getAbsolutePath());
        System.out.println(L.t("done"));
    }

    public static String version() {
        String v = Main.class.getPackage().getImplementationVersion();
        return v != null ? v : "1.1";
    }
}
