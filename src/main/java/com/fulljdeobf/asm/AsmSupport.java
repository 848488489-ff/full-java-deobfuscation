package com.fulljdeobf.asm;

import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.List;

/**
 * Locates a real ObjectWeb ASM library at runtime <em>without bundling it</em>.
 *
 * <p>full-java-deobfuscation keeps the self-contained deobfuscation core, but
 * by default rewrites the final bytecode with the real ASM library
 * ({@code org.objectweb.asm.*}) because it is more battle-tested than the
 * bundled rewriter. ASM is <em>not</em> packaged — it is loaded from an
 * external jar, located in this order:
 * <ol>
 *   <li>{@link #configure(String)} (the {@code --asm-lib} CLI flag)</li>
 *   <li>the {@code ASM_LIB} environment variable</li>
 *   <li>a {@code asm-*.jar} / {@code asm.jar} on the classpath</li>
 *   <li>the toolbox copy {@code D:\反混淆\ghidra\...\asm-9.7.1.jar}</li>
 *   <li>a {@code asm-*.jar} in the current directory</li>
 * </ol>
 * If none is found, the bundled rewriter is used (no error).
 */
public final class AsmSupport {

    private static String configured;
    private static URLClassLoader loader;
    private static boolean tried;

    private AsmSupport() {
    }

    /** Set the ASM jar path explicitly ({@code --asm-lib}). */
    public static void configure(String path) {
        configured = path;
        tried = false;
        loader = null;
    }

    /** True if a real ASM library was located and is usable. */
    public static boolean available() {
        ensureLoaded();
        return loader != null;
    }

    /** The loaded ASM classloader, or null if unavailable. */
    public static URLClassLoader loader() {
        ensureLoaded();
        return loader;
    }

    private static synchronized void ensureLoaded() {
        if (tried) {
            return;
        }
        tried = true;
        for (String p : candidates()) {
            File f = new File(p);
            if (f.isFile() && f.getName().toLowerCase(java.util.Locale.ROOT).endsWith(".jar")) {
                try {
                    URLClassLoader cl = new URLClassLoader(
                            new URL[]{f.toURI().toURL()},
                            AsmSupport.class.getClassLoader());
                    // Verify it is a real ASM (ClassReader present).
                    Class<?> cr = cl.loadClass("org.objectweb.asm.ClassReader");
                    if (cr != null) {
                        loader = cl;
                        return;
                    }
                } catch (Throwable t) {
                    // not an ASM jar — try the next candidate
                }
            }
        }
    }

    private static List<String> candidates() {
        List<String> l = new ArrayList<String>();
        if (configured != null) {
            l.add(configured);
        }
        String env = System.getenv("ASM_LIB");
        if (env != null && !env.isEmpty()) {
            l.add(env);
        }
        // Toolbox copy (ghidra bundles ASM 9.7.1).
        String toolbox = "D:\\反混淆\\ghidra\\Ghidra\\Framework\\Emulation\\lib\\asm-9.7.1.jar";
        l.add(toolbox);
        // Current directory asm-*.jar.
        String cwd = System.getProperty("user.dir", ".");
        File dir = new File(cwd);
        File[] kids = dir.listFiles();
        if (kids != null) {
            for (File k : kids) {
                String n = k.getName().toLowerCase(java.util.Locale.ROOT);
                if (k.isFile() && (n.equals("asm.jar") || n.startsWith("asm-"))) {
                    l.add(k.getAbsolutePath());
                }
            }
        }
        return l;
    }
}
