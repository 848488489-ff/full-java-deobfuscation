package com.fulljdeobf.io;

import com.fullasm.classfile.ClassNode;
import com.fullasm.classfile.ClassParser;
import com.fullasm.classfile.ClassWriter;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Jar / directory / single-class I/O shared by the CLI and the GUI.
 *
 * <p>Reads a jar, a directory of {@code .class} files, or a single class file
 * into a {@code Map<String, ClassNode>} (keyed by internal name) plus a
 * {@code Map<String, byte[]>} of non-class resources; writes the result back
 * (jar → jar, dir → dir, class → class). Non-class resources of a jar are
 * copied through unchanged.
 */
public final class Io {

    private Io() {
    }

    /** Detect a ZIP/JAR by its PK magic, independent of the file extension. */
    public static boolean isZip(File f) {
        try (InputStream in = new FileInputStream(f)) {
            byte[] h = new byte[4];
            int n = in.read(h);
            return n == 4 && h[0] == 'P' && h[1] == 'K'
                    && (h[2] == 3 || h[2] == 5 || h[2] == 7);
        } catch (Exception e) {
            return false;
        }
    }

    /** Read a jar; resources and parsed classes are filled in. */
    public static void readJar(File jar, Map<String, ClassNode> classes,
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

    /** Read a directory tree of classes/resources; maps are filled in. */
    public static void readDir(File dir, Map<String, ClassNode> classes,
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

    /** The internal name of a single class file (for the class → class path). */
    public static String mainClass(byte[] b) {
        try {
            return ClassParser.parse(b).thisName;
        } catch (Exception e) {
            return "class";
        }
    }

    /** Write classes as a directory tree (dir → dir, class → class). */
    public static void writeDir(File out, Map<String, ClassNode> classes) throws Exception {
        writeDir(out, classes, null);
    }

    /** Write classes as a directory tree, post-processing each class file. */
    public static void writeDir(File out, Map<String, ClassNode> classes,
                                com.fulljdeobf.asm.AsmWriter.Post post) throws Exception {
        for (Map.Entry<String, ClassNode> e : classes.entrySet()) {
            Path p = Paths.get(out.getAbsolutePath(), e.getKey() + ".class");
            Files.createDirectories(p.getParent());
            byte[] b = ClassWriter.write(e.getValue());
            Files.write(p, post == null ? b : post.apply(b));
        }
    }

    /** Write classes + resources as a jar. */
    public static void writeJar(File out, Map<String, ClassNode> classes,
                                Map<String, byte[]> resources) throws Exception {
        writeJar(out, classes, resources, null);
    }

    /** Write classes + resources as a jar, post-processing each class file. */
    public static void writeJar(File out, Map<String, ClassNode> classes,
                                Map<String, byte[]> resources,
                                com.fulljdeobf.asm.AsmWriter.Post post) throws Exception {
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
                byte[] b = ClassWriter.write(e.getValue());
                zos.write(post == null ? b : post.apply(b));
                zos.closeEntry();
            }
        }
    }

    public static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }
}
