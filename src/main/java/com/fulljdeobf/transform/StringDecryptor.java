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
 * Global string / constant deobfuscation, obfuscator-agnostic.
 *
 * <p>Three strategies, iterated to a fixed point (decryptors can cascade):
 * <ol>
 *   <li><b>Static field folding (cross-class)</b> — every {@code getstatic} of
 *       a field whose value the {@link Interpreter} resolved to a constant is
 *       replaced with the literal. Because {@link Interpreter#statics} runs
 *       {@code <clinit>} through the interpreter (which inlines other classes'
 *       decryptors), this folds ZKM's {@code jsr}/{@code ret} chunk decryptors,
 *       DES / XOR loops, Allatori constant builders, etc.</li>
 *   <li><b>Call-site folding</b> — any {@code invokestatic} of an application
 *       method whose arguments are all proven constants and whose result the
 *       interpreter folds to a constant is replaced by the literal. This is
 *       the "dynamic VM" path: the decryptor is executed symbolically, never
 *       pattern-matched.</li>
 *   <li><b>JDK constant folding</b> — the interpreter delegates unmodeled JDK
 *       methods to the real JVM (charsets, crypto, reflection), so JDK-native
 *       semantics are exact.</li>
 * </ol>
 */
public final class StringDecryptor {

    private StringDecryptor() {
    }

    /** Apply to one class; returns the number of instructions rewritten. */
    public static int transform(ClassNode cn, Interpreter interp, ConstEval eval,
                                Map<String, Value> callCache) {
        int total = 0;
        for (int round = 0; round < 6; round++) {
            int changed = foldStatics(cn, interp);
            changed += foldCallSites(cn, interp, eval, callCache);
            changed += foldMethodCalls(cn, interp);
            if (changed == 0) {
                break;
            }
            total += changed;
        }
        return total;
    }

    // ------------------------------------------------------------------
    // Strategy 3: whole-method symbolic execution with a call-site observer.
    // The interpreter runs the method; every executed invokestatic is observed
    // with its *actually computed* arguments and result. This folds call sites
    // whose arguments are arithmetic expressions / local-derived, not just
    // adjacent constants — the strongest, most general path.
    // ------------------------------------------------------------------

    private static int foldMethodCalls(final ClassNode cn, final Interpreter interp) {
        int changed = 0;
        for (final ClassNode.MethodNode m : cn.methods) {
            if (!m.isStatic() || m.insns == null) {
                continue;
            }
            final Map<AbstractInsnNode, AbstractInsnNode> repl =
                    new java.util.LinkedHashMap<AbstractInsnNode, AbstractInsnNode>();
            final List<AbstractInsnNode> drops = new ArrayList<AbstractInsnNode>();
            interp.setObserver(new Interpreter.CallObserver() {
                public void call(AbstractInsnNode.MethodInsn mi, Value recv,
                                 Value[] args, Value result) {
                    if (mi.opcode != Opcodes.INVOKESTATIC || mi.name.equals("<init>")
                            || isJdk(mi.owner)) {
                        return;
                    }
                    char ret = returnType(mi.desc);
                    if (ret == 'V') {
                        return;
                    }
                    Object c = constOf(result);
                    if (c == null) {
                        return;
                    }
                    if (!m.insns.instructions().contains(mi)) {
                        return; // a call inside an inlined helper, not ours
                    }
                    if (!repl.containsKey(mi)) {
                        repl.put(mi, ldc(ret, c));
                        AbstractInsnNode next = ConstEval.skipPseudo(mi.next);
                        int slots = (ret == 'J' || ret == 'D') ? 2 : 1;
                        if (next != null
                                && next.opcode == (slots == 2 ? Opcodes.POP2 : Opcodes.POP)) {
                            drops.add(next);
                        }
                    }
                }
            });
            try {
                interp.run(m);
            } finally {
                interp.setObserver(null);
            }
            for (Map.Entry<AbstractInsnNode, AbstractInsnNode> r : repl.entrySet()) {
                AbstractInsnNode call = r.getKey();
                if (call.opcode == Opcodes.INVOKESTATIC) {
                    m.insns.set(call, r.getValue());
                    changed++;
                }
            }
            for (AbstractInsnNode d : drops) {
                if (m.insns.removeIfLinked(d)) {
                    changed++;
                }
            }
        }
        return changed;
    }

    // ------------------------------------------------------------------
    // Strategy 1: getstatic -> ldc (cross-class constant fields)
    // ------------------------------------------------------------------

    private static int foldStatics(ClassNode cn, Interpreter interp) {
        int changed = 0;
        for (ClassNode.MethodNode m : cn.methods) {
            if (m.insns == null) {
                continue;
            }
            boolean inClinit = "<clinit>".equals(m.name);
            // In <clinit>, a getstatic of our own field is only safe to fold
            // if the field was assigned before it and is not reassigned after.
            Map<String, Integer> lastPut = inClinit ? lastPutstatic(m) : null;
            List<Object[]> repl = new ArrayList<Object[]>();
            for (AbstractInsnNode n : m.insns.instructions()) {
                if (n.opcode != Opcodes.GETSTATIC) {
                    continue;
                }
                AbstractInsnNode.FieldInsn f = (AbstractInsnNode.FieldInsn) n;
                if (inClinit && f.owner.equals(cn.thisName)) {
                    Integer p = lastPut.get(f.name);
                    if (p == null || p >= m.insns.instructions().indexOf(n)) {
                        continue;
                    }
                }
                Value v = interp.statics(f.owner).get(f.name);
                Object c = constOf(v);
                if (c == null) {
                    continue;
                }
                repl.add(new Object[]{n, ldc(c)});
            }
            for (Object[] r : repl) {
                m.insns.set((AbstractInsnNode) r[0], (AbstractInsnNode) r[1]);
                changed++;
            }
        }
        return changed;
    }

    /** Map field name -> index of its last PUTSTATIC in the method. */
    private static Map<String, Integer> lastPutstatic(ClassNode.MethodNode m) {
        Map<String, Integer> out = new java.util.HashMap<String, Integer>();
        List<AbstractInsnNode> insns = m.insns.instructions();
        for (int i = 0; i < insns.size(); i++) {
            AbstractInsnNode n = insns.get(i);
            if (n.opcode == Opcodes.PUTSTATIC) {
                out.put(((AbstractInsnNode.FieldInsn) n).name, i);
            }
        }
        return out;
    }

    // ------------------------------------------------------------------
    // Strategy 2: invokestatic decryptor(args) -> ldc (dynamic VM)
    // ------------------------------------------------------------------

    private static int foldCallSites(ClassNode cn, Interpreter interp, ConstEval eval,
                                     Map<String, Value> callCache) {
        int changed = 0;
        for (ClassNode.MethodNode m : cn.methods) {
            if (m.insns == null) {
                continue;
            }
            List<Object[]> repl = new ArrayList<Object[]>();
            List<AbstractInsnNode> drops = new ArrayList<AbstractInsnNode>();
            for (AbstractInsnNode n : m.insns.instructions()) {
                if (n.opcode != Opcodes.INVOKESTATIC) {
                    continue;
                }
                AbstractInsnNode.MethodInsn mi = (AbstractInsnNode.MethodInsn) n;
                if (mi.name.equals("<init>") || isJdk(mi.owner)) {
                    continue;
                }
                char ret = returnType(mi.desc);
                if (ret == 'V') {
                    continue;
                }
                Value[] args = eval.constantArgs(n, mi.desc);
                if (args == null) {
                    continue;
                }
                Value result = foldCall(interp, callCache, mi, args);
                Object c = constOf(result);
                if (c == null) {
                    continue;
                }
                repl.add(new Object[]{n, ldc(ret, c)});
                // If the returned value was discarded (POP/POP2), drop it.
                AbstractInsnNode next = ConstEval.skipPseudo(n.next);
                int slots = (ret == 'J' || ret == 'D') ? 2 : 1;
                if (next != null && next.opcode == (slots == 2 ? Opcodes.POP2 : Opcodes.POP)) {
                    drops.add(next);
                }
            }
            for (Object[] r : repl) {
                m.insns.set((AbstractInsnNode) r[0], (AbstractInsnNode) r[1]);
                changed++;
            }
            for (AbstractInsnNode d : drops) {
                if (m.insns.removeIfLinked(d)) {
                    changed++;
                }
            }
        }
        return changed;
    }

    private static Value foldCall(Interpreter interp, Map<String, Value> cache,
                                  AbstractInsnNode.MethodInsn mi, Value[] args) {
        StringBuilder key = new StringBuilder();
        key.append(mi.owner).append('.').append(mi.name).append(mi.desc).append('(');
        for (Value a : args) {
            key.append(a).append(';');
        }
        key.append(')');
        String k = key.toString();
        Value v = cache.get(k);
        if (v == null && !cache.containsKey(k)) {
            v = interp.call(mi.owner, mi.name, mi.desc, args);
            cache.put(k, v);
        }
        return v;
    }

    // ------------------------------------------------------------------

    private static boolean isJdk(String owner) {
        return owner.startsWith("java/") || owner.startsWith("javax/")
                || owner.startsWith("sun/") || owner.startsWith("jdk/")
                || owner.startsWith("com/sun/") || owner.startsWith("jdk/internal/");
    }

    private static Object constOf(Value v) {
        if (v == null) {
            return null;
        }
        if (v.isString()) {
            String s = v.asString();
            if (!isPlausibleString(s)) {
                return null; // likely a mis-simulated decryptor result
            }
            return s;
        }
        if (v.isInt()) {
            return Integer.valueOf(v.asInt());
        }
        if (v.isLong()) {
            return Long.valueOf(v.asLong());
        }
        if (v.isFloat()) {
            return Float.valueOf(v.asFloat());
        }
        if (v.isDouble()) {
            return Double.valueOf(v.asDouble());
        }
        return null;
    }

    /**
     * A folded string must look like a real Java string literal, i.e. mostly
     * printable characters. A static decryptor whose symbolic execution
     * produced garbage (control chars, stray high bytes) is almost always a
     * mis-simulated routine — folding it would corrupt the program. Keep such
     * call sites untouched.
     */
    private static boolean isPlausibleString(String s) {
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
        return bad * 10 <= s.length() * 2; // allow up to 20% control chars
    }

    /** Build the right ldc node for a constant of the field's own type. */
    private static AbstractInsnNode ldc(Object c) {
        if (c instanceof Long || c instanceof Double) {
            return new AbstractInsnNode.LdcInsn(Opcodes.LDC2_W, c);
        }
        return new AbstractInsnNode.LdcInsn(Opcodes.LDC, c);
    }

    /** Build the ldc node matching the method's return type. */
    private static AbstractInsnNode ldc(char ret, Object c) {
        return ldc(c);
    }

    private static char returnType(String desc) {
        return desc.charAt(desc.indexOf(')') + 1);
    }
}
