package com.fulljdeobf.vm;

/**
 * A simulated JVM value. Primitives are stored as raw bits in {@code raw};
 * references are either a {@link String} (for string constants) or a
 * symbolic reference token (an opaque object identity) for objects whose
 * contents are unknown or partially known.
 */
public final class Value {

    public static final int TOP = 0;
    public static final int INT = 1;
    public static final int LONG = 2;
    public static final int FLOAT = 3;
    public static final int DOUBLE = 4;
    public static final int REF = 5;

    public final int type;
    public final long raw;
    /** For REF values: the referent (String, Object, or a symbolic token). */
    public final Object ref;

    private Value(int type, long raw, Object ref) {
        this.type = type;
        this.raw = raw;
        this.ref = ref;
    }

    public static Value top() {
        return new Value(TOP, 0, null);
    }

    public static Value of(int v) {
        return new Value(INT, v & 0xFFFFFFFFL, null);
    }

    public static Value of(long v) {
        return new Value(LONG, v, null);
    }

    public static Value of(float v) {
        return new Value(FLOAT, Float.floatToRawIntBits(v) & 0xFFFFFFFFL, null);
    }

    public static Value of(double v) {
        return new Value(DOUBLE, Double.doubleToRawLongBits(v), null);
    }

    /** A string constant reference. */
    public static Value of(String s) {
        return new Value(REF, 0, s);
    }

    /** A symbolic (unknown) object reference with an identity. */
    public static Value ref(Object identity) {
        return new Value(REF, 0, identity);
    }

    /** Wrap a ConstantValue-attribute payload, or null if unsupported. */
    public static Value fromConstant(Object c) {
        if (c instanceof Integer) {
            return of(((Integer) c).intValue());
        }
        if (c instanceof Long) {
            return of(((Long) c).longValue());
        }
        if (c instanceof Float) {
            return of(((Float) c).floatValue());
        }
        if (c instanceof Double) {
            return of(((Double) c).doubleValue());
        }
        if (c instanceof String) {
            return of((String) c);
        }
        return null;
    }

    public boolean isNull() {
        return type == REF && ref == null;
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

    public String asString() {
        return type == REF && ref instanceof String ? (String) ref : null;
    }

    public boolean isConstant() {
        return type == INT || type == LONG || type == FLOAT || type == DOUBLE
                || (type == REF && ref instanceof String);
    }

    public boolean isInt() {
        return type == INT;
    }

    public boolean isLong() {
        return type == LONG;
    }

    public boolean isFloat() {
        return type == FLOAT;
    }

    public boolean isDouble() {
        return type == DOUBLE;
    }

    public boolean isString() {
        return type == REF && ref instanceof String;
    }

    @Override
    public String toString() {
        switch (type) {
            case INT: return "I:" + asInt();
            case LONG: return "J:" + asLong();
            case FLOAT: return "F:" + asFloat();
            case DOUBLE: return "D:" + asDouble();
            case REF: return ref == null ? "null" : (ref instanceof String ? "\"" + ref + "\"" : "ref@" + System.identityHashCode(ref));
            default: return "top";
        }
    }
}
