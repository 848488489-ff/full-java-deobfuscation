package com.fulljdeobf.vm;

import com.fullasm.asm.AbstractInsnNode;
import com.fullasm.asm.Opcodes;

/**
 * Constant evaluation for individual call / branch sites, without running the
 * whole method. It walks backwards from the site consuming the immediate
 * constant-producing instructions, which is exactly the shape obfuscators
 * generate for decryption call sites:
 *
 * <pre>
 *   ldc "ciphertext" ; invokestatic Decryptor.decrypt   -&gt; ldc "plain"
 *   ldc2_w key ; ldc2_w seed ; invokestatic a:(IJ)I      -&gt; ldc int
 * </pre>
 *
 * <p>If anything between the constants and the site is not itself a known
 * constant (a load, a branch, an unknown call), evaluation fails and returns
 * {@code null} — never a wrong guess.
 */
public final class ConstEval {

    /** Resolves a static field to its known constant value, or {@code null}. */
    public interface Statics {
        Value get(String owner, String name);
    }

    private final Statics statics;

    public ConstEval(Statics statics) {
        this.statics = statics;
    }

    /**
     * The constant arguments of {@code call}, or {@code null} if any argument
     * cannot be proven constant. {@code desc} is the method descriptor of the
     * call site (the parameter types define how many values to consume).
     */
    public Value[] constantArgs(AbstractInsnNode call, String desc) {
        String[] types = paramTypes(desc);
        Value[] out = new Value[types.length];
        AbstractInsnNode cur = skipPseudo(call.prev);
        for (int i = types.length - 1; i >= 0; i--) {
            Value v = constFrom(cur, types[i]);
            if (v == null) {
                return null;
            }
            out[i] = v;
            cur = skipPseudo(cur.prev);
        }
        return out;
    }

    /**
     * The two int operands of a conditional branch ({@code if<cond>}), or
     * {@code null} if either is not a proven constant. For {@code ifnull} /
     * {@code ifnonnull} only one operand is needed; callers handle that.
     */
    public Value[] condArgs(AbstractInsnNode branch) {
        int op = branch.opcode;
        int argc = (op == Opcodes.IFNULL || op == Opcodes.IFNONNULL) ? 1 : 2;
        Value[] out = new Value[argc];
        AbstractInsnNode cur = skipPseudo(branch.prev);
        for (int i = argc - 1; i >= 0; i--) {
            Value v = constFrom(cur, "I");
            if (v == null || !v.isInt()) {
                return null;
            }
            out[i] = v;
            cur = skipPseudo(cur.prev);
        }
        return out;
    }

    /** Constant produced by a single instruction, matching a JVM type token. */
    private Value constFrom(AbstractInsnNode n, String type) {
        if (n == null) {
            return null;
        }
        int op = n.opcode;
        if (op == Opcodes.GETSTATIC) {
            AbstractInsnNode.FieldInsn f = (AbstractInsnNode.FieldInsn) n;
            if (statics != null) {
                Value v = statics.get(f.owner, f.name);
                if (v != null && typeMatches(v, type)) {
                    return v;
                }
            }
            return null;
        }
        if (op == Opcodes.ACONST_NULL) {
            return type.startsWith("L") || type.startsWith("[") ? Value.ref(null) : null;
        }
        // Integer constants
        if (op >= Opcodes.ICONST_M1 && op <= Opcodes.ICONST_5) {
            return "I".equals(type) ? Value.of(op - Opcodes.ICONST_0) : null;
        }
        if (op == Opcodes.BIPUSH || op == Opcodes.SIPUSH) {
            return "I".equals(type)
                    ? Value.of(((AbstractInsnNode.IntInsn) n).operand) : null;
        }
        if (op == Opcodes.LCONST_0) {
            return "J".equals(type) ? Value.of(0L) : null;
        }
        if (op == Opcodes.LCONST_1) {
            return "J".equals(type) ? Value.of(1L) : null;
        }
        if (op == Opcodes.FCONST_0 || op == Opcodes.FCONST_1 || op == Opcodes.FCONST_2) {
            return "F".equals(type) ? Value.of(op - Opcodes.FCONST_0) : null;
        }
        if (op == Opcodes.DCONST_0 || op == Opcodes.DCONST_1) {
            return "D".equals(type) ? Value.of(op - Opcodes.DCONST_0) : null;
        }
        if (op == Opcodes.LDC || op == Opcodes.LDC_W || op == Opcodes.LDC2_W) {
            Object c = ((AbstractInsnNode.LdcInsn) n).cst;
            if (c instanceof Integer) {
                return "I".equals(type) ? Value.of((Integer) c) : null;
            }
            if (c instanceof Long) {
                return "J".equals(type) ? Value.of((Long) c) : null;
            }
            if (c instanceof Float) {
                return "F".equals(type) ? Value.of((Float) c) : null;
            }
            if (c instanceof Double) {
                return "D".equals(type) ? Value.of((Double) c) : null;
            }
            if (c instanceof String) {
                return (type.startsWith("L") || type.startsWith("["))
                        ? Value.of((String) c) : null;
            }
            return null;
        }
        return null;
    }

    private static boolean typeMatches(Value v, String type) {
        if ("I".equals(type) || "Z".equals(type) || "B".equals(type)
                || "C".equals(type) || "S".equals(type)) {
            return v.isInt();
        }
        if ("J".equals(type)) {
            return v.isLong();
        }
        if ("F".equals(type)) {
            return v.isFloat();
        }
        if ("D".equals(type)) {
            return v.isDouble();
        }
        if (type.startsWith("L") || type.startsWith("[")) {
            return v.isString() || v.isNull();
        }
        return false;
    }

    /** Parameter type tokens of a descriptor, in order. */
    public static String[] paramTypes(String desc) {
        int i = desc.indexOf('(');
        int end = desc.indexOf(')', i);
        java.util.List<String> out = new java.util.ArrayList<String>();
        for (int j = i + 1; j < end; j++) {
            char c = desc.charAt(j);
            if (c == '[') {
                while (desc.charAt(j) == '[') {
                    j++;
                }
                if (desc.charAt(j) == 'L') {
                    while (desc.charAt(j) != ';') {
                        j++;
                    }
                }
                out.add("[" + desc.charAt(j) + "]");
            } else if (c == 'L') {
                while (desc.charAt(j) != ';') {
                    j++;
                }
                out.add("L");
            } else {
                out.add(String.valueOf(c));
            }
        }
        return out.toArray(new String[0]);
    }

    public static AbstractInsnNode skipPseudo(AbstractInsnNode n) {
        while (n != null && n.opcode < 0) {
            n = n.prev;
        }
        return n;
    }
}
