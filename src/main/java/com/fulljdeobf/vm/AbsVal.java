package com.fulljdeobf.vm;

/**
 * Abstract value for the CFG interpreter ({@link CfgInterpreter}). It carries
 * two orthogonal facts about a JVM value at a program point:
 *
 * <ul>
 *   <li><b>verification type</b> — {@link #TOP} (unknown/unused), a primitive
 *       kind ({@link #INT}, {@link #LONG}, {@link #FLOAT}, {@link #DOUBLE}) or
 *       {@link #REF} with an internal type name; this is what lets the same
 *       analysis reason about joins, cast validity and object identity.</li>
 *   <li><b>constant</b> — when provable, the exact primitive bits / String /
 *       array contents; this is what lets the analysis fold opaque predicates
 *       and constant arithmetic.</li>
 * </ul>
 *
 * <p>Merging at a control-flow join keeps a constant only when both incoming
 * paths agree on it, and otherwise degrades to "same kind, unknown value" —
 * the standard constant-propagation lattice. The top element ({@link #top()})
 * means "no information at all".
 */
public final class AbsVal {

    public static final int TOP = 0;
    public static final int INT = 1;
    public static final int LONG = 2;
    public static final int FLOAT = 3;
    public static final int DOUBLE = 4;
    public static final int REF = 5;

    /** Marker for an uninitialized {@code this} (before {@code super()}). */
    public static final Object UNINIT_THIS = new Object() {
        @Override
        public String toString() {
            return "uninit-this";
        }
    };

    public final int kind;
    /** True when {@link #raw} holds a known primitive constant. */
    public final boolean hasConst;
    public final long raw;
    /** REF only: internal class name or array descriptor; null when unknown/null. */
    public final String refType;
    /** REF only: constant referent (String, Interpreter.Arr, or Sym), or null. */
    public final Object refConst;
    /** REF only: provably null. */
    public final boolean isNull;
    /** REF only: null = initialized; UNINIT_THIS or the NEW instruction node. */
    public final Object uninitId;

    private AbsVal(int kind, boolean hasConst, long raw, String refType,
                   Object refConst, boolean isNull, Object uninitId) {
        this.kind = kind;
        this.hasConst = hasConst;
        this.raw = raw;
        this.refType = refType;
        this.refConst = refConst;
        this.isNull = isNull;
        this.uninitId = uninitId;
    }

    // ------------------------------------------------------------------
    // Factories
    // ------------------------------------------------------------------

    private static final AbsVal TOP_VAL =
            new AbsVal(TOP, false, 0, null, null, false, null);
    private static final AbsVal INT_VAL =
            new AbsVal(INT, false, 0, null, null, false, null);
    private static final AbsVal LONG_VAL =
            new AbsVal(LONG, false, 0, null, null, false, null);
    private static final AbsVal FLOAT_VAL =
            new AbsVal(FLOAT, false, 0, null, null, false, null);
    private static final AbsVal DOUBLE_VAL =
            new AbsVal(DOUBLE, false, 0, null, null, false, null);
    private static final AbsVal NULL_VAL =
            new AbsVal(REF, false, 0, null, null, true, null);

    public static AbsVal top() {
        return TOP_VAL;
    }

    public static AbsVal intVal(int v) {
        return new AbsVal(INT, true, v & 0xFFFFFFFFL, null, null, false, null);
    }

    public static AbsVal longVal(long v) {
        return new AbsVal(LONG, true, v, null, null, false, null);
    }

    public static AbsVal floatVal(float v) {
        return new AbsVal(FLOAT, true,
                Float.floatToRawIntBits(v) & 0xFFFFFFFFL, null, null, false, null);
    }

    public static AbsVal doubleVal(double v) {
        return new AbsVal(DOUBLE, true, Double.doubleToRawLongBits(v),
                null, null, false, null);
    }

    public static AbsVal unknownInt() {
        return INT_VAL;
    }

    public static AbsVal unknownLong() {
        return LONG_VAL;
    }

    public static AbsVal unknownFloat() {
        return FLOAT_VAL;
    }

    public static AbsVal unknownDouble() {
        return DOUBLE_VAL;
    }

    public static AbsVal nullVal() {
        return NULL_VAL;
    }

    /** A reference of a known type with no constant payload. */
    public static AbsVal ref(String type) {
        return new AbsVal(REF, false, 0, type, null, false, null);
    }

    /** A reference that is a String constant. */
    public static AbsVal string(String s) {
        return new AbsVal(REF, false, 0, "java/lang/String", s, false, null);
    }

    /** A reference that is a constant array or opaque symbolic constant. */
    public static AbsVal refConst(String type, Object cst) {
        return new AbsVal(REF, false, 0, type, cst, false, null);
    }

    /** An uninitialized reference created by {@code new}. */
    public static AbsVal uninit(Object id, String type) {
        return new AbsVal(REF, false, 0, type, null, false, id);
    }

    /** Convert a concrete {@link Value} (as produced by {@link Interpreter}). */
    public static AbsVal fromValue(Value v) {
        if (v == null) {
            return top();
        }
        switch (v.type) {
            case Value.INT:
                return intVal(v.asInt());
            case Value.LONG:
                return longVal(v.asLong());
            case Value.FLOAT:
                return floatVal(v.asFloat());
            case Value.DOUBLE:
                return doubleVal(v.asDouble());
            case Value.REF:
                if (v.ref == null) {
                    return nullVal();
                }
                if (v.ref instanceof String) {
                    return string((String) v.ref);
                }
                if (v.ref instanceof Interpreter.Arr) {
                    Interpreter.Arr a = (Interpreter.Arr) v.ref;
                    return refConst(arrDescriptor(a), a);
                }
                if (v.ref instanceof Interpreter.Sym) {
                    return ref(((Interpreter.Sym) v.ref).type);
                }
                return ref("java/lang/Object");
            default:
                return top();
        }
    }

    /** Convert back to the interpreter's {@link Value}, or null when not constant. */
    public Value toValue() {
        switch (kind) {
            case INT:
                return hasConst ? Value.of((int) raw) : null;
            case LONG:
                return hasConst ? Value.of(raw) : null;
            case FLOAT:
                return hasConst ? Value.of(Float.intBitsToFloat((int) raw)) : null;
            case DOUBLE:
                return hasConst ? Value.of(Double.longBitsToDouble(raw)) : null;
            case REF:
                if (isNull) {
                    return Value.ref(null);
                }
                if (refConst instanceof String) {
                    return Value.of((String) refConst);
                }
                if (refConst instanceof Interpreter.Arr) {
                    return Value.ref(refConst);
                }
                return null;
            default:
                return null;
        }
    }

    // ------------------------------------------------------------------
    // Queries
    // ------------------------------------------------------------------

    public boolean isInt() {
        return kind == INT;
    }

    public boolean isLong() {
        return kind == LONG;
    }

    public boolean isFloat() {
        return kind == FLOAT;
    }

    public boolean isDouble() {
        return kind == DOUBLE;
    }

    public boolean isRef() {
        return kind == REF;
    }

    public boolean isConstant() {
        switch (kind) {
            case INT:
            case LONG:
            case FLOAT:
            case DOUBLE:
                return hasConst;
            case REF:
                return isNull || refConst != null;
            default:
                return false;
        }
    }

    public int asInt() {
        return (int) raw;
    }

    public long asLong() {
        return raw;
    }

    public float asFloat() {
        return Float.intBitsToFloat((int) raw);
    }

    public double asDouble() {
        return Double.longBitsToDouble(raw);
    }

    /** True when the two values are identical constants. */
    public boolean sameConstant(AbsVal o) {
        if (o == null || kind != o.kind) {
            return false;
        }
        switch (kind) {
            case INT:
            case LONG:
            case FLOAT:
            case DOUBLE:
                return hasConst && o.hasConst && raw == o.raw;
            case REF:
                if (isNull && o.isNull) {
                    return true;
                }
                if (refConst != null && o.refConst != null) {
                    if (refConst instanceof String && o.refConst instanceof String) {
                        return refConst.equals(o.refConst);
                    }
                    return refConst == o.refConst; // arrays compare by identity
                }
                return false;
            default:
                return false;
        }
    }

    // ------------------------------------------------------------------
    // Lattice merge
    // ------------------------------------------------------------------

    /** Type hierarchy queries used to compute reference joins. */
    public interface Hierarchy {
        /** Direct superclass internal name, or null. */
        String superOf(String internalName);

        /** Is {@code sub} assignable to {@code sup} (both internal names)? */
        boolean isSubtype(String sub, String sup);
    }

    /**
     * Join of two abstract values at a control-flow merge point. Returns
     * {@code b} if {@code a} is null (no incoming state yet) and vice versa.
     */
    public static AbsVal merge(AbsVal a, AbsVal b, Hierarchy h) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        if (a == b) {
            return a;
        }
        if (a.kind == TOP || b.kind == TOP) {
            return TOP_VAL;
        }
        if (a.kind != b.kind) {
            return TOP_VAL;
        }
        switch (a.kind) {
            case INT:
                return a.hasConst && b.hasConst && a.raw == b.raw ? a : INT_VAL;
            case LONG:
                return a.hasConst && b.hasConst && a.raw == b.raw ? a : LONG_VAL;
            case FLOAT:
                return a.hasConst && b.hasConst && a.raw == b.raw ? a : FLOAT_VAL;
            case DOUBLE:
                return a.hasConst && b.hasConst && a.raw == b.raw ? a : DOUBLE_VAL;
            case REF: {
                String t = mergeType(a, b, h);
                Object cst = null;
                if (a.refConst != null && b.refConst != null
                        && a.refConst == b.refConst
                        && !(a.refConst instanceof String)) {
                    cst = a.refConst; // identity-constant (array/sym)
                } else if (a.refConst instanceof String && b.refConst instanceof String
                        && a.refConst.equals(b.refConst)) {
                    cst = a.refConst;
                }
                boolean nul = a.isNull && b.isNull;
                Object un = a.uninitId != null && a.uninitId == b.uninitId ? a.uninitId : null;
                if (un != null) {
                    return new AbsVal(REF, false, 0, t, null, false, un);
                }
                return new AbsVal(REF, false, 0, t, cst, nul, null);
            }
            default:
                return TOP_VAL;
        }
    }

    private static String mergeType(AbsVal a, AbsVal b, Hierarchy h) {
        if (a.isNull) {
            return b.refType;
        }
        if (b.isNull) {
            return a.refType;
        }
        String ta = a.refType;
        String tb = b.refType;
        if (ta == null) {
            return tb;
        }
        if (tb == null) {
            return ta;
        }
        if (ta.equals(tb)) {
            return ta;
        }
        // Arrays: same rank and reference element may merge; otherwise Object.
        if (ta.startsWith("[") || tb.startsWith("[")) {
            if (ta.startsWith("[") && tb.startsWith("[")) {
                String ea = ta.substring(1);
                String eb = tb.substring(1);
                if (ea.startsWith("L") && ea.endsWith(";")
                        && eb.startsWith("L") && eb.endsWith(";")) {
                    String ma = mergeNames(ea.substring(1, ea.length() - 1),
                            eb.substring(1, eb.length() - 1), h);
                    return "[L" + ma + ";";
                }
            }
            return "java/lang/Object";
        }
        return mergeNames(ta, tb, h);
    }

    /** Least upper bound of two class internal names. */
    public static String mergeNames(String a, String b, Hierarchy h) {
        if (a.equals(b)) {
            return a;
        }
        if (h == null) {
            return "java/lang/Object";
        }
        // Walk a's superclass chain; the first ancestor that is also a
        // supertype of b is the LUB.
        String cur = a;
        for (int i = 0; i < 64 && cur != null; i++) {
            if (h.isSubtype(b, cur)) {
                return cur;
            }
            cur = h.superOf(cur);
        }
        return "java/lang/Object";
    }

    /**
     * Stack-slot width: long/double occupy two slots for the verifier's
     * {@code POP2}/{@code DUP2} family, but the logical operand-stack model
     * here (like {@link Interpreter}'s) keeps one entry per value. This method
     * is only used where the JVM's *logical* width matters.
     */
    public int width() {
        return (kind == LONG || kind == DOUBLE) ? 2 : 1;
    }

    private static String arrDescriptor(Interpreter.Arr a) {
        switch (a.elem) {
            case "B": return "[B";
            case "C": return "[C";
            case "S": return "[S";
            case "I": return "[I";
            case "J": return "[J";
            case "F": return "[F";
            case "D": return "[D";
            default: return "[Ljava/lang/Object;";
        }
    }

    @Override
    public String toString() {
        switch (kind) {
            case INT:
                return hasConst ? "I:" + asInt() : "I:?";
            case LONG:
                return hasConst ? "J:" + asLong() : "J:?";
            case FLOAT:
                return hasConst ? "F:" + asFloat() : "F:?";
            case DOUBLE:
                return hasConst ? "D:" + asDouble() : "D:?";
            case REF:
                if (isNull) {
                    return "null";
                }
                if (refConst instanceof String) {
                    return "String:\"" + refConst + "\"";
                }
                return "ref:" + (refType == null ? "?" : refType);
            default:
                return "top";
        }
    }
}
