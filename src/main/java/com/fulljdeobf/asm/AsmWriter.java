package com.fulljdeobf.asm;

import java.lang.reflect.Method;
import java.net.URLClassLoader;

/**
 * Rewrites class bytes with the real ObjectWeb ASM library (loaded externally
 * via {@link AsmSupport}), used as the default final write-back so the output
 * is produced by the battle-tested ASM rewriter rather than the bundled one.
 *
 * <p>The rewrite is a full {@code ClassReader → ClassWriter} pass: ASM rebuilds
 * the constant pool and re-emits the class from the parsed tree, which is the
 * stable, standard form. If ASM is unavailable the input is returned unchanged
 * (callers fall back to the bundled rewriter).
 */
public final class AsmWriter {

    private AsmWriter() {
    }

    /**
     * Rewrite class bytes with real ASM, or return them unchanged if ASM is
     * not available / the rewrite fails.
     */
    public static byte[] rewrite(byte[] in) {
        URLClassLoader cl = AsmSupport.loader();
        if (cl == null) {
            return in;
        }
        try {
            Class<?> clsReader = cl.loadClass("org.objectweb.asm.ClassReader");
            Class<?> clsWriter = cl.loadClass("org.objectweb.asm.ClassWriter");
            Class<?> clsVisitor = cl.loadClass("org.objectweb.asm.ClassVisitor");
            Object reader = clsReader.getConstructor(byte[].class).newInstance((Object) in);
            Object writer = clsWriter.getConstructor(int.class).newInstance(0);
            Method accept = clsReader.getMethod("accept", clsVisitor, int.class);
            accept.invoke(reader, writer, 0);
            Method toByteArray = clsWriter.getMethod("toByteArray");
            return (byte[]) toByteArray.invoke(writer);
        } catch (Throwable t) {
            return in; // ASM rewrite failed — keep the bundled output
        }
    }

    /** A post-processor hook for the jar/dir writers (null-safe passthrough). */
    public interface Post {
        byte[] apply(byte[] in);
    }

    /** The default post-processor: rewrite with ASM when available. */
    public static final Post ASM = new Post() {
        public byte[] apply(byte[] in) {
            return rewrite(in);
        }
    };
}
