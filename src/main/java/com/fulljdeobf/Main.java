package com.fulljdeobf;

import com.fullasm.classfile.ClassNode;
import com.fullasm.classfile.ClassParser;
import com.fullasm.classfile.ClassWriter;
import com.fulljdeobf.i18n.Lang;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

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
        String lang = null;
        String transform = null;
        boolean gui = false;
        String input = null;
        String output = null;
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if (a.equals("--lang") && i + 1 < args.length) {
                lang = args[++i];
            } else if (a.equals("--transform") && i + 1 < args.length) {
                transform = args[++i];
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
            com.fulljdeobf.gui.Gui.launch(L);
            return;
        }
        if (input == null) {
            System.out.println(L.t("app.title") + " " + version());
            System.out.println(L.t("usage"));
            System.out.println(L.t("opt.lang"));
            System.out.println(L.t("opt.gui"));
            System.out.println(L.t("opt.transform"));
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
            readDir(in, classes, resources);
        } else if (isZip(in)) {
            System.out.println(L.t("input.jar") + in.getAbsolutePath());
            readJar(in, classes, resources);
        } else if (input.toLowerCase().endsWith(".class")) {
            System.out.println(L.t("input.class") + in.getAbsolutePath());
            byte[] b = Files.readAllBytes(in.toPath());
            classes.put(mainClass(b), ClassParser.parse(b));
        } else {
            System.out.println(L.t("unsupported.input") + input);
            return;
        }
        classCount = classes.size();
        System.out.println(L.t("parsed") + classCount + L.t("classes"));

        // ---- deobfuscate ----
        Deobfuscator d = new Deobfuscator(classes);
        d.run();
        System.out.println(L.t("string.rewrites") + d.stringRewrites);
        System.out.println(L.t("sourcefile.applied") + d.sourceFileApplied);

        // ---- write ----
        File out = new File(output);
        if (in.isDirectory() || output.endsWith(".class")) {
            writeDir(out, classes);
        } else {
            writeJar(out, classes, resources);
        }
        System.out.println(L.t("output.jar") + out.getAbsolutePath());
        System.out.println(L.t("done"));
    }

    private static String mainClass(byte[] b) {
        try {
            return ClassParser.parse(b).thisName;
        } catch (Exception e) {
            return "class";
        }
    }

    /** Detect a ZIP/JAR by its PK magic, independent of the file extension. */
    private static boolean isZip(File f) {
        try (InputStream in = new FileInputStream(f)) {
            byte[] h = new byte[4];
            int n = in.read(h);
            return n == 4 && h[0] == 'P' && h[1] == 'K'
                    && (h[2] == 3 || h[2] == 5 || h[2] == 7);
        } catch (Exception e) {
            return false;
        }
    }

    private static void readJar(File jar, Map<String, ClassNode> classes,
                                Map<String, byte[]> resources) throws Exception {
        try (ZipFile zf = new ZipFile(jar)) {
            java.util.Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (e.isDirectory()) {
                    continue;
                }
                byte[] data = readAll(zf.getInputStream(e));
                if (e.getName().endsWith(".class")) {
                    String internal = e.getName().substring(0, e.getName().length() - 6);
                    classes.put(internal, ClassParser.parse(data));
                } else {
                    resources.put(e.getName(), data);
                }
            }
        }
    }

    private static void readDir(File dir, Map<String, ClassNode> classes,
                                Map<String, byte[]> resources) throws Exception {
        walk(dir, dir, classes, resources);
    }

    private static void walk(File base, File f, Map<String, ClassNode> classes,
                             Map<String, byte[]> resources) throws Exception {
        File[] kids = f.listFiles();
        if (kids == null) {
            return;
        }
        for (File k : kids) {
            String rel = base.toPath().relativize(k.toPath()).toString().replace('\\', '/');
            if (k.isDirectory()) {
                walk(base, k, classes, resources);
            } else if (rel.endsWith(".class")) {
                byte[] b = Files.readAllBytes(k.toPath());
                classes.put(rel.substring(0, rel.length() - 6), ClassParser.parse(b));
            } else {
                resources.put(rel, Files.readAllBytes(k.toPath()));
            }
        }
    }

    private static void writeDir(File out, Map<String, ClassNode> classes) throws Exception {
        for (Map.Entry<String, ClassNode> e : classes.entrySet()) {
            Path p = Paths.get(out.getAbsolutePath(), e.getKey() + ".class");
            Files.createDirectories(p.getParent());
            Files.write(p, ClassWriter.write(e.getValue()));
        }
    }

    private static void writeJar(File out, Map<String, ClassNode> classes,
                                 Map<String, byte[]> resources) throws Exception {
        if (out.getParentFile() != null) {
            out.getParentFile().mkdirs();
        }
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(out))) {
            for (Map.Entry<String, byte[]> r : resources.entrySet()) {
                zos.putNextEntry(new ZipEntry(r.getKey()));
                zos.write(r.getValue());
                zos.closeEntry();
            }
            for (Map.Entry<String, ClassNode> e : classes.entrySet()) {
                zos.putNextEntry(new ZipEntry(e.getKey() + ".class"));
                zos.write(ClassWriter.write(e.getValue()));
                zos.closeEntry();
            }
        }
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    public static String version() {
        String v = Main.class.getPackage().getImplementationVersion();
        return v != null ? v : "1.0";
    }
}
