package com.fulljdeobf.transform;

import com.fullasm.asm.AbstractInsnNode;
import com.fullasm.asm.Opcodes;
import com.fullasm.classfile.ClassNode;
import com.fulljdeobf.vm.ConstEval;
import com.fulljdeobf.vm.Interpreter;
import com.fulljdeobf.vm.Value;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * {@code invokedynamic} constant folding, obfuscator-agnostic.
 *
 * <p>ZKM (and other obfuscators) replace string / int / long / array constants
 * with {@code invokedynamic} call sites whose bootstrap builds a CallSite
 * whose target, when invoked with the (constant) dynamic arguments, returns the
 * resolved constant — the dynamic arguments are dropped. The result is exactly
 * a constant, which this transformer recovers by:
 *
 * <ol>
 *   <li><b>Bootstrap interpretation</b> — the bootstrap method body is
 *       interpreted by the shared {@link Interpreter} (which now models the
 *       {@code java.lang.invoke} machinery), so a bootstrap that calls a
 *       decryptor and wraps the result with {@code MethodHandles.constant} is
 *       folded to that constant.</li>
 *   <li><b>Decryptor matching</b> — for a bootstrap that resolves its decryptor
 *       through opaque reflection (ZKM's {@code Class.forName} +
 *       {@code getDeclaredMethod} table), the decryptor method is a static
 *       method whose descriptor matches the indy's parameter types and return
 *       type; each candidate is interpreted and a unique plausible constant is
 *       accepted.</li>
 *   <li><b>Reflection capture</b> — a subprocess {@link
 *       com.fulljdeobf.dyn.BootstrapCapture} invokes the real bootstrap and the
 *       CallSite target with the constant arguments, returning the exact
 *       runtime constant.</li>
 * </ol>
 *
 * <p>The {@code invokedynamic} instruction is then replaced with the constant
 * load ({@code ldc}/{@code ldc2_w}) or, for array-returning sites, with
 * array-construction bytecode, keeping the operand stack balanced. No
 * obfuscator class or method name is ever matched.
 */
public final class IndyFolding {

    public static final int INDY_FOLDED = 0;
    public static final int INDY_STRINGS = 1;
    public static final int INDY_INTS = 2;
    public static final int INDY_LONGS = 3;
    public static final int INDY_ARRAYS = 4;
    public static final int STAT_COUNT = 5;

    private IndyFolding() {
    }

    /** Apply to one class; returns the number of indy sites rewritten. */
    public static int transform(ClassNode cn, Interpreter interp, ConstEval eval,
                                Map<String, ClassNode> classes, Map<String, Value> captured,
                                int[] stats) {
        int total = 0;
        for (ClassNode.MethodNode m : cn.methods) {
            if (m == null || m.insns == null) {
                continue;
            }
            total += transformMethod(cn, m, interp, eval, classes, captured, stats);
        }
        return total;
    }

    private static int transformMethod(ClassNode cn, ClassNode.MethodNode m,
                                       Interpreter interp, ConstEval eval,
                                       Map<String, ClassNode> classes,
                                       Map<String, Value> captured, int[] stats) {
        List<Object[]> repl = new ArrayList<Object[]>();
        for (AbstractInsnNode n : m.insns.instructions()) {
            if (n.opcode != Opcodes.INVOKEDYNAMIC) {
                continue;
            }
            AbstractInsnNode.InvokeDynamicInsn id = (AbstractInsnNode.InvokeDynamicInsn) n;
            if (id.name.startsWith("makeConcat")) {
                continue;
            }
            String ret = returnDesc(id.desc);
            if (ret.equals("V")) {
                continue; // setter indy: not a constant producer
            }
            Value[] args = eval == null ? null : eval.constantArgs(n, id.desc);
            if (args == null) {
                continue;
            }
            Value v = resolve(cn, id, args, interp, classes, captured);
            if (v == null) {
                continue;
            }
            AbstractInsnNode[] nodes = constNodes(ret, v);
            if (nodes == null) {
                                continue;
            }
            repl.add(new Object[]{n, nodes, ret, v});
        }
        int changed = 0;
        for (Object[] r : repl) {
            AbstractInsnNode old = (AbstractInsnNode) r[0];
            AbstractInsnNode[] nodes = (AbstractInsnNode[]) r[1];
            String ret = (String) r[2];
            Value v = (Value) r[3];
            if (nodes.length == 1) {
                m.insns.set(old, nodes[0]);
            } else {
                List<AbstractInsnNode> list = new ArrayList<AbstractInsnNode>();
                for (AbstractInsnNode nd : nodes) {
                    list.add(nd);
                }
                m.insns.set(old, list);
            }
            changed++;
            bump(stats, INDY_FOLDED);
            classify(ret, v, stats);
        }
        return changed;
    }

    private static Value resolve(ClassNode cn, AbstractInsnNode.InvokeDynamicInsn id,
                                 Value[] args, Interpreter interp,
                                 Map<String, ClassNode> classes, Map<String, Value> captured) {
        // 1. Static bootstrap interpretation (which itself falls back to the
        //    engine hook — decryptor matching + reflection capture — via the
        //    Interpreter's IndyResolver when one is wired).
        Value v = null;
        if (interp != null) {
            try {
                v = interp.resolveIndy(cn, id, args);
            } catch (Throwable ignore) {
                v = null;
            }
        }
        if (v != null) {
            return v;
        }
        // 2. Decryptor matching (when the interpreter has no hook wired).
        v = decryptorMatch(cn, id, args, interp, classes);
        if (v != null) {
            return v;
        }
        // 3. Reflection capture.
        return capturedValue(cn, id, args, captured);
    }

    /**
     * Engine-level fallback wired into {@link Interpreter#setIndyResolver}: it
     * resolves a constant via the decryptor-matching and reflection-capture
     * paths only (never re-entering the static bootstrap interpretation, so
     * there is no recursion). Used by {@code CfgInterpreter} and by the
     * transformer when the interpreter already has the hook.
     */
    public static Value engineResolve(ClassNode cn, AbstractInsnNode.InvokeDynamicInsn id,
                                      Value[] args, Interpreter interp,
                                      Map<String, ClassNode> classes, Map<String, Value> captured) {
        Value v = decryptorMatch(cn, id, args, interp, classes);
        if (v != null) {
            return v;
        }
        return capturedValue(cn, id, args, captured);
    }

    private static Value capturedValue(ClassNode cn, AbstractInsnNode.InvokeDynamicInsn id,
                                       Value[] args, Map<String, Value> captured) {
        if (captured != null) {
            String key = siteKey(cn, id, args);
            Value c = captured.get(key);
            if (c != null) {
                return c;
            }
        }
        return null;
    }

    private static Value decryptorMatch(ClassNode cn, AbstractInsnNode.InvokeDynamicInsn id,
                                        Value[] args, Interpreter interp,
                                        Map<String, ClassNode> classes) {
        if (interp == null || classes == null || classes.isEmpty()) {
            return null;
        }
        String indyDesc = id.desc;
        // The bootstrap resolves the decryptor via reflection and wraps it with
        // dropArguments(h, paramCount-2, Long, Long) — the trailing 2 Longs are
        // the bootstrap's internal key and are dropped before the call. So the
        // target method's descriptor may be the indy descriptor with the last 2
        // params removed (e.g. (JJ)[String -> ()[String for y.O()).
        Value found = null;
        boolean ambiguous = false;
        for (ClassNode c : classes.values()) {
            for (ClassNode.MethodNode m : c.methods) {
                if (m == null || !m.isStatic() || m.insns == null) {
                    continue;
                }
                // Match the direct decryptor (same descriptor) or the
                // dropArguments target (last 2 params removed).
                Value[] callArgs;
                if (m.desc.equals(indyDesc)) {
                    callArgs = args;
                } else {
                    String target = dropTwo(indyDesc);
                    if (target == null || !m.desc.equals(target)) {
                        continue;
                    }
                    callArgs = dropTwoArgs(args);
                }
                Value r;
                try {
                    r = interp.call(c.thisName, m.name, m.desc, callArgs);
                } catch (Throwable t) {
                    continue;
                }
                if (r == null || !isPlausible(r)) {
                    continue;
                }
                if (found != null && !sameValue(found, r)) {
                    ambiguous = true;
                    break;
                }
                found = r;
            }
            if (ambiguous) {
                break;
            }
        }
        return ambiguous ? null : found;
    }

    /** {@code (P1..Pn)R -> (P1..P(n-2))R}, or null if fewer than 2 params. */
    private static String dropTwo(String desc) {
        int i = desc.indexOf('(');
        int end = desc.indexOf(')', i);
        if (i < 0 || end < 0) {
            return null;
        }
        String[] params = com.fulljdeobf.vm.ConstEval.paramTypes(desc);
        if (params.length < 2) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        sb.append('(');
        for (int j = 0; j < params.length - 2; j++) {
            sb.append(params[j]);
        }
        sb.append(')').append(desc.substring(end + 1));
        return sb.toString();
    }

    /** Drop the last 2 dynamic args (the bootstrap key Longs). */
    private static Value[] dropTwoArgs(Value[] args) {
        if (args == null || args.length < 2) {
            return args;
        }
        Value[] out = new Value[args.length - 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = args[i];
        }
        return out;
    }

    private static boolean sameValue(Value a, Value b) {
        if (a == null || b == null || a.type != b.type) {
            return false;
        }
        if (a.type == Value.REF) {
            if (a.ref instanceof String && b.ref instanceof String) {
                return a.ref.equals(b.ref);
            }
            return a.ref == b.ref;
        }
        return a.raw == b.raw;
    }

    private static boolean isPlausible(Value v) {
        if (v == null) {
            return false;
        }
        if (v.isNull()) {
            return true; // aconst_null is a valid fold target
        }
        if (v.isString()) {
            String s = v.asString();
            if (s.isEmpty()) {
                return true;
            }
            int bad = 0;
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c < 0x20 && c != '\t' && c != '\n' && c != '\r') {
                    bad++;
                } else if (c >= 0x7F && c <= 0x9F) {
                    bad++;
                }
            }
            return bad * 10 <= s.length() * 2;
        }
        return v.isConstant();
    }

    /** Build the ldc / array-construction nodes for a constant of type {@code ret}. */
    public static AbstractInsnNode[] constNodes(String ret, Value v) {
        if (v == null) {
            return null;
        }
        if (v.isNull()) {
            return new AbstractInsnNode[]{new AbstractInsnNode.Insn(Opcodes.ACONST_NULL)};
        }
        if (v.isString()) {
            return new AbstractInsnNode[]{
                    new AbstractInsnNode.LdcInsn(Opcodes.LDC, v.asString())};
        }
        if (v.isInt()) {
            return new AbstractInsnNode[]{ldcScalar(v.asInt())};
        }
        if (v.isLong()) {
            return new AbstractInsnNode[]{
                    new AbstractInsnNode.LdcInsn(Opcodes.LDC2_W, Long.valueOf(v.asLong()))};
        }
        if (v.isFloat()) {
            return new AbstractInsnNode[]{
                    new AbstractInsnNode.LdcInsn(Opcodes.LDC, Float.valueOf(v.asFloat()))};
        }
        if (v.isDouble()) {
            return new AbstractInsnNode[]{
                    new AbstractInsnNode.LdcInsn(Opcodes.LDC2_W, Double.valueOf(v.asDouble()))};
        }
        if (v.ref instanceof Interpreter.Arr) {
            return arrayNodes(ret, (Interpreter.Arr) v.ref);
        }
        return null;
    }

    private static AbstractInsnNode ldcScalar(int x) {
        if (x >= -1 && x <= 5) {
            return new AbstractInsnNode.Insn(Opcodes.ICONST_0 + x);
        }
        if (x >= Byte.MIN_VALUE && x <= Byte.MAX_VALUE) {
            return new AbstractInsnNode.IntInsn(Opcodes.BIPUSH, x);
        }
        if (x >= Short.MIN_VALUE && x <= Short.MAX_VALUE) {
            return new AbstractInsnNode.IntInsn(Opcodes.SIPUSH, x);
        }
        return new AbstractInsnNode.LdcInsn(Opcodes.LDC, Integer.valueOf(x));
    }

    /** Emit array-construction bytecode for a constant array of type {@code ret}. */
    private static AbstractInsnNode[] arrayNodes(String ret, Interpreter.Arr arr) {
        if (arr == null || arr.length < 0) {
            return null;
        }
        String comp = componentType(ret); // "Ljava/lang/String;" / "I" / ...
        if (comp == null) {
            switch (arr.elem) {
                case "B": comp = "B"; break;
                case "C": comp = "C"; break;
                case "S": comp = "S"; break;
                case "I": comp = "I"; break;
                case "J": comp = "J"; break;
                case "F": comp = "F"; break;
                case "D": comp = "D"; break;
                default: comp = "Ljava/lang/Object;"; break;
            }
        }
        List<AbstractInsnNode> out = new ArrayList<AbstractInsnNode>();
        out.add(ldcScalar(arr.length));
        if (isPrimitiveComp(comp)) {
            out.add(new AbstractInsnNode.IntInsn(Opcodes.NEWARRAY, newarrayOperand(comp)));
            for (int i = 0; i < arr.length; i++) {
                if (i > 0) {
                    out.add(new AbstractInsnNode.Insn(Opcodes.DUP));
                }
                out.add(ldcScalar(i));
                AbstractInsnNode[] ev = constNodes(elemDesc(comp), elemValue(arr, i));
                if (ev == null || ev.length != 1) {
                    return null;
                }
                out.add(ev[0]);
                out.add(new AbstractInsnNode.Insn(aastoreOp(comp)));
            }
        } else {
            out.add(new AbstractInsnNode.TypeInsn(Opcodes.ANEWARRAY, compName(comp)));
            for (int i = 0; i < arr.length; i++) {
                if (i > 0) {
                    out.add(new AbstractInsnNode.Insn(Opcodes.DUP));
                }
                out.add(ldcScalar(i));
                Value e = elemValue(arr, i);
                AbstractInsnNode[] ev;
                if (e.ref instanceof Interpreter.Arr) {
                    ev = arrayNodes(comp, (Interpreter.Arr) e.ref);
                } else {
                    ev = constNodes(elemDesc(comp), e);
                }
                if (ev == null || ev.length != 1) {
                    return null;
                }
                out.add(ev[0]);
                out.add(new AbstractInsnNode.Insn(Opcodes.AASTORE));
            }
        }
        return out.toArray(new AbstractInsnNode[0]);
    }

    /** The component type of a descriptor like {@code [Ljava/lang/String;}. */
    private static String componentType(String desc) {
        if (desc == null || !desc.startsWith("[") || desc.length() < 2) {
            return null;
        }
        return desc.substring(1);
    }

    private static boolean isPrimitiveComp(String comp) {
        return comp != null && comp.length() == 1
                && "IJFDBCSZ".indexOf(comp.charAt(0)) >= 0;
    }

    private static int newarrayOperand(String comp) {
        switch (comp) {
            case "Z": return 4; // T_BOOLEAN
            case "C": return 5; // T_CHAR
            case "F": return 6; // T_FLOAT
            case "D": return 7; // T_DOUBLE
            case "B": return 8; // T_BYTE
            case "S": return 9; // T_SHORT
            case "I": return 10; // T_INT
            case "J": return 11; // T_LONG
            default: return 10;
        }
    }

    private static String compName(String comp) {
        if (comp.startsWith("L") && comp.endsWith(";")) {
            return comp.substring(1, comp.length() - 1);
        }
        if (comp.startsWith("[")) {
            return comp; // nested array: ANEWARRAY accepts a descriptor
        }
        return "java/lang/Object";
    }

    /** The element descriptor used to emit a single element constant. */
    private static String elemDesc(String comp) {
        if (comp != null && comp.length() == 1 && "IJFDBCSZ".indexOf(comp.charAt(0)) >= 0) {
            return comp;
        }
        return "L";
    }

    private static int aastoreOp(String comp) {
        if (comp != null && comp.length() == 1) {
            switch (comp) {
                case "B": return Opcodes.BASTORE;
                case "C": return Opcodes.CASTORE;
                case "S": return Opcodes.SASTORE;
                case "I": return Opcodes.IASTORE;
                case "J": return Opcodes.LASTORE;
                case "F": return Opcodes.FASTORE;
                case "D": return Opcodes.DASTORE;
                default: return Opcodes.AASTORE;
            }
        }
        return Opcodes.AASTORE;
    }

    private static Value elemValue(Interpreter.Arr arr, int i) {
        switch (arr.elem) {
            case "B": return Value.of(((byte[]) arr.data)[i]);
            case "C": return Value.of(((char[]) arr.data)[i]);
            case "S": return Value.of(((short[]) arr.data)[i]);
            case "I": return Value.of(((int[]) arr.data)[i]);
            case "J": return Value.of(((long[]) arr.data)[i]);
            case "F": return Value.of(((float[]) arr.data)[i]);
            case "D": return Value.of(((double[]) arr.data)[i]);
            default: {
                Value[] d = (Value[]) arr.data;
                return d[i] == null ? Value.ref(null) : d[i];
            }
        }
    }

    private static void classify(String ret, Value v, int[] stats) {
        if (v == null) {
            return;
        }
        if (v.isString()) {
            bump(stats, INDY_STRINGS);
        } else if (v.isInt()) {
            bump(stats, INDY_INTS);
        } else if (v.isLong()) {
            bump(stats, INDY_LONGS);
        } else if (v.ref instanceof Interpreter.Arr) {
            bump(stats, INDY_ARRAYS);
        }
    }

    private static void bump(int[] stats, int idx) {
        if (stats != null && idx >= 0 && idx < stats.length) {
            stats[idx]++;
        }
    }

    /** Stable site key for reflection capture lookup. */
    public static String siteKey(ClassNode cn, AbstractInsnNode.InvokeDynamicInsn id,
                                 Value[] args) {
        StringBuilder sb = new StringBuilder();
        sb.append(cn == null ? "?" : cn.thisName).append('#');
        sb.append(id.name).append(id.desc).append('(');
        if (args != null) {
            for (Value a : args) {
                sb.append(a).append(';');
            }
        }
        sb.append(')');
        return sb.toString();
    }

    /**
     * Collect every {@code invokedynamic} site whose dynamic arguments are all
     * constant, for the reflection-capture fallback. Each site carries the
     * bootstrap reference (owner.name.desc) so the subprocess can invoke it
     * exactly as the JVM would.
     */
    public static java.util.List<com.fulljdeobf.dyn.BootstrapDump.Site> collectSites(
            java.util.Map<String, ClassNode> classes, ConstEval eval) {
        java.util.List<com.fulljdeobf.dyn.BootstrapDump.Site> out =
                new java.util.ArrayList<com.fulljdeobf.dyn.BootstrapDump.Site>();
        if (classes == null || eval == null) {
            return out;
        }
        for (ClassNode cn : classes.values()) {
            if (cn == null || cn.bootstrapMethods == null || cn.bootstrapMethods.isEmpty()) {
                continue;
            }
            for (ClassNode.MethodNode m : cn.methods) {
                if (m == null || m.insns == null) {
                    continue;
                }
                for (AbstractInsnNode n : m.insns.instructions()) {
                    if (n.opcode != Opcodes.INVOKEDYNAMIC) {
                        continue;
                    }
                    AbstractInsnNode.InvokeDynamicInsn id =
                            (AbstractInsnNode.InvokeDynamicInsn) n;
                    if (id.name.startsWith("makeConcat")) {
                        continue;
                    }
                    String ret = returnDesc(id.desc);
                    if (ret.equals("V")) {
                        continue;
                    }
                    Value[] args = eval.constantArgs(n, id.desc);
                    if (args == null) {
                        continue;
                    }
                    if (id.bsmIndex < 0 || id.bsmIndex >= cn.bootstrapMethods.size()) {
                        continue;
                    }
                    ClassNode.BootstrapMethod bm = cn.bootstrapMethods.get(id.bsmIndex);
                    if (bm == null || bm.owner == null || bm.name == null) {
                        continue;
                    }
                    out.add(new com.fulljdeobf.dyn.BootstrapDump.Site(
                            siteKey(cn, id, args), cn.thisName, id.name, id.desc,
                            bm.owner + "." + bm.name + "." + bm.desc, args));
                }
            }
        }
        return out;
    }

    static String returnDesc(String methodDesc) {
        return methodDesc.substring(methodDesc.indexOf(')') + 1);
    }
}
