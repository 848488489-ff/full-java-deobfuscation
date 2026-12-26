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
        // Track simple local-var constants: xstore_n from a constant, then
        // xload_n. Obfuscators emit this to hide the arg from a naive walk.
        java.util.Map<Integer, Value> locals = new java.util.HashMap<Integer, Value>();
        AbstractInsnNode cur = skipPseudo(call.prev);
        for (int i = types.length - 1; i >= 0; i--) {
            Value v = constFrom(cur, types[i], locals);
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
            Value v = constFrom(cur, "I", null);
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
        return constFrom(n, type, null);
    }

    /**
     * Constant produced by a single instruction. {@code locals} (optional)
     * carries constants for local variables seen while walking backwards; when
     * a {@code xload_n} is reached its value is looked up there, and a
     * {@code xstore_n} of a constant records the local for later loads.
     */
    private Value constFrom(AbstractInsnNode n, String type, java.util.Map<Integer, Value> locals) {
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
        // Local loads: consult the recorded constant.
        Value local = localConst(n, type, locals);
        if (local != null) {
            return local;
        }
        // Local stores: record the stored value (it is pushed before the store,
        // so it has already been consumed by the backward walk).
        recordLocalConst(n, locals);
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

    /** Look up a local-var load in the recorded constant map. */
    private Value localConst(AbstractInsnNode n, String type, java.util.Map<Integer, Value> locals) {
        int idx = localIndex(n);
        if (idx < 0) {
            return null;
        }
        if (locals != null) {
            Value v = locals.get(idx);
            if (v != null && typeMatches(v, type)) {
                return v;
            }
        }
        // The load appears before its store in a backward walk, so scan
        // backwards for the nearest store of the same local and read the
        // constant it consumed (the instruction before the store).
        Value fromStore = scanForStoreConst(n, idx, type);
        if (fromStore != null && locals != null) {
            locals.put(idx, fromStore);
        }
        return fromStore;
    }

    /** Scan backwards from {@code n} for the nearest {@code xstore_idx}. */
    private Value scanForStoreConst(AbstractInsnNode n, int idx, String type) {
        AbstractInsnNode cur = skipPseudo(n.prev);
        int steps = 0;
        while (cur != null && steps < 24) {
            int op = cur.opcode;
            if (op == Opcodes.IFNULL || op == Opcodes.IFNONNULL
                    || (op >= Opcodes.IFEQ && op <= Opcodes.IF_ACMPNE)
                    || op == Opcodes.GOTO || op == Opcodes.TABLESWITCH
                    || op == Opcodes.LOOKUPSWITCH || op == Opcodes.RET
                    || (op >= Opcodes.IRETURN && op <= Opcodes.RETURN)) {
                return null; // control flow — do not guess across it
            }
            int storeIdx = localIndex(cur);
            boolean isStore = storeIdx >= 0 && isStoreOp(cur.opcode);
            if (isStore && storeIdx == idx) {
                Value v = constFrom(skipPseudo(cur.prev), localType(cur.opcode));
                if (v != null && typeMatches(v, type)) {
                    return v;
                }
                return null;
            }
            cur = skipPseudo(cur.prev);
            steps++;
        }
        return null;
    }

    /** Is {@code op} a store opcode (vs a load)? */
    private static boolean isStoreOp(int op) {
        return (op >= Opcodes.ISTORE && op <= Opcodes.ISTORE_3)
                || (op >= Opcodes.LSTORE && op <= Opcodes.LSTORE_3)
                || (op >= Opcodes.FSTORE && op <= Opcodes.FSTORE_3)
                || (op >= Opcodes.DSTORE && op <= Opcodes.DSTORE_3)
                || (op >= Opcodes.ASTORE && op <= Opcodes.ASTORE_3)
                || op == Opcodes.ISTORE || op == Opcodes.LSTORE
                || op == Opcodes.FSTORE || op == Opcodes.DSTORE
                || op == Opcodes.ASTORE;
    }

    /**
     * Record a {@code xstore_n} into {@code locals}. The stored value was
     * produced by the instruction before the store in program order, which the
     * backward walk has already consumed — so we re-read it from {@code n.prev}.
     */
    private void recordLocalConst(AbstractInsnNode n, java.util.Map<Integer, Value> locals) {
        if (locals == null) {
            return;
        }
        int idx = localIndex(n);
        if (idx < 0) {
            return;
        }
        String type = localType(n.opcode);
        Value v = constFrom(skipPseudo(n.prev), type);
        if (v != null) {
            locals.put(idx, v);
        }
    }

    /** The local index of a load/store opcode, or -1. */
    private static int localIndex(AbstractInsnNode n) {
        int op = n.opcode;
        if (op >= Opcodes.ILOAD && op <= Opcodes.ILOAD_3) {
            return op - Opcodes.ILOAD;
        }
        if (op >= Opcodes.LLOAD && op <= Opcodes.LLOAD_3) {
            return op - Opcodes.LLOAD;
        }
        if (op >= Opcodes.FLOAD && op <= Opcodes.FLOAD_3) {
            return op - Opcodes.FLOAD;
        }
        if (op >= Opcodes.DLOAD && op <= Opcodes.DLOAD_3) {
            return op - Opcodes.DLOAD;
        }
        if (op >= Opcodes.ALOAD && op <= Opcodes.ALOAD_3) {
            return op - Opcodes.ALOAD;
        }
        if (op >= Opcodes.ISTORE && op <= Opcodes.ISTORE_3) {
            return op - Opcodes.ISTORE;
        }
        if (op >= Opcodes.LSTORE && op <= Opcodes.LSTORE_3) {
            return op - Opcodes.LSTORE;
        }
        if (op >= Opcodes.FSTORE && op <= Opcodes.FSTORE_3) {
            return op - Opcodes.FSTORE;
        }
        if (op >= Opcodes.DSTORE && op <= Opcodes.DSTORE_3) {
            return op - Opcodes.DSTORE;
        }
        if (op >= Opcodes.ASTORE && op <= Opcodes.ASTORE_3) {
            return op - Opcodes.ASTORE;
        }
        if (op == Opcodes.ILOAD || op == Opcodes.LLOAD || op == Opcodes.FLOAD
                || op == Opcodes.DLOAD || op == Opcodes.ALOAD
                || op == Opcodes.ISTORE || op == Opcodes.LSTORE
                || op == Opcodes.FSTORE || op == Opcodes.DSTORE
                || op == Opcodes.ASTORE) {
            return ((AbstractInsnNode.VarInsn) n).var;
        }
        return -1;
    }

    /** JVM type token for a load/store opcode. */
    private static String localType(int op) {
        if (op >= Opcodes.ILOAD && op <= Opcodes.ILOAD_3 || op == Opcodes.ILOAD
                || op >= Opcodes.ISTORE && op <= Opcodes.ISTORE_3 || op == Opcodes.ISTORE) {
            return "I";
        }
        if (op >= Opcodes.LLOAD && op <= Opcodes.LLOAD_3 || op == Opcodes.LLOAD
                || op >= Opcodes.LSTORE && op <= Opcodes.LSTORE_3 || op == Opcodes.LSTORE) {
            return "J";
        }
        if (op >= Opcodes.FLOAD && op <= Opcodes.FLOAD_3 || op == Opcodes.FLOAD
                || op >= Opcodes.FSTORE && op <= Opcodes.FSTORE_3 || op == Opcodes.FSTORE) {
            return "F";
        }
        if (op >= Opcodes.DLOAD && op <= Opcodes.DLOAD_3 || op == Opcodes.DLOAD
                || op >= Opcodes.DSTORE && op <= Opcodes.DSTORE_3 || op == Opcodes.DSTORE) {
            return "D";
        }
        return "L";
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
