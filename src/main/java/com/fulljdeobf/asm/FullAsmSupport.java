package com.fulljdeobf.asm;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Runtime support for an <em>external</em> full-asm library.
 *
 * <p>full-java-deobfuscation no longer bundles full-asm. The project is
 * compiled against it ({@code compileOnly}) and the runtime must supply the
 * full-asm jar itself, so updating full-asm never requires rebuilding this
 * project. Because the core classes {@code import com.fullasm.*} directly, the
 * full-asm jar must be on the application classpath (there is no way to inject
 * a directly-imported dependency after the JVM starts). {@link #available()}
 * reports whether it is, and {@link #locate()} finds a candidate jar on disk
 * (the {@code FULL_ASM_LIB} env var, the {@code --full-asm-lib} CLI flag, or a
 * {@code full-asm-*.jar} in the current directory) so the launcher scripts and
 * the CLI can give a precise "add it to your classpath" instruction.
 */
public final class FullAsmSupport {

    private static String configured;

    private FullAsmSupport() {
    }

    /** Set the full-asm jar path explicitly ({@code --full-asm-lib}). */
    public static void configure(String path) {
        configured = path;
    }

    /** True if the full-asm classes are already on the application classpath. */
    public static boolean available() {
        try {
            Class.forName("com.fullasm.classfile.ClassNode", false, FullAsmSupport.class.getClassLoader());
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** The first full-asm jar found on disk, or null. */
    public static String locate() {
        List<String> l = new ArrayList<String>();
        if (configured != null) {
            l.add(configured);
        }
        String env = System.getenv("FULL_ASM_LIB");
        if (env != null && !env.isEmpty()) {
            l.add(env);
        }
        // A sibling directory checkout (../full-asm/build/libs) and the cwd.
        l.add(new File("..", "full-asm").getAbsolutePath()
                + File.separator + "build" + File.separator + "libs");
        String cwd = System.getProperty("user.dir", ".");
        l.add(cwd);
        for (String base : l) {
            File dir = new File(base);
            if (!dir.isDirectory()) {
                File f = new File(base);
                if (f.isFile() && f.getName().toLowerCase(java.util.Locale.ROOT).endsWith(".jar")) {
                    return f.getAbsolutePath();
                }
                continue;
            }
            File[] kids = dir.listFiles();
            if (kids != null) {
                String best = null;
                for (File k : kids) {
                    String n = k.getName().toLowerCase(java.util.Locale.ROOT);
                    if (k.isFile() && n.startsWith("full-asm") && n.endsWith(".jar")) {
                        if (best == null || n.compareTo(best) > 0) {
                            best = k.getName();
                        }
                    }
                }
                if (best != null) {
                    return new File(dir, best).getAbsolutePath();
                }
            }
        }
        return null;
    }

    /** The canonical way to run the CLI with full-asm external. */
    public static String cpCommand(String appJar) {
        String found = locate();
        String lib = found != null ? found : "<full-asm.jar>";
        return "java -cp \"" + lib + File.pathSeparator + appJar + "\" com.fulljdeobf.Main";
    }
}
