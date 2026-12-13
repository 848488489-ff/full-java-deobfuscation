package com.fulljdeobf.dyn;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Dynamic deobfuscation helper, run as an isolated subprocess.
 *
 * <p>Loads every class of a target jar (triggering {@code <clinit>} on the real
 * JVM) and dumps the resulting static field values of primitive / String type
 * to a properties file. This observes what the obfuscator's own decryption
 * really produced at runtime — including cases a static interpreter cannot
 * reach (reflection-based decryptors, JNI/native-filled fields). It is
 * <em>risky</em>: running it executes the target's class initialisers, so the
 * caller should bound it with a timeout and an isolated JVM.
 *
 * <p>Output format: a {@link Properties} file whose keys are
 * {@code <owner-internal-name>.<field>|<TYPE>} (TYPE = S, I, J, F, D, Z, C, B,
 * S) and whose values are the string form of the captured value.
 */
public final class DynamicRunner {

    private DynamicRunner() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("usage: DynamicRunner <jar> <out.properties>");
            System.exit(2);
        }
        File jar = new File(args[0]);
        File out = new File(args[1]);

        // Enumerate the classes of the jar.
        List<String> names = new ArrayList<String>();
        try (ZipFile zf = new ZipFile(jar)) {
            java.util.Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                String n = en.nextElement().getName();
                if (n.endsWith(".class") && !n.startsWith("META-INF/")) {
                    names.add(n.substring(0, n.length() - 6).replace('/', '.'));
                }
            }
        }

        URLClassLoader cl = new URLClassLoader(
                new URL[]{jar.toURI().toURL()},
                ClassLoader.getSystemClassLoader());

        Properties p = new Properties();
        for (String cn : names) {
            try {
                Class<?> c = Class.forName(cn, true, cl); // trigger <clinit>
                for (Field f : c.getDeclaredFields()) {
                    if (!Modifier.isStatic(f.getModifiers())) {
                        continue;
                    }
                    try {
                        f.setAccessible(true);
                        Object v = f.get(null);
                        if (v == null) {
                            continue;
                        }
                        String key = cn.replace('.', '/') + "." + f.getName();
                        if (v instanceof String) {
                            p.setProperty(key + "|S", (String) v);
                        } else if (v instanceof Integer) {
                            p.setProperty(key + "|I", v.toString());
                        } else if (v instanceof Long) {
                            p.setProperty(key + "|J", v.toString());
                        } else if (v instanceof Float) {
                            p.setProperty(key + "|F", v.toString());
                        } else if (v instanceof Double) {
                            p.setProperty(key + "|D", v.toString());
                        } else if (v instanceof Boolean) {
                            p.setProperty(key + "|Z", v.toString());
                        } else if (v instanceof Character) {
                            p.setProperty(key + "|C", v.toString());
                        } else if (v instanceof Byte) {
                            p.setProperty(key + "|B", v.toString());
                        } else if (v instanceof Short) {
                            p.setProperty(key + "|S", v.toString());
                        }
                    } catch (Throwable ignore) {
                        // field not accessible / not readable — skip
                    }
                }
            } catch (Throwable t) {
                // class initialiser threw / linkage error — skip the class
            }
        }
        try (OutputStream os = new FileOutputStream(out)) {
            p.store(os, "dynamic static captures");
        }
    }
}
