package com.fulljdeobf.transform;

import com.fullasm.asm.AbstractInsnNode;
import com.fullasm.asm.InsnList;
import com.fullasm.asm.Opcodes;
import com.fullasm.classfile.ClassNode;
import com.fulljdeobf.vm.AbsVal;
import com.fulljdeobf.vm.Cfg;
import com.fulljdeobf.vm.CfgInterpreter;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/**
 * Algebraic simplification and constant folding over the results of the
 * instruction-level abstract interpreter ({@link CfgInterpreter}).
 *
 * <p>Two families of rules, all stack-safe and verifier-type preserving:
 *
 * <ul>
 *   <li><b>Constant folding</b> — a binary/unary arithmetic or comparison
 *       instruction whose two/one operands are produced by immediately
 *       preceding constant pushes is replaced by a single constant literal.
 *       The operand-producing instructions are removed together with the
 *       operation, so the operand stack is balanced exactly as before.</li>
 *   <li><b>Algebraic identities</b> — {@code x+0}, {@code x*1}, {@code x<<0},
 *       {@code x|0}, {@code x&-1}, {@code x*2^n → x<<n}, {@code x*-1 → ineg},
 *       {@code x%1 → 0}, absorbing rules ({@code x*0}, {@code x&0},
 *       {@code x|-1}) and round-trip conversions ({@code i2l;l2i},
 *       {@code i2d;d2i}, {@code ineg;ineg}, {@code lneg;lneg},
 *       {@code i2b;i2b}, …).</li>
 * </ul>
 *
 * <p>Every rewrite keeps the verification types on the operand stack
 * unchanged, so the original {@code StackMapTable} frames remain valid; no
 * frame recomputation is needed. Float/double identities are intentionally
 * avoided (they are not exact around {@code -0.0}/{@code NaN}).
 */
public final class ArithmeticSimplifier {

    public static final int CONST_FOLDED = 0;
    public static final int ALGEBRAIC = 1;
    public static final int STAT_COUNT = 2;

    private ArithmeticSimplifier() {
    }

    /** Apply to one class; returns the number of instructions rewritten. */
    public static int transform(ClassNode cn, CfgInterpreter ci, int[] stats) {
        int total = 0;
        for (ClassNode.MethodNode m : cn.methods) {
            if (m == null || m.insns == null || !m.hasCode()) {
                continue;
            }
            total += transformMethod(cn, m, ci, stats);
        }
        return total;
    }

    private static int transformMethod(ClassNode cn, ClassNode.MethodNode m,
                                       CfgInterpreter ci, int[] stats) {
        CfgInterpreter.Analysis a = ci.analyze(cn, m);
        if (a == null || !a.valid || a.cfg == null) {
            return 0;
        }
        InsnList insns = m.insns;
        List<AbstractInsnNode> nodes = insns.instructions();
        Set<AbstractInsnNode> consumed = Collections.newSetFromMap(
                new IdentityHashMap<AbstractInsnNode, Boolean>());
        int total = 0;

        for (AbstractInsnNode n : nodes) {
            if (n.prev == null || n.next == null || consumed.contains(n)) {
                continue;
            }
            if (!isReachable(a, n)) {
                continue;
            }
            int op = n.opcode;
            int folded = foldConstant(insns, nodes, n, op, a, consumed, stats);
            if (folded > 0) {
                total += folded;
                continue;
            }
            int alg = foldAlgebraic(insns, m, n, op, a, consumed, stats);
            if (alg > 0) {
                total += alg;
            }
        }
        return total;
    }

    private static boolean isReachable(CfgInterpreter.Analysis a, AbstractInsnNode n) {
        Cfg.Block b = a.cfg.blockOf(n);
        return b != null && a.reachable(b);
    }

    // ==================================================================
    // Constant folding
    // ==================================================================

    private static int foldConstant(InsnList insns, List<AbstractInsnNode> nodes,
                                    AbstractInsnNode n, int op,
                                    CfgInterpreter.Analysis a,
                                    Set<AbstractInsnNode> consumed, int[] stats) {
        if (!isFoldableOp(op)) {
            return 0;
        }
        AbsVal r = a.resultOf(n);
        if (r == null || !isPrimConst(r)) {
            return 0;
        }
        AbstractInsnNode p1 = prevRealSkippingLines(n, nodes);
        if (p1 == null || consumed.contains(p1)) {
            return 0;
        }
        AbsVal v1 = pushConst(p1);
        if (v1 == null) {
            return 0;
        }
        if (isUnary(op)) {
            if (!insns.removeIfLinked(p1) || !insns.removeIfLinked(n)) {
                return 0;
            }
            insns.insertBefore(p1, ldc(r));
            consumed.add(p1);
            consumed.add(n);
            bump(stats, CONST_FOLDED);
            return 1;
        }
        // binary / comparison
        AbstractInsnNode p0 = prevRealSkippingLines(p1, nodes);
        if (p0 == null || consumed.contains(p0)) {
            return 0;
        }
        AbsVal v0 = pushConst(p0);
        if (v0 == null) {
            return 0;
        }
        // The abstract result must be consistent with the two literal operands.
        if (!operandMatches(op, v0, v1)) {
            return 0;
        }
        if (!insns.removeIfLinked(p0) || !insns.removeIfLinked(p1)
                || !insns.removeIfLinked(n)) {
            return 0;
        }
        insns.insertBefore(p0, ldc(r));
        consumed.add(p0);
        consumed.add(p1);
        consumed.add(n);
        bump(stats, CONST_FOLDED);
        return 1;
    }

    private static boolean isFoldableOp(int op) {
        switch (op) {
            case Opcodes.IADD: case Opcodes.ISUB: case Opcodes.IMUL: case Opcodes.IDIV:
            case Opcodes.IREM: case Opcodes.ISHL: case Opcodes.ISHR: case Opcodes.IUSHR:
            case Opcodes.IAND: case Opcodes.IOR: case Opcodes.IXOR:
            case Opcodes.LADD: case Opcodes.LSUB: case Opcodes.LMUL: case Opcodes.LDIV:
            case Opcodes.LREM: case Opcodes.LSHL: case Opcodes.LSHR: case Opcodes.LUSHR:
            case Opcodes.LAND: case Opcodes.LOR: case Opcodes.LXOR:
            case Opcodes.FADD: case Opcodes.FSUB: case Opcodes.FMUL: case Opcodes.FDIV:
            case Opcodes.FREM:
            case Opcodes.DADD: case Opcodes.DSUB: case Opcodes.DMUL: case Opcodes.DDIV:
            case Opcodes.DREM:
            case Opcodes.LCMP: case Opcodes.FCMPL: case Opcodes.FCMPG:
            case Opcodes.DCMPL: case Opcodes.DCMPG:
                return true;
            case Opcodes.INEG: case Opcodes.LNEG: case Opcodes.FNEG: case Opcodes.DNEG:
            case Opcodes.I2L: case Opcodes.I2F: case Opcodes.I2D:
            case Opcodes.L2I: case Opcodes.L2F: case Opcodes.L2D:
            case Opcodes.F2I: case Opcodes.F2L: case Opcodes.F2D:
            case Opcodes.D2I: case Opcodes.D2L: case Opcodes.D2F:
            case Opcodes.I2B: case Opcodes.I2C: case Opcodes.I2S:
                return true;
            default:
                return false;
        }
    }

    private static boolean isUnary(int op) {
        switch (op) {
            case Opcodes.INEG: case Opcodes.LNEG: case Opcodes.FNEG: case Opcodes.DNEG:
            case Opcodes.I2L: case Opcodes.I2F: case Opcodes.I2D:
            case Opcodes.L2I: case Opcodes.L2F: case Opcodes.L2D:
            case Opcodes.F2I: case Opcodes.F2L: case Opcodes.F2D:
            case Opcodes.D2I: case Opcodes.D2L: case Opcodes.D2F:
            case Opcodes.I2B: case Opcodes.I2C: case Opcodes.I2S:
                return true;
            default:
                return false;
        }
    }

    /** The literal operand kinds accepted by each operation. */
    private static boolean operandMatches(int op, AbsVal v0, AbsVal v1) {
        switch (op) {
            case Opcodes.IADD: case Opcodes.ISUB: case Opcodes.IMUL: case Opcodes.IDIV:
            case Opcodes.IREM: case Opcodes.IAND: case Opcodes.IOR: case Opcodes.IXOR:
                return v0.isInt() && v1.isInt();
            case Opcodes.ISHL: case Opcodes.ISHR: case Opcodes.IUSHR:
                return v0.isInt() && v1.isInt();
            case Opcodes.LADD: case Opcodes.LSUB: case Opcodes.LMUL: case Opcodes.LDIV:
            case Opcodes.LREM: case Opcodes.LAND: case Opcodes.LOR: case Opcodes.LXOR:
                return v0.isLong() && v1.isLong();
            case Opcodes.LSHL: case Opcodes.LSHR: case Opcodes.LUSHR:
                return v0.isLong() && v1.isInt();
            case Opcodes.FADD: case Opcodes.FSUB: case Opcodes.FMUL: case Opcodes.FDIV:
            case Opcodes.FREM:
                return v0.isFloat() && v1.isFloat();
            case Opcodes.DADD: case Opcodes.DSUB: case Opcodes.DMUL: case Opcodes.DDIV:
            case Opcodes.DREM:
                return v0.isDouble() && v1.isDouble();
            case Opcodes.LCMP:
                return v0.isLong() && v1.isLong();
            case Opcodes.FCMPL: case Opcodes.FCMPG:
                return v0.isFloat() && v1.isFloat();
            case Opcodes.DCMPL: case Opcodes.DCMPG:
                return v0.isDouble() && v1.isDouble();
            default:
                return false;
        }
    }

    private static boolean isPrimConst(AbsVal v) {
        return v != null && v.isConstant() && v.kind != AbsVal.REF;
    }

    // ==================================================================
    // Algebraic identities
    // ==================================================================

    private static int foldAlgebraic(InsnList insns, ClassNode.MethodNode m,
                                     AbstractInsnNode n, int op,
                                     CfgInterpreter.Analysis a,
                                     Set<AbstractInsnNode> consumed, int[] stats) {
        switch (op) {
            case Opcodes.IADD: case Opcodes.ISUB: case Opcodes.IMUL: case Opcodes.IDIV:
            case Opcodes.IREM: case Opcodes.ISHL: case Opcodes.ISHR: case Opcodes.IUSHR:
            case Opcodes.IAND: case Opcodes.IOR: case Opcodes.IXOR:
                return intIdentity(insns, m, n, op, a, consumed, stats);
            case Opcodes.LADD: case Opcodes.LSUB: case Opcodes.LMUL: case Opcodes.LDIV:
            case Opcodes.LREM: case Opcodes.LSHL: case Opcodes.LSHR: case Opcodes.LUSHR:
            case Opcodes.LAND: case Opcodes.LOR: case Opcodes.LXOR:
                return longIdentity(insns, m, n, op, a, consumed, stats);
            case Opcodes.I2L: case Opcodes.I2D:
                return roundTrip(insns, m, n, op, a, consumed, stats);
            case Opcodes.INEG:
                return negNeg(insns, m, n, op, a, consumed, stats, Opcodes.INEG, Opcodes.INEG);
            case Opcodes.LNEG:
                return negNeg(insns, m, n, op, a, consumed, stats, Opcodes.LNEG, Opcodes.LNEG);
            case Opcodes.I2B: case Opcodes.I2C: case Opcodes.I2S:
                return duplicateNarrow(insns, m, n, op, a, consumed, stats);
            default:
                return 0;
        }
    }

    private static int intIdentity(InsnList insns, ClassNode.MethodNode m,
                                   AbstractInsnNode n, int op,
                                   CfgInterpreter.Analysis a,
                                   Set<AbstractInsnNode> consumed, int[] stats) {
        AbstractInsnNode p = prevRealSkippingLines(n, insns.instructions());
        if (p == null || consumed.contains(p)) {
            return 0;
        }
        AbsVal c = pushConst(p);
        if (c == null || !c.isInt() || !c.hasConst) {
            return 0;
        }
        int k = c.asInt();
        boolean identity = false;
        switch (op) {
            case Opcodes.IADD: case Opcodes.ISUB: case Opcodes.IOR: case Opcodes.IXOR:
                identity = k == 0;
                break;
            case Opcodes.IMUL: case Opcodes.IDIV:
                identity = k == 1;
                break;
            case Opcodes.IAND:
                identity = k == -1;
                break;
            case Opcodes.ISHL: case Opcodes.ISHR: case Opcodes.IUSHR:
                identity = (k & 31) == 0;
                break;
            default:
                break;
        }
        if (identity) {
            if (insns.removeIfLinked(p) && insns.removeIfLinked(n)) {
                consumed.add(p);
                consumed.add(n);
                bump(stats, ALGEBRAIC);
                return 1;
            }
            return 0;
        }
        // absorbing: x op c == constant
        boolean absorb = false;
        int constV = 0;
        switch (op) {
            case Opcodes.IMUL: case Opcodes.IAND:
                absorb = k == 0;
                constV = 0;
                break;
            case Opcodes.IREM:
                absorb = k == 1 || k == -1;
                constV = 0;
                break;
            case Opcodes.IOR:
                absorb = k == -1;
                constV = -1;
                break;
            default:
                break;
        }
        if (absorb) {
            insns.set(p, new AbstractInsnNode.Insn(Opcodes.POP));
            insns.set(n, ldc(AbsVal.intVal(constV)));
            consumed.add(p);
            consumed.add(n);
            bump(stats, ALGEBRAIC);
            return 1;
        }
        // x * -1 -> ineg
        if (op == Opcodes.IMUL && k == -1) {
            if (insns.removeIfLinked(p)) {
                insns.set(n, new AbstractInsnNode.Insn(Opcodes.INEG));
                consumed.add(p);
                consumed.add(n);
                bump(stats, ALGEBRAIC);
                return 1;
            }
            return 0;
        }
        // x * 2^n -> x << n
        if (op == Opcodes.IMUL && k > 0 && (k & (k - 1)) == 0) {
            int shift = Integer.numberOfTrailingZeros(k);
            insns.set(p, ldc(AbsVal.intVal(shift)));
            insns.set(n, new AbstractInsnNode.Insn(Opcodes.ISHL));
            consumed.add(p);
            consumed.add(n);
            bump(stats, ALGEBRAIC);
            return 1;
        }
        return 0;
    }

    private static int longIdentity(InsnList insns, ClassNode.MethodNode m,
                                    AbstractInsnNode n, int op,
                                    CfgInterpreter.Analysis a,
                                    Set<AbstractInsnNode> consumed, int[] stats) {
        AbstractInsnNode p = prevRealSkippingLines(n, insns.instructions());
        if (p == null || consumed.contains(p)) {
            return 0;
        }
        AbsVal c = pushConst(p);
        if (c == null || !c.hasConst) {
            return 0;
        }
        boolean isShift = op == Opcodes.LSHL || op == Opcodes.LSHR || op == Opcodes.LUSHR;
        if (isShift) {
            if (!c.isInt()) {
                return 0;
            }
            int k = c.asInt();
            if ((k & 63) == 0) {
                if (insns.removeIfLinked(p) && insns.removeIfLinked(n)) {
                    consumed.add(p);
                    consumed.add(n);
                    bump(stats, ALGEBRAIC);
                    return 1;
                }
                return 0;
            }
            return 0;
        }
        if (!c.isLong()) {
            return 0;
        }
        long k = c.asLong();
        boolean identity = false;
        switch (op) {
            case Opcodes.LADD: case Opcodes.LSUB: case Opcodes.LOR: case Opcodes.LXOR:
                identity = k == 0L;
                break;
            case Opcodes.LMUL: case Opcodes.LDIV:
                identity = k == 1L;
                break;
            case Opcodes.LAND:
                identity = k == -1L;
                break;
            default:
                break;
        }
        if (identity) {
            if (insns.removeIfLinked(p) && insns.removeIfLinked(n)) {
                consumed.add(p);
                consumed.add(n);
                bump(stats, ALGEBRAIC);
                return 1;
            }
            return 0;
        }
        boolean absorb = false;
        long constV = 0L;
        switch (op) {
            case Opcodes.LMUL: case Opcodes.LAND:
                absorb = k == 0L;
                constV = 0L;
                break;
            case Opcodes.LREM:
                absorb = k == 1L || k == -1L;
                constV = 0L;
                break;
            case Opcodes.LOR:
                absorb = k == -1L;
                constV = -1L;
                break;
            default:
                break;
        }
        if (absorb) {
            insns.set(p, new AbstractInsnNode.Insn(Opcodes.POP2));
            insns.set(n, ldc(AbsVal.longVal(constV)));
            consumed.add(p);
            consumed.add(n);
            bump(stats, ALGEBRAIC);
            return 1;
        }
        if (op == Opcodes.LMUL && k == -1L) {
            if (insns.removeIfLinked(p)) {
                insns.set(n, new AbstractInsnNode.Insn(Opcodes.LNEG));
                consumed.add(p);
                consumed.add(n);
                bump(stats, ALGEBRAIC);
                return 1;
            }
            return 0;
        }
        if (op == Opcodes.LMUL && k > 0L && (k & (k - 1)) == 0L) {
            int shift = Long.numberOfTrailingZeros(k);
            insns.set(p, ldc(AbsVal.intVal(shift)));
            insns.set(n, new AbstractInsnNode.Insn(Opcodes.LSHL));
            consumed.add(p);
            consumed.add(n);
            bump(stats, ALGEBRAIC);
            return 1;
        }
        return 0;
    }

    /** i2l;l2i and i2d;d2i both round-trip exactly for ints. */
    private static int roundTrip(InsnList insns, ClassNode.MethodNode m,
                                 AbstractInsnNode n, int op,
                                 CfgInterpreter.Analysis a,
                                 Set<AbstractInsnNode> consumed, int[] stats) {
        AbstractInsnNode p = prevRealSkippingLines(n, insns.instructions());
        if (p == null || consumed.contains(p)) {
            return 0;
        }
        int pop = p.opcode;
        boolean match = false;
        if (op == Opcodes.L2I) {
            match = pop == Opcodes.I2L;
        } else if (op == Opcodes.D2I) {
            match = pop == Opcodes.I2D;
        }
        if (!match) {
            return 0;
        }
        if (insns.removeIfLinked(p) && insns.removeIfLinked(n)) {
            consumed.add(p);
            consumed.add(n);
            bump(stats, ALGEBRAIC);
            return 1;
        }
        return 0;
    }

    /** ineg;ineg (and lneg;lneg) cancel. */
    private static int negNeg(InsnList insns, ClassNode.MethodNode m,
                              AbstractInsnNode n, int op,
                              CfgInterpreter.Analysis a,
                              Set<AbstractInsnNode> consumed, int[] stats,
                              int first, int second) {
        AbstractInsnNode p = prevRealSkippingLines(n, insns.instructions());
        if (p == null || consumed.contains(p) || p.opcode != first) {
            return 0;
        }
        if (insns.removeIfLinked(p) && insns.removeIfLinked(n)) {
            consumed.add(p);
            consumed.add(n);
            bump(stats, ALGEBRAIC);
            return 1;
        }
        return 0;
    }

    /** i2b;i2b (also i2c;i2c, i2s;i2s): the second narrowing is redundant. */
    private static int duplicateNarrow(InsnList insns, ClassNode.MethodNode m,
                                       AbstractInsnNode n, int op,
                                       CfgInterpreter.Analysis a,
                                       Set<AbstractInsnNode> consumed, int[] stats) {
        AbstractInsnNode p = prevRealSkippingLines(n, insns.instructions());
        if (p == null || consumed.contains(p) || p.opcode != op) {
            return 0;
        }
        if (insns.removeIfLinked(n)) {
            consumed.add(n);
            bump(stats, ALGEBRAIC);
            return 1;
        }
        return 0;
    }

    // ==================================================================
    // Node helpers
    // ==================================================================

    /** The previous real instruction with only LineNumber pseudo-nodes between. */
    private static AbstractInsnNode prevRealSkippingLines(AbstractInsnNode n,
                                                          List<AbstractInsnNode> nodes) {
        AbstractInsnNode cur = n.prev;
        while (cur != null) {
            if (cur.opcode >= 0) {
                return cur;
            }
            if (cur instanceof AbstractInsnNode.Label) {
                return null; // a branch target may land between
            }
            cur = cur.prev;
        }
        return null;
    }

    /** Decode an immediately preceding constant-push instruction, or null. */
    private static AbsVal pushConst(AbstractInsnNode n) {
        int op = n.opcode;
        switch (op) {
            case Opcodes.ACONST_NULL:
                return AbsVal.nullVal();
            case Opcodes.ICONST_M1: case Opcodes.ICONST_0: case Opcodes.ICONST_1:
            case Opcodes.ICONST_2: case Opcodes.ICONST_3: case Opcodes.ICONST_4:
            case Opcodes.ICONST_5:
                return AbsVal.intVal(op - Opcodes.ICONST_0);
            case Opcodes.LCONST_0: case Opcodes.LCONST_1:
                return AbsVal.longVal(op - Opcodes.LCONST_0);
            case Opcodes.FCONST_0: case Opcodes.FCONST_1: case Opcodes.FCONST_2:
                return AbsVal.floatVal(op - Opcodes.FCONST_0);
            case Opcodes.DCONST_0: case Opcodes.DCONST_1:
                return AbsVal.doubleVal(op - Opcodes.DCONST_0);
            case Opcodes.BIPUSH: case Opcodes.SIPUSH:
                return AbsVal.intVal(((AbstractInsnNode.IntInsn) n).operand);
            case Opcodes.LDC: case Opcodes.LDC_W: case Opcodes.LDC2_W:
                return ldcVal(((AbstractInsnNode.LdcInsn) n).cst);
            default:
                return null;
        }
    }

    private static AbsVal ldcVal(Object cst) {
        if (cst instanceof Integer) {
            return AbsVal.intVal(((Integer) cst).intValue());
        }
        if (cst instanceof Long) {
            return AbsVal.longVal(((Long) cst).longValue());
        }
        if (cst instanceof Float) {
            return AbsVal.floatVal(((Float) cst).floatValue());
        }
        if (cst instanceof Double) {
            return AbsVal.doubleVal(((Double) cst).doubleValue());
        }
        if (cst instanceof String) {
            return AbsVal.string((String) cst);
        }
        return null;
    }

    private static AbstractInsnNode ldc(AbsVal v) {
        switch (v.kind) {
            case AbsVal.LONG:
                return new AbstractInsnNode.LdcInsn(Opcodes.LDC2_W, Long.valueOf(v.asLong()));
            case AbsVal.DOUBLE:
                return new AbstractInsnNode.LdcInsn(Opcodes.LDC2_W, Double.valueOf(v.asDouble()));
            case AbsVal.FLOAT:
                return new AbstractInsnNode.LdcInsn(Opcodes.LDC, Float.valueOf(v.asFloat()));
            case AbsVal.INT:
                return new AbstractInsnNode.LdcInsn(Opcodes.LDC, Integer.valueOf(v.asInt()));
            case AbsVal.REF:
                if (v.refConst instanceof String) {
                    return new AbstractInsnNode.LdcInsn(Opcodes.LDC, v.refConst);
                }
                return null;
            default:
                return null;
        }
    }

    private static void bump(int[] stats, int idx) {
        if (stats != null && idx >= 0 && idx < stats.length) {
            stats[idx]++;
        }
    }
}
