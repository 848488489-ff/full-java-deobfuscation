package com.fulljdeobf.vm;

import com.fullasm.asm.AbstractInsnNode;
import com.fullasm.asm.InsnList;
import com.fullasm.asm.Opcodes;
import com.fullasm.classfile.ClassNode;
import com.fullasm.classfile.ClassParser;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A static JVM interpreter. It symbolically executes a method body (the
 * {@link InsnList} IR from full-asm) with constant propagation, folding every
 * arithmetic / bitwise / string / array operation it can prove constant, and
 * returning the resulting constant {@link Value} — or {@code null} if the
 * method cannot be fully evaluated statically.
 *
 * <p>This is the engine behind string / integer decryption and control-flow
 * deobfuscation: decryptor helpers are small straight-line (or bounded-loop)
 * methods that produce a constant from a ciphertext constant and some
 * arithmetic, which this interpreter folds back to the plaintext constant.
 *
 * <p>The interpreter models a practical subset of JDK semantics — {@link
 * StringBuilder} / {@link StringBuffer} concatenation, {@link String}
 * constructors and {@code valueOf}, {@code char[]} / {@code int[]} / {@code
 * byte[]} array construction and access, {@link Integer} / {@link Long}
 * parsing, {@link Character} and {@link Math} — which covers the vast
 * majority of real decryptor bodies. Unknown values are propagated as
 * symbolic tokens (not errors), so a method that mixes known and unknown
 * data still evaluates what it can and returns {@code null} if the final
 * result is not provably constant.
 */
public final class Interpreter {

    /** Resolves a method to its {@link ClassNode.MethodNode} for inlining. */
    public interface MethodResolver {
        ClassNode.MethodNode resolve(String owner, String name, String desc);
    }

    /** Resolves a class by internal name (for indy owner context). */
    public interface ClassResolver {
        ClassNode findClass(String internalName);
    }

    /**
     * External indy-constant resolver hook (set by the engine). Called after
     * the interpreter's own bootstrap interpretation fails; the engine uses it
     * for decryptor-matching and reflection capture.
     */
    public interface IndyResolver {
        Value resolve(ClassNode owner, AbstractInsnNode.InvokeDynamicInsn id, Value[] args);
    }

    private final MethodResolver resolver;
    private ClassResolver classResolver;
    private IndyResolver indyResolver;
    private final Map<String, ClassNode.MethodNode> resolved = new HashMap<String, ClassNode.MethodNode>();
    private final Map<String, Map<String, Value>> staticValues =
            new HashMap<String, Map<String, Value>>();
    /** When non-null, PUTSTATIC records (fieldName -> value) into this map. */
    private Map<String, Value> putstaticCapture;
    private int depth;

    public Interpreter(MethodResolver resolver) {
        this.resolver = resolver;
    }

    // =====================================================================
    // Symbolic object model (stored as the referent of a REF Value).
    // =====================================================================

    /** A symbolic (unknown / un-modeled) object of a given internal type. */
    public static final class Sym {
        public final String type;
        public Sym(String type) {
            this.type = type;
        }

        @Override
        public String toString() {
            return "sym:" + type;
        }
    }

    /**
     * An object created by {@code new} before its {@code <init>} runs.
     * {@code <init>} fills {@code value} in place so that {@code dup} copies
     * (which share this holder) observe the constructed object, matching JVM
     * semantics where {@code new; dup; ...; invokespecial <init>} leaves the
     * initialized object as the remaining reference and pushes no result.
     */
    public static final class Uninit {
        public final String type;
        public Value value; // set by <init>; null until then
        public Uninit(String type) {
            this.type = type;
        }
    }

    /** If {@code v} is an uninitialized object that has since been initialized, return its value. */
    private static Value uninit(Value v) {
        if (v != null && v.ref instanceof Uninit) {
            Value val = ((Uninit) v.ref).value;
            if (val != null) {
                return val;
            }
        }
        return v;
    }

    /** A known StringBuilder / StringBuffer. {@code content == null} = symbolic. */
    public static final class SB {
        public String content;
        public SB(String content) {
            this.content = content;
        }
    }

    /** A known array. {@code elem} is the JVM descriptor element type. */
    public static final class Arr {
        public final String elem;   // "I","J","F","D","B","C","S","L"
        public final Object data;   // int[],long[],float[],double[],byte[],char[],short[],Value[]
        public final int length;
        public Arr(String elem, Object data, int length) {
            this.elem = elem;
            this.data = data;
            this.length = length;
        }
    }

    /** A legacy {@code jsr}/{@code ret} return address. */
    public static final class RetAddr {
        public final int pc;
        public RetAddr(int pc) {
            this.pc = pc;
        }
    }

    // =====================================================================
    // java.lang.invoke machinery (symbolic model for bootstrap interpretation)
    // =====================================================================

    /**
     * A symbolic {@link java.lang.invoke.MethodHandle}. Carries either a
     * constant (invoking it returns {@code constValue}) or a member reference
     * (invoking it calls the resolved member). Argument-adapting wrappers
     * ({@code dropArguments}, {@code insertArguments}, {@code asCollector},
     * {@code asSpreader}, {@code explicitCastArguments}) are modelled by
     * wrapping and preserve the eventual target.
     */
    public static final class MH {
        public static final int KIND_CONST = 0;
        public static final int KIND_MEMBER = 1;

        public final int kind;
        /** KIND_CONST: the constant the handle returns. */
        public final Value constValue;
        /** KIND_MEMBER: the referenced member. */
        public final String owner;
        public final String name;
        public final String desc;
        public final int opcode;
        /** The wrapped handle, for argument-adapting wrappers. */
        public final MH wrapped;
        /** Wrapper kind: 0 none, 1 dropArguments, 2 insertArguments, 3 cast, 4 asSpreader, 5 asCollector. */
        public final int transform;
        public final int intArg;
        public final Object[] objArgs;
        public final String[] classArgs;
        public final MT targetType;

        private MH(int kind, Value constValue, String owner, String name, String desc,
                   int opcode, MH wrapped, int transform, int intArg, Object[] objArgs,
                   String[] classArgs, MT targetType) {
            this.kind = kind;
            this.constValue = constValue;
            this.owner = owner;
            this.name = name;
            this.desc = desc;
            this.opcode = opcode;
            this.wrapped = wrapped;
            this.transform = transform;
            this.intArg = intArg;
            this.objArgs = objArgs;
            this.classArgs = classArgs;
            this.targetType = targetType;
        }

        public static MH ofConstant(Value v) {
            return new MH(KIND_CONST, v, null, null, null, 0, null, 0, 0, null, null, null);
        }

        public static MH ofMember(String owner, String name, String desc, int opcode) {
            return new MH(KIND_MEMBER, null, owner, name, desc, opcode, null, 0, 0, null, null, null);
        }

        public MH wrap(int transform, int intArg, Object[] objArgs, String[] classArgs, MT type) {
            return new MH(this.kind, this.constValue, this.owner, this.name, this.desc,
                    this.opcode, this, transform, intArg, objArgs, classArgs, type);
        }

        @Override
        public String toString() {
            return kind == KIND_CONST ? "MH(const:" + constValue + ")"
                    : "MH(" + owner + "." + name + desc + ")";
        }
    }

    /** A symbolic {@link java.lang.invoke.MethodType}, carrying its descriptor. */
    public static final class MT {
        public final String desc;
        public MT(String desc) {
            this.desc = desc;
        }

        @Override
        public String toString() {
            return "MT:" + desc;
        }
    }

    /** A symbolic {@link java.lang.invoke.MutableCallSite}. */
    public static final class MCS {
        /** The constant carried by the last {@code setTarget} handle. */
        public Value targetConst;
        /** The full target handle (for dynamic, non-constant sites). */
        public Value target;
        public MCS() {
        }
    }

    /** A symbolic {@link java.lang.Class} object (carrying the internal name). */
    public static final class ClassRef {
        public final String internalName;
        public ClassRef(String internalName) {
            this.internalName = internalName;
        }

        @Override
        public String toString() {
            return "Class:" + internalName;
        }
    }

    /** A symbolic {@link java.lang.reflect.Method}. */
    public static final class MethodRef {
        public final String owner;
        public final String name;
        public final String desc;
        public MethodRef(String owner, String name, String desc) {
            this.owner = owner;
            this.name = name;
            this.desc = desc;
        }

        @Override
        public String toString() {
            return "Method:" + owner + "." + name + desc;
        }
    }

    /** A symbolic {@link java.lang.reflect.Field}. */
    public static final class FieldRef {
        public final String owner;
        public final String name;
        public final String desc;
        public FieldRef(String owner, String name, String desc) {
            this.owner = owner;
            this.name = name;
            this.desc = desc;
        }

        @Override
        public String toString() {
            return "Field:" + owner + "." + name + ":" + desc;
        }
    }

    /** A symbolic {@link java.lang.invoke.MethodHandles.Lookup}. */
    public static final class LookupRef {
        public final String lookupClass;
        public LookupRef(String lookupClass) {
            this.lookupClass = lookupClass;
        }

        @Override
        public String toString() {
            return "Lookup:" + lookupClass;
        }
    }

    // =====================================================================
    // Public entry points
    // =====================================================================

    /**
     * Interpret {@code m} with the given argument values and return the
     * constant result, or {@code null} if it cannot be proven constant.
     */
    public Value run(ClassNode.MethodNode m, Value... args) {
        if (m == null || m.insns == null) {
            return null;
        }
        try {
            return runMethod(m, args);
        } catch (Throwable t) {
            // Any internal inconsistency (stack underflow, unsupported shape)
            // aborts the run safely: the value is simply unknown.
            return null;
        }
    }

    /** Resolve a method (for inlining) and run it, guarded against recursion. */
    public Value call(String owner, String name, String desc, Value[] args) {
        if (depth > 8) {
            return null;
        }
        String key = owner + "." + name + desc;
        ClassNode.MethodNode m = resolved.get(key);
        if (m == null && resolver != null) {
            m = resolver.resolve(owner, name, desc);
            if (m != null) {
                resolved.put(key, m);
            }
        }
        if (m == null || m.insns == null) {
            return null;
        }
        depth++;
        ClassNode prevOwner = contextOwner;
        if (classResolver != null) {
            contextOwner = classResolver.findClass(owner);
        }
        try {
            return runMethod(m, args);
        } catch (Throwable t) {
            return null;
        } finally {
            depth--;
            contextOwner = prevOwner;
        }
    }

    /**
     * Public evaluation entry used by the CFG interpreter ({@link CfgInterpreter}):
     * evaluate a single invocation whose receiver / arguments are known
     * constants, using the same JDK modeling, native-layer delegation and
     * helper inlining as {@link #run}. Returns {@code null} when the result is
     * not statically known.
     */
    public Value evaluateInvoke(int opcode, String owner, String name, String desc,
                                Value recv, Value[] args) {
        try {
            AbstractInsnNode.MethodInsn mi = new AbstractInsnNode.MethodInsn(
                    opcode, owner, name, desc, opcode == Opcodes.INVOKEINTERFACE);
            return computeInvoke(mi, recv, args == null ? new Value[0] : args);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Inject an externally-observed static field value (dynamic capture). */
    public void injectStatic(String owner, String name, Value v) {
        Map<String, Value> m = staticValues.get(owner);
        if (m == null) {
            m = new HashMap<String, Value>();
            staticValues.put(owner, m);
        }
        m.put(name, v);
    }

    /** Static field values of an owner, resolved from its {@code <clinit>}. */
    public Map<String, Value> statics(String owner) {
        return staticsOf(owner);
    }

    /**
     * Snapshot the static-field model (deep-copying arrays) so a sub-execution
     * with side effects (e.g. ZKM's reflection caches written via AASTORE into
     * a static array) can be rolled back after its return value is captured.
     */
    public Map<String, Map<String, Value>> snapshotStatics() {
        Map<String, Map<String, Value>> snap =
                new HashMap<String, Map<String, Value>>();
        for (Map.Entry<String, Map<String, Value>> e : staticValues.entrySet()) {
            Map<String, Value> inner = new HashMap<String, Value>();
            for (Map.Entry<String, Value> f : e.getValue().entrySet()) {
                inner.put(f.getKey(), copyValue(f.getValue()));
            }
            snap.put(e.getKey(), inner);
        }
        return snap;
    }

    /** Restore the static-field model from a {@link #snapshotStatics()} snapshot. */
    public void restoreStatics(Map<String, Map<String, Value>> snap) {
        staticValues.clear();
        if (snap != null) {
            for (Map.Entry<String, Map<String, Value>> e : snap.entrySet()) {
                Map<String, Value> inner = new HashMap<String, Value>();
                for (Map.Entry<String, Value> f : e.getValue().entrySet()) {
                    inner.put(f.getKey(), f.getValue());
                }
                staticValues.put(e.getKey(), inner);
            }
        }
    }

    private static Value copyValue(Value v) {
        if (v != null && v.ref instanceof Arr) {
            Arr a = (Arr) v.ref;
            Object data = a.data;
            Object copy;
            if (data instanceof int[]) {
                copy = ((int[]) data).clone();
            } else if (data instanceof long[]) {
                copy = ((long[]) data).clone();
            } else if (data instanceof float[]) {
                copy = ((float[]) data).clone();
            } else if (data instanceof double[]) {
                copy = ((double[]) data).clone();
            } else if (data instanceof byte[]) {
                copy = ((byte[]) data).clone();
            } else if (data instanceof char[]) {
                copy = ((char[]) data).clone();
            } else if (data instanceof short[]) {
                copy = ((short[]) data).clone();
            } else if (data instanceof Value[]) {
                copy = ((Value[]) data).clone();
            } else {
                copy = data;
            }
            return Value.ref(new Arr(a.elem, copy, a.length));
        }
        return v;
    }

    // =====================================================================
    // Core executor
    // =====================================================================

    private Value runMethod(ClassNode.MethodNode m, Value[] args) {
        List<AbstractInsnNode> insns = m.insns.instructions();
        Map<AbstractInsnNode, Integer> idx = new HashMap<AbstractInsnNode, Integer>();
        for (int i = 0; i < insns.size(); i++) {
            idx.put(insns.get(i), i);
        }
        int localsSize = Math.max(m.maxLocals, args == null ? 0 : args.length);
        Value[] locals = new Value[localsSize + 1];
        if (args != null) {
            int slot = m.isStatic() ? 0 : 1;
            for (Value a : args) {
                locals[slot++] = a;
                if (a != null && (a.type == Value.LONG || a.type == Value.DOUBLE)) {
                    slot++;
                }
            }
        }
        List<Value> stack = new ArrayList<Value>();
        int pc = 0;
        int steps = 0;
        final int budget = 400000;
        while (pc >= 0 && pc < insns.size()) {
            if (++steps > budget) {
                return null;
            }
            AbstractInsnNode n = insns.get(pc);
            int op = n.opcode;
            if (op < 0) {
                // Pseudo-nodes (Label, Frame, LineNumber): no runtime effect.
                pc++;
                continue;
            }
                        Value a, b, v;
            switch (op) {
                // ---------- constants ----------
                case Opcodes.NOP:
                    break;
                case Opcodes.ACONST_NULL:
                    stack.add(Value.ref(null));
                    break;
                case Opcodes.ICONST_M1: case Opcodes.ICONST_0: case Opcodes.ICONST_1:
                case Opcodes.ICONST_2: case Opcodes.ICONST_3: case Opcodes.ICONST_4:
                case Opcodes.ICONST_5:
                    stack.add(Value.of(op - Opcodes.ICONST_0));
                    break;
                case Opcodes.LCONST_0: case Opcodes.LCONST_1:
                    stack.add(Value.of((long) (op - Opcodes.LCONST_0)));
                    break;
                case Opcodes.FCONST_0: case Opcodes.FCONST_1: case Opcodes.FCONST_2:
                    stack.add(Value.of((float) (op - Opcodes.FCONST_0)));
                    break;
                case Opcodes.DCONST_0: case Opcodes.DCONST_1:
                    stack.add(Value.of((double) (op - Opcodes.DCONST_0)));
                    break;
                case Opcodes.BIPUSH: case Opcodes.SIPUSH:
                    stack.add(Value.of(((AbstractInsnNode.IntInsn) n).operand));
                    break;
                case Opcodes.LDC: case Opcodes.LDC_W: case Opcodes.LDC2_W:
                    stack.add(ldcValue(((AbstractInsnNode.LdcInsn) n).cst));
                    break;

                // ---------- locals ----------
                case Opcodes.ILOAD: case Opcodes.LLOAD: case Opcodes.FLOAD:
                case Opcodes.DLOAD: case Opcodes.ALOAD:
                    stack.add(locals[((AbstractInsnNode.VarInsn) n).var]);
                    break;
                case Opcodes.ILOAD_0: case Opcodes.ILOAD_1: case Opcodes.ILOAD_2: case Opcodes.ILOAD_3:
                    stack.add(locals[op - Opcodes.ILOAD_0]);
                    break;
                case Opcodes.LLOAD_0: case Opcodes.LLOAD_1: case Opcodes.LLOAD_2: case Opcodes.LLOAD_3:
                    stack.add(locals[op - Opcodes.LLOAD_0]);
                    break;
                case Opcodes.FLOAD_0: case Opcodes.FLOAD_1: case Opcodes.FLOAD_2: case Opcodes.FLOAD_3:
                    stack.add(locals[op - Opcodes.FLOAD_0]);
                    break;
                case Opcodes.DLOAD_0: case Opcodes.DLOAD_1: case Opcodes.DLOAD_2: case Opcodes.DLOAD_3:
                    stack.add(locals[op - Opcodes.DLOAD_0]);
                    break;
                case Opcodes.ALOAD_0: case Opcodes.ALOAD_1: case Opcodes.ALOAD_2: case Opcodes.ALOAD_3:
                    stack.add(locals[op - Opcodes.ALOAD_0]);
                    break;
                case Opcodes.ISTORE: case Opcodes.LSTORE: case Opcodes.FSTORE:
                case Opcodes.DSTORE: case Opcodes.ASTORE:
                    storeLocal(locals, ((AbstractInsnNode.VarInsn) n).var, pop(stack));
                    break;
                case Opcodes.ISTORE_0: case Opcodes.ISTORE_1: case Opcodes.ISTORE_2: case Opcodes.ISTORE_3:
                    storeLocal(locals, op - Opcodes.ISTORE_0, pop(stack));
                    break;
                case Opcodes.LSTORE_0: case Opcodes.LSTORE_1: case Opcodes.LSTORE_2: case Opcodes.LSTORE_3:
                    storeLocal(locals, op - Opcodes.LSTORE_0, pop(stack));
                    break;
                case Opcodes.FSTORE_0: case Opcodes.FSTORE_1: case Opcodes.FSTORE_2: case Opcodes.FSTORE_3:
                    storeLocal(locals, op - Opcodes.FSTORE_0, pop(stack));
                    break;
                case Opcodes.DSTORE_0: case Opcodes.DSTORE_1: case Opcodes.DSTORE_2: case Opcodes.DSTORE_3:
                    storeLocal(locals, op - Opcodes.DSTORE_0, pop(stack));
                    break;
                case Opcodes.ASTORE_0: case Opcodes.ASTORE_1: case Opcodes.ASTORE_2: case Opcodes.ASTORE_3:
                    storeLocal(locals, op - Opcodes.ASTORE_0, pop(stack));
                    break;
                case Opcodes.IINC:
                    v = locals[((AbstractInsnNode.IincInsn) n).var];
                    if (v != null && v.isInt()) {
                        locals[((AbstractInsnNode.IincInsn) n).var] =
                                Value.of(v.asInt() + ((AbstractInsnNode.IincInsn) n).incr);
                    }
                    break;

                // ---------- stack ops ----------
                case Opcodes.POP:
                    pop(stack);
                    break;
                case Opcodes.POP2:
                    pop(stack);
                    pop(stack);
                    break;
                case Opcodes.DUP:
                    stack.add(top(stack));
                    break;
                case Opcodes.DUP_X1: {
                    Value v1 = pop(stack), v2 = pop(stack);
                    stack.add(v1);
                    stack.add(v2);
                    stack.add(v1);
                    break;
                }
                case Opcodes.DUP_X2: {
                    Value v1 = pop(stack), v2 = pop(stack), v3 = pop(stack);
                    stack.add(v1);
                    stack.add(v3);
                    stack.add(v2);
                    stack.add(v1);
                    break;
                }
                case Opcodes.DUP2: {
                    Value v1 = pop(stack), v2 = pop(stack);
                    stack.add(v2);
                    stack.add(v1);
                    stack.add(v2);
                    stack.add(v1);
                    break;
                }
                case Opcodes.DUP2_X1: {
                    Value v1 = pop(stack), v2 = pop(stack), v3 = pop(stack);
                    stack.add(v2);
                    stack.add(v1);
                    stack.add(v3);
                    stack.add(v2);
                    stack.add(v1);
                    break;
                }
                case Opcodes.DUP2_X2: {
                    Value v1 = pop(stack), v2 = pop(stack), v3 = pop(stack), v4 = pop(stack);
                    stack.add(v2);
                    stack.add(v1);
                    stack.add(v4);
                    stack.add(v3);
                    stack.add(v2);
                    stack.add(v1);
                    break;
                }
                case Opcodes.SWAP: {
                    Value v1 = pop(stack), v2 = pop(stack);
                    stack.add(v1);
                    stack.add(v2);
                    break;
                }

                // ---------- int arithmetic ----------
                case Opcodes.IADD: b = pop(stack); a = pop(stack); stack.add(intOp(a, b, 0)); break;
                case Opcodes.ISUB: b = pop(stack); a = pop(stack); stack.add(intOp(a, b, 1)); break;
                case Opcodes.IMUL: b = pop(stack); a = pop(stack); stack.add(intOp(a, b, 2)); break;
                case Opcodes.IDIV: b = pop(stack); a = pop(stack); stack.add(intOp(a, b, 3)); break;
                case Opcodes.IREM: b = pop(stack); a = pop(stack); stack.add(intOp(a, b, 4)); break;
                case Opcodes.ISHL: b = pop(stack); a = pop(stack); stack.add(intOp(a, b, 5)); break;
                case Opcodes.ISHR: b = pop(stack); a = pop(stack); stack.add(intOp(a, b, 6)); break;
                case Opcodes.IUSHR: b = pop(stack); a = pop(stack); stack.add(intOp(a, b, 7)); break;
                case Opcodes.IAND: b = pop(stack); a = pop(stack); stack.add(intOp(a, b, 8)); break;
                case Opcodes.IOR: b = pop(stack); a = pop(stack); stack.add(intOp(a, b, 9)); break;
                case Opcodes.IXOR: b = pop(stack); a = pop(stack); stack.add(intOp(a, b, 10)); break;

                // ---------- long arithmetic ----------
                case Opcodes.LADD: b = pop(stack); a = pop(stack); stack.add(longOp(a, b, 0)); break;
                case Opcodes.LSUB: b = pop(stack); a = pop(stack); stack.add(longOp(a, b, 1)); break;
                case Opcodes.LMUL: b = pop(stack); a = pop(stack); stack.add(longOp(a, b, 2)); break;
                case Opcodes.LDIV: b = pop(stack); a = pop(stack); stack.add(longOp(a, b, 3)); break;
                case Opcodes.LREM: b = pop(stack); a = pop(stack); stack.add(longOp(a, b, 4)); break;
                case Opcodes.LSHL: b = pop(stack); a = pop(stack); stack.add(longOp(a, b, 5)); break;
                case Opcodes.LSHR: b = pop(stack); a = pop(stack); stack.add(longOp(a, b, 6)); break;
                case Opcodes.LUSHR: b = pop(stack); a = pop(stack); stack.add(longOp(a, b, 7)); break;
                case Opcodes.LAND: b = pop(stack); a = pop(stack); stack.add(longOp(a, b, 8)); break;
                case Opcodes.LOR: b = pop(stack); a = pop(stack); stack.add(longOp(a, b, 9)); break;
                case Opcodes.LXOR: b = pop(stack); a = pop(stack); stack.add(longOp(a, b, 10)); break;

                // ---------- float / double ----------
                case Opcodes.FADD: b = pop(stack); a = pop(stack); stack.add(fOp(a, b, 0)); break;
                case Opcodes.FSUB: b = pop(stack); a = pop(stack); stack.add(fOp(a, b, 1)); break;
                case Opcodes.FMUL: b = pop(stack); a = pop(stack); stack.add(fOp(a, b, 2)); break;
                case Opcodes.FDIV: b = pop(stack); a = pop(stack); stack.add(fOp(a, b, 3)); break;
                case Opcodes.FREM: b = pop(stack); a = pop(stack); stack.add(fOp(a, b, 4)); break;
                case Opcodes.DADD: b = pop(stack); a = pop(stack); stack.add(dOp(a, b, 0)); break;
                case Opcodes.DSUB: b = pop(stack); a = pop(stack); stack.add(dOp(a, b, 1)); break;
                case Opcodes.DMUL: b = pop(stack); a = pop(stack); stack.add(dOp(a, b, 2)); break;
                case Opcodes.DDIV: b = pop(stack); a = pop(stack); stack.add(dOp(a, b, 3)); break;
                case Opcodes.DREM: b = pop(stack); a = pop(stack); stack.add(dOp(a, b, 4)); break;

                // ---------- unary ----------
                case Opcodes.INEG: a = pop(stack); stack.add(a.isInt() ? Value.of(-a.asInt()) : Value.top()); break;
                case Opcodes.LNEG: a = pop(stack); stack.add(a.isLong() ? Value.of(-a.asLong()) : Value.top()); break;
                case Opcodes.FNEG: a = pop(stack); stack.add(a.isFloat() ? Value.of(-a.asFloat()) : Value.top()); break;
                case Opcodes.DNEG: a = pop(stack); stack.add(a.isDouble() ? Value.of(-a.asDouble()) : Value.top()); break;

                // ---------- conversions ----------
                case Opcodes.I2L: a = pop(stack); stack.add(a.isInt() ? Value.of((long) a.asInt()) : Value.top()); break;
                case Opcodes.I2F: a = pop(stack); stack.add(a.isInt() ? Value.of((float) a.asInt()) : Value.top()); break;
                case Opcodes.I2D: a = pop(stack); stack.add(a.isInt() ? Value.of((double) a.asInt()) : Value.top()); break;
                case Opcodes.L2I: a = pop(stack); stack.add(a.isLong() ? Value.of((int) a.asLong()) : Value.top()); break;
                case Opcodes.L2F: a = pop(stack); stack.add(a.isLong() ? Value.of((float) a.asLong()) : Value.top()); break;
                case Opcodes.L2D: a = pop(stack); stack.add(a.isLong() ? Value.of((double) a.asLong()) : Value.top()); break;
                case Opcodes.F2I: a = pop(stack); stack.add(a.isFloat() ? Value.of((int) a.asFloat()) : Value.top()); break;
                case Opcodes.F2L: a = pop(stack); stack.add(a.isFloat() ? Value.of((long) a.asFloat()) : Value.top()); break;
                case Opcodes.F2D: a = pop(stack); stack.add(a.isFloat() ? Value.of((double) a.asFloat()) : Value.top()); break;
                case Opcodes.D2I: a = pop(stack); stack.add(a.isDouble() ? Value.of((int) a.asDouble()) : Value.top()); break;
                case Opcodes.D2L: a = pop(stack); stack.add(a.isDouble() ? Value.of((long) a.asDouble()) : Value.top()); break;
                case Opcodes.D2F: a = pop(stack); stack.add(a.isDouble() ? Value.of((float) a.asDouble()) : Value.top()); break;
                case Opcodes.I2B: a = pop(stack); stack.add(a.isInt() ? Value.of((byte) a.asInt()) : Value.top()); break;
                case Opcodes.I2C: a = pop(stack); stack.add(a.isInt() ? Value.of((char) a.asInt()) : Value.top()); break;
                case Opcodes.I2S: a = pop(stack); stack.add(a.isInt() ? Value.of((short) a.asInt()) : Value.top()); break;

                // ---------- comparisons ----------
                case Opcodes.LCMP: b = pop(stack); a = pop(stack); stack.add(cmpLong(a, b)); break;
                case Opcodes.FCMPL: b = pop(stack); a = pop(stack); stack.add(cmpFloat(a, b, false)); break;
                case Opcodes.FCMPG: b = pop(stack); a = pop(stack); stack.add(cmpFloat(a, b, true)); break;
                case Opcodes.DCMPL: b = pop(stack); a = pop(stack); stack.add(cmpDouble(a, b, false)); break;
                case Opcodes.DCMPG: b = pop(stack); a = pop(stack); stack.add(cmpDouble(a, b, true)); break;

                // ---------- branches ----------
                case Opcodes.IFEQ: case Opcodes.IFNE: case Opcodes.IFLT:
                case Opcodes.IFGE: case Opcodes.IFGT: case Opcodes.IFLE: {
                    a = pop(stack);
                    if (!a.isInt()) {
                        return null;
                    }
                    int c = a.asInt();
                    boolean take = cond(op, c);
                    Integer t = idx.get(((AbstractInsnNode.JumpInsn) n).target);
                                        pc = take ? t : pc + 1;
                    continue;
                }
                case Opcodes.IF_ICMPEQ: case Opcodes.IF_ICMPNE: case Opcodes.IF_ICMPLT:
                case Opcodes.IF_ICMPGE: case Opcodes.IF_ICMPGT: case Opcodes.IF_ICMPLE: {
                    b = pop(stack);
                    a = pop(stack);
                    if (!a.isInt() || !b.isInt()) {
                                                return null;
                    }
                    int c = a.asInt() - b.asInt();
                    boolean take = cond(op, c);
                    pc = take ? idx.get(((AbstractInsnNode.JumpInsn) n).target) : pc + 1;
                    continue;
                }
                case Opcodes.IF_ACMPEQ: case Opcodes.IF_ACMPNE: {
                    b = uninit(pop(stack));
                    a = uninit(pop(stack));
                    if (a == null || b == null || !isRef(a) || !isRef(b)) {
                        return null;
                    }
                    boolean eq = refsEqual(a.ref, b.ref);
                    boolean take = op == Opcodes.IF_ACMPEQ ? eq : !eq;
                    pc = take ? idx.get(((AbstractInsnNode.JumpInsn) n).target) : pc + 1;
                    continue;
                }
                case Opcodes.IFNULL: case Opcodes.IFNONNULL: {
                    a = uninit(pop(stack));
                    if (a == null || !isRef(a)) {
                        return null;
                    }
                    boolean isNull = a.isNull();
                    boolean take = op == Opcodes.IFNULL ? isNull : !isNull;
                    pc = take ? idx.get(((AbstractInsnNode.JumpInsn) n).target) : pc + 1;
                    continue;
                }
                case Opcodes.GOTO: case Opcodes.GOTO_W:
                    pc = idx.get(((AbstractInsnNode.JumpInsn) n).target);
                    continue;
                case Opcodes.JSR: case Opcodes.JSR_W: {
                    // Legacy subroutine call: push a return address, jump to target.
                    stack.add(Value.ref(new RetAddr(pc + 1)));
                    pc = idx.get(((AbstractInsnNode.JumpInsn) n).target);
                    continue;
                }
                case Opcodes.RET: {
                    Value ra = locals[((AbstractInsnNode.VarInsn) n).var];
                    if (ra != null && ra.ref instanceof RetAddr) {
                        pc = ((RetAddr) ra.ref).pc;
                        continue;
                    }
                    return null;
                }
                case Opcodes.TABLESWITCH: {
                    a = pop(stack);
                    if (!a.isInt()) {
                        return null;
                    }
                    AbstractInsnNode.TableSwitchInsn ts = (AbstractInsnNode.TableSwitchInsn) n;
                    int key = a.asInt();
                    if (key >= ts.min && key <= ts.max) {
                        pc = idx.get(ts.labels.get(key - ts.min));
                    } else {
                        pc = idx.get(ts.dflt);
                    }
                    continue;
                }
                case Opcodes.LOOKUPSWITCH: {
                    a = pop(stack);
                    if (!a.isInt()) {
                        return null;
                    }
                    AbstractInsnNode.LookupSwitchInsn ls = (AbstractInsnNode.LookupSwitchInsn) n;
                    int key = a.asInt();
                    int at = ls.keys.indexOf(Integer.valueOf(key));
                    pc = idx.get(at >= 0 ? ls.labels.get(at) : ls.dflt);
                    continue;
                }

                // ---------- array ----------
                case Opcodes.ARRAYLENGTH:
                    a = pop(stack);
                    stack.add(a != null && a.ref instanceof Arr
                            ? Value.of(((Arr) a.ref).length) : Value.top());
                    break;
                case Opcodes.NEWARRAY: {
                    int len = popInt(stack);
                    int at = ((AbstractInsnNode.IntInsn) n).operand;
                    String elem = elemType(at);
                    stack.add(len < 0 ? Value.top() : Value.ref(newArr(elem, len)));
                    break;
                }
                case Opcodes.ANEWARRAY: {
                    int len = popInt(stack);
                    stack.add(len < 0 ? Value.top() : Value.ref(newArr("L", len)));
                    break;
                }
                case Opcodes.MULTIANEWARRAY:
                    for (int i = 0; i < ((AbstractInsnNode.MultiANewArrayInsn) n).dims; i++) {
                        pop(stack);
                    }
                    stack.add(Value.ref(new Sym(((AbstractInsnNode.MultiANewArrayInsn) n).desc)));
                    break;
                case Opcodes.IALOAD: case Opcodes.LALOAD: case Opcodes.FALOAD: case Opcodes.DALOAD:
                case Opcodes.AALOAD: case Opcodes.BALOAD: case Opcodes.CALOAD: case Opcodes.SALOAD: {
                    Value idxV = pop(stack);   // index on top
                    Value arrV = pop(stack);   // array below
                    stack.add(arrayLoad(n, arrV, idxV));
                    break;
                }
                case Opcodes.IASTORE: case Opcodes.LASTORE: case Opcodes.FASTORE: case Opcodes.DASTORE:
                case Opcodes.AASTORE: case Opcodes.BASTORE: case Opcodes.CASTORE: case Opcodes.SASTORE:
                    v = pop(stack);
                    b = pop(stack); // index
                    a = pop(stack); // array
                    arrayStore(n, a, b, v);
                    break;

                // ---------- objects ----------
                case Opcodes.NEW:
                    stack.add(Value.ref(new Uninit(((AbstractInsnNode.TypeInsn) n).desc)));
                    break;
                case Opcodes.CHECKCAST:
                    // preserve value; the verifier type is a hint we can ignore
                    break;
                case Opcodes.INSTANCEOF: {
                    a = pop(stack);
                    int r = instanceOfResult(a, ((AbstractInsnNode.TypeInsn) n).desc);
                    stack.add(r < 0 ? Value.top() : Value.of(r));
                    break;
                }
                case Opcodes.GETSTATIC: {
                    AbstractInsnNode.FieldInsn f = (AbstractInsnNode.FieldInsn) n;
                    Value sv = fieldGet(f.owner, f.name, f.desc);
                    // A static field read before <clinit> assigns it has its
                    // JVM default value (0/false/null), not "unknown". ZKM's
                    // <clinit> reads its own tables lazily, so model the default.
                    if (sv != null && sv.ref instanceof Sym && sv.type == Value.REF) {
                        Value def = defaultFor(f.desc);
                        if (def != null) {
                            sv = def;
                        }
                    }
                    stack.add(sv);
                    break;
                }
                case Opcodes.GETFIELD: {
                    AbstractInsnNode.FieldInsn f = (AbstractInsnNode.FieldInsn) n;
                    a = pop(stack);
                    stack.add(fieldGet(f.owner, f.name, f.desc));
                    break;
                }
                case Opcodes.PUTSTATIC: {
                    AbstractInsnNode.FieldInsn f = (AbstractInsnNode.FieldInsn) n;
                    Value fv = pop(stack);
                    if (putstaticCapture != null) {
                        putstaticCapture.put(f.name, fv);
                    }
                    break;
                }
                case Opcodes.PUTFIELD:
                    pop(stack);
                    pop(stack);
                    break;

                // ---------- invoke ----------
                case Opcodes.INVOKEVIRTUAL: case Opcodes.INVOKESPECIAL:
                case Opcodes.INVOKESTATIC: case Opcodes.INVOKEINTERFACE: {
                    AbstractInsnNode.MethodInsn mi = (AbstractInsnNode.MethodInsn) n;
                    Value[] callArgs = popArgs(stack, mi.desc);
                    Value recv = null;
                    if (op != Opcodes.INVOKESTATIC) {
                        recv = pop(stack);
                    }
                    Value r = invoke(mi, recv, callArgs);
                    if (r == null) {
                        return null; // cannot prove result
                    }
                    if (mi.name.equals("<init>") && recv != null && recv.ref instanceof Uninit) {
                        // Constructor: the object is created by `new` and its
                        // duplicate references share the same Uninit holder.
                        // Fill it in place and push no result (void), exactly
                        // like the JVM: `new; dup; ...; invokespecial <init>`.
                        ((Uninit) recv.ref).value = r;
                    } else {
                        stack.add(r);
                    }
                    break;
                }
                case Opcodes.INVOKEDYNAMIC: {
                    AbstractInsnNode.InvokeDynamicInsn id = (AbstractInsnNode.InvokeDynamicInsn) n;
                    Value[] callArgs = popArgs(stack, id.desc);
                    Value r = invokeDynamic(id, callArgs);
                    if (r == null) {
                        return null;
                    }
                    if (!returnsVoid(id.desc)) {
                        stack.add(r);
                    }
                    break;
                }

                // ---------- monitor ----------
                case Opcodes.MONITORENTER: case Opcodes.MONITOREXIT:
                    pop(stack);
                    break;

                // ---------- returns ----------
                case Opcodes.IRETURN: case Opcodes.LRETURN: case Opcodes.FRETURN:
                case Opcodes.DRETURN: case Opcodes.ARETURN:
                    return uninit(top(stack));
                case Opcodes.RETURN:
                    return Value.top();
                case Opcodes.ATHROW:
                    // Exception-driven control flow is not modeled: a throw
                    // aborts the run as unknown (safe, never folds garbage).
                    return null;

                default:
                    // Wide-prefixed / unknown opcodes: give up.
                    return null;
            }
            pc++;
        }
        return null;
    }

    // =====================================================================
    // Helpers: stack / locals
    // =====================================================================

    private static Value pop(List<Value> s) {
        return s.remove(s.size() - 1);
    }

    private static Value top(List<Value> s) {
        return s.get(s.size() - 1);
    }

    private static boolean isRef(Value v) {
        return v != null && v.type == Value.REF;
    }

    private static void storeLocal(Value[] locals, int var, Value v) {
        locals[var] = v;
        if (v != null && (v.type == Value.LONG || v.type == Value.DOUBLE)) {
            if (var + 1 < locals.length) {
                locals[var + 1] = null;
            }
        }
    }

    private int popInt(List<Value> s) {
        Value v = pop(s);
        return v != null && v.isInt() ? v.asInt() : -1;
    }

    /** Pop arguments (excluding receiver) for a method descriptor. */
    private static Value[] popArgs(List<Value> s, String desc) {
        int argc = argCount(desc);
        Value[] out = new Value[argc];
        for (int i = argc - 1; i >= 0; i--) {
            out[i] = pop(s);
        }
        return out;
    }

    /** Number of logical parameters in a descriptor. */
    private static int argCount(String desc) {
        int i = desc.indexOf('(');
        int end = desc.indexOf(')', i);
        int n = 0;
        for (int j = i + 1; j < end; j++) {
            char c = desc.charAt(j);
            if (c == 'L') {
                while (desc.charAt(j) != ';') {
                    j++;
                }
            } else if (c == '[') {
                while (desc.charAt(j) == '[') {
                    j++;
                }
                if (desc.charAt(j) == 'L') {
                    while (desc.charAt(j) != ';') {
                        j++;
                    }
                }
            }
            n++;
        }
        return n;
    }

    // =====================================================================
    // LDC constants
    // =====================================================================

    private static Value ldcValue(Object cst) {
        if (cst instanceof Integer) {
            return Value.of(((Integer) cst).intValue());
        }
        if (cst instanceof Float) {
            return Value.of(((Float) cst).floatValue());
        }
        if (cst instanceof Long) {
            return Value.of(((Long) cst).longValue());
        }
        if (cst instanceof Double) {
            return Value.of(((Double) cst).doubleValue());
        }
        if (cst instanceof String) {
            return Value.of((String) cst);
        }
        if (cst instanceof ClassParser.ClassValue) {
            return Value.ref(new Sym("java/lang/Class:" + ((ClassParser.ClassValue) cst).name));
        }
        if (cst instanceof ClassParser.MethodTypeValue) {
            return Value.ref(new MT(((ClassParser.MethodTypeValue) cst).desc));
        }
        if (cst instanceof ClassParser.HandleValue) {
            // A CONSTANT_MethodHandle must become a real symbolic MH, otherwise
            // the bootstrap's asCollector/insertArguments/setTarget chain (all
            // java.lang.invoke calls) cannot be modelled and the constant is
            // never recovered.
            ClassParser.HandleValue hv = (ClassParser.HandleValue) cst;
            return Value.ref(MH.ofMember(hv.owner, hv.name, hv.desc,
                    opcodeForHandleKind(hv.kind)));
        }
        return Value.ref(new Sym("dynamic"));
    }

    /** Map a CONSTANT_MethodHandle reference kind to the invocation opcode. */
    private static int opcodeForHandleKind(int kind) {
        switch (kind) {
            case 1: return Opcodes.GETFIELD;     // REF_getField
            case 2: return Opcodes.GETSTATIC;    // REF_getStatic
            case 3: return Opcodes.PUTFIELD;     // REF_putField
            case 4: return Opcodes.PUTSTATIC;    // REF_putStatic
            case 5: return Opcodes.INVOKEVIRTUAL;// REF_invokeVirtual
            case 6: return Opcodes.INVOKESTATIC; // REF_invokeStatic
            case 7: return Opcodes.INVOKESPECIAL;// REF_invokeSpecial
            case 8: return Opcodes.INVOKESPECIAL;// REF_newInvokeSpecial
            case 9: return Opcodes.INVOKEINTERFACE;
            default: return Opcodes.INVOKESTATIC;
        }
    }

    // =====================================================================
    // Arithmetic
    // =====================================================================

    private static Value intOp(Value a, Value b, int op) {
        if (a == null || b == null || !a.isInt() || !b.isInt()) {
            return Value.top();
        }
        int x = a.asInt(), y = b.asInt();
        switch (op) {
            case 0: return Value.of(x + y);
            case 1: return Value.of(x - y);
            case 2: return Value.of(x * y);
            case 3: return y == 0 ? Value.top() : Value.of(x / y);
            case 4: return y == 0 ? Value.top() : Value.of(x % y);
            case 5: return Value.of(x << (y & 31));
            case 6: return Value.of(x >> (y & 31));
            case 7: return Value.of(x >>> (y & 31));
            case 8: return Value.of(x & y);
            case 9: return Value.of(x | y);
            case 10: return Value.of(x ^ y);
        }
        return Value.top();
    }

    private static Value longOp(Value a, Value b, int op) {
        if (a == null || b == null || !a.isLong()) {
            return Value.top();
        }
        long x = a.asLong();
        // LSHL / LSHR / LUSHR take an int shift amount (JVM: long << int).
        if (op >= 5 && op <= 7) {
            if (!b.isInt()) {
                return Value.top();
            }
            int sh = b.asInt();
            switch (op) {
                case 5: return Value.of(x << (sh & 63));
                case 6: return Value.of(x >> (sh & 63));
                default: return Value.of(x >>> (sh & 63));
            }
        }
        if (!b.isLong()) {
            return Value.top();
        }
        long y = b.asLong();
        switch (op) {
            case 0: return Value.of(x + y);
            case 1: return Value.of(x - y);
            case 2: return Value.of(x * y);
            case 3: return y == 0 ? Value.top() : Value.of(x / y);
            case 4: return y == 0 ? Value.top() : Value.of(x % y);
            case 8: return Value.of(x & y);
            case 9: return Value.of(x | y);
            case 10: return Value.of(x ^ y);
        }
        return Value.top();
    }

    private static Value fOp(Value a, Value b, int op) {
        if (a == null || b == null || !a.isFloat() || !b.isFloat()) {
            return Value.top();
        }
        float x = a.asFloat(), y = b.asFloat();
        switch (op) {
            case 0: return Value.of(x + y);
            case 1: return Value.of(x - y);
            case 2: return Value.of(x * y);
            case 3: return Value.of(x / y);
            case 4: return Value.of(x % y);
        }
        return Value.top();
    }

    private static Value dOp(Value a, Value b, int op) {
        if (a == null || b == null || !a.isDouble() || !b.isDouble()) {
            return Value.top();
        }
        double x = a.asDouble(), y = b.asDouble();
        switch (op) {
            case 0: return Value.of(x + y);
            case 1: return Value.of(x - y);
            case 2: return Value.of(x * y);
            case 3: return Value.of(x / y);
            case 4: return Value.of(x % y);
        }
        return Value.top();
    }

    private static boolean cond(int op, int c) {
        switch (op) {
            case Opcodes.IFEQ: case Opcodes.IF_ICMPEQ: return c == 0;
            case Opcodes.IFNE: case Opcodes.IF_ICMPNE: return c != 0;
            case Opcodes.IFLT: case Opcodes.IF_ICMPLT: return c < 0;
            case Opcodes.IFGE: case Opcodes.IF_ICMPGE: return c >= 0;
            case Opcodes.IFGT: case Opcodes.IF_ICMPGT: return c > 0;
            case Opcodes.IFLE: case Opcodes.IF_ICMPLE: return c <= 0;
        }
        return false;
    }

    private static Value cmpLong(Value a, Value b) {
        if (a == null || b == null || !a.isLong() || !b.isLong()) {
            return Value.top();
        }
        return Value.of(Long.compare(a.asLong(), b.asLong()));
    }

    private static Value cmpFloat(Value a, Value b, boolean g) {
        if (a == null || b == null || !a.isFloat() || !b.isFloat()) {
            return Value.top();
        }
        float x = a.asFloat(), y = b.asFloat();
        if (Float.isNaN(x) || Float.isNaN(y)) {
            return Value.of(g ? 1 : -1);
        }
        return Value.of(Float.compare(x, y));
    }

    private static Value cmpDouble(Value a, Value b, boolean g) {
        if (a == null || b == null || !a.isDouble() || !b.isDouble()) {
            return Value.top();
        }
        double x = a.asDouble(), y = b.asDouble();
        if (Double.isNaN(x) || Double.isNaN(y)) {
            return Value.of(g ? 1 : -1);
        }
        return Value.of(Double.compare(x, y));
    }

    // =====================================================================
    // Arrays
    // =====================================================================

    private static String elemType(int newarrayOperand) {
        switch (newarrayOperand) {
            case 4: return "Z";     // boolean
            case 5: return "C";     // char
            case 6: return "F";     // float
            case 7: return "D";     // double
            case 8: return "B";     // byte
            case 9: return "S";     // short
            case 10: return "I";    // int
            case 11: return "J";    // long
        }
        return "L";
    }

    private static Arr newArr(String elem, int len) {
        switch (elem) {
            case "Z": case "B": return new Arr("B", new byte[len], len);
            case "C": return new Arr("C", new char[len], len);
            case "S": return new Arr("S", new short[len], len);
            case "I": return new Arr("I", new int[len], len);
            case "J": return new Arr("J", new long[len], len);
            case "F": return new Arr("F", new float[len], len);
            case "D": return new Arr("D", new double[len], len);
            default: return new Arr("L", new Value[len], len);
        }
    }

    private static Value arrayLoad(AbstractInsnNode n, Value arrV, Value idxV) {
        arrV = uninit(arrV);
        if (arrV == null || idxV == null || arrV.ref == null || !(arrV.ref instanceof Arr)) {
            return Value.top();
        }
        Arr arr = (Arr) arrV.ref;
        if (!idxV.isInt() || idxV.asInt() < 0 || idxV.asInt() >= arr.length) {
            return Value.top();
        }
        int i = idxV.asInt();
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

    private static void arrayStore(AbstractInsnNode n, Value arrV, Value idxV, Value val) {
        arrV = uninit(arrV);
        idxV = uninit(idxV);
        val = uninit(val);
                if (arrV == null || idxV == null || arrV.ref == null || !(arrV.ref instanceof Arr)) {
            return;
        }
        Arr arr = (Arr) arrV.ref;
        if (!idxV.isInt() || idxV.asInt() < 0 || idxV.asInt() >= arr.length) {
            return;
        }
        int i = idxV.asInt();
        switch (arr.elem) {
            case "B": ((byte[]) arr.data)[i] = val != null && val.isInt() ? (byte) val.asInt() : 0; break;
            case "C": ((char[]) arr.data)[i] = val != null && val.isInt() ? (char) val.asInt() : 0; break;
            case "S": ((short[]) arr.data)[i] = val != null && val.isInt() ? (short) val.asInt() : 0; break;
            case "I": ((int[]) arr.data)[i] = val != null && val.isInt() ? val.asInt() : 0; break;
            case "J": ((long[]) arr.data)[i] = val != null && val.isLong() ? val.asLong() : 0L; break;
            case "F": ((float[]) arr.data)[i] = val != null && val.isFloat() ? val.asFloat() : 0f; break;
            case "D": ((double[]) arr.data)[i] = val != null && val.isDouble() ? val.asDouble() : 0d; break;
            default: ((Value[]) arr.data)[i] = val; break;
        }
    }

    // =====================================================================
    // Fields (limited: well-known constant statics + <clinit> resolution)
    // =====================================================================

    private Value fieldGet(String owner, String name, String desc) {
        if ("java/lang/Character".equals(owner)) {
            if ("MAX_VALUE".equals(name)) {
                return Value.of((int) Character.MAX_VALUE);
            }
            if ("MIN_VALUE".equals(name)) {
                return Value.of((int) Character.MIN_VALUE);
            }
        }
        if ("java/lang/Integer".equals(owner)) {
            if ("MAX_VALUE".equals(name)) {
                return Value.of(Integer.MAX_VALUE);
            }
            if ("MIN_VALUE".equals(name)) {
                return Value.of(Integer.MIN_VALUE);
            }
        }
        if ("java/lang/Long".equals(owner)) {
            if ("MAX_VALUE".equals(name)) {
                return Value.of(Long.MAX_VALUE);
            }
            if ("MIN_VALUE".equals(name)) {
                return Value.of(Long.MIN_VALUE);
            }
        }
        // Primitive wrapper class constants (X.TYPE), used heavily by ZKM's
        // member-spec tables. These are Class objects (int.class, long.class),
        // not int constants, so model them as ClassRef with the primitive name.
        if ("TYPE".equals(name) && desc.equals("Ljava/lang/Class;")) {
            String boxed = primitiveBoxed(owner);
            if (boxed != null) {
                return Value.ref(new ClassRef(boxed));
            }
        }
        // Resolve a static field's value from the owner's <clinit>.
        Map<String, Value> statics = staticsOf(owner);
        if (statics.containsKey(name)) {
            return statics.get(name);
        }
        return Value.ref(new Sym("field:" + owner + "." + name));
    }

    /** JVM default value for a field descriptor, or null for references. */
    private static Value defaultFor(String desc) {
        if (desc == null || desc.isEmpty()) {
            return null;
        }
        switch (desc.charAt(0)) {
            case 'Z': case 'B': case 'C': case 'S': case 'I':
                return Value.of(0);
            case 'J':
                return Value.of(0L);
            case 'F':
                return Value.of(0f);
            case 'D':
                return Value.of(0d);
            default:
                return null;
        }
    }

    /** Primitive class name for a wrapper's {@code .TYPE} field, or null. */
    private static String primitiveBoxed(String owner) {
        if ("java/lang/Integer".equals(owner)) return "int";
        if ("java/lang/Long".equals(owner)) return "long";
        if ("java/lang/Short".equals(owner)) return "short";
        if ("java/lang/Byte".equals(owner)) return "byte";
        if ("java/lang/Character".equals(owner)) return "char";
        if ("java/lang/Boolean".equals(owner)) return "boolean";
        if ("java/lang/Float".equals(owner)) return "float";
        if ("java/lang/Double".equals(owner)) return "double";
        if ("java/lang/Void".equals(owner)) return "void";
        return null;
    }

    /** Interpret the owner's {@code <clinit>} to capture static field values. */
    private Map<String, Value> staticsOf(String owner) {
        Map<String, Value> cached = staticValues.get(owner);
        if (cached != null) {
            return cached;
        }
        Map<String, Value> m = new HashMap<String, Value>();
        staticValues.put(owner, m);
        // Run <clinit> unless we're already too deep. The staticValues cache
        // (set above) prevents re-entering the same class, so this only caps
        // runaway cross-class chains; the `call` guard (depth > 8) is tighter.
        if (resolver != null && depth < 16) {
            ClassNode.MethodNode clinit = resolver.resolve(owner, "<clinit>", "()V");
            if (clinit != null && clinit.insns != null) {
                ClassNode prevOwner = contextOwner;
                if (classResolver != null) {
                    contextOwner = classResolver.findClass(owner);
                }
                Map<String, Value> prev = putstaticCapture;
                putstaticCapture = m;
                depth++;
                try {
                    runMethod(clinit, new Value[0]);
                } catch (Throwable ignore) {
                    // capture what we can
                } finally {
                    putstaticCapture = prev;
                    contextOwner = prevOwner;
                    depth--;
                }
            }
        }
        return m;
    }

    // =====================================================================
    // Invocation: JDK modeling + helper inlining
    // =====================================================================

    private Value invoke(AbstractInsnNode.MethodInsn mi, Value recv, Value[] args) {
        Value result = computeInvoke(mi, recv, args);
        if (observer != null) {
            try {
                observer.call(mi, recv, args, result);
            } catch (Throwable ignore) {
                // observer must never break execution
            }
        }
        return result;
    }

    private Value computeInvoke(AbstractInsnNode.MethodInsn mi, Value recv, Value[] args) {
        String owner = mi.owner;
        String name = mi.name;
        String desc = mi.desc;
        // Unwrap `new`-created objects that <init> has since initialized, so
        // modelCall sees the real value (e.g. intern on a fresh String).
        recv = uninit(recv);
        if (args != null) {
            for (int i = 0; i < args.length; i++) {
                args[i] = uninit(args[i]);
            }
        }
        Value r = modelCall(owner, name, desc, recv, args);
        if (r != null) {
            return r;
        }
        // Native layer: delegate unmodeled JDK methods to the real JVM so all
        // JDK native semantics (charsets, crypto, reflection, ...) are exact.
        if (isJdkClass(owner)) {
            Value jr = jvmDelegate(owner, name, desc, recv, args);
            if (jr != null) {
                return jr;
            }
        }
        // Inline same-package / simple helpers, but never <init> from another object.
        if (op(mi) == Opcodes.INVOKESTATIC && !name.equals("<init>")) {
            Value in = call(owner, name, desc, args);
            if (in != null) {
                return in;
            }
        }
        return null;
    }

    /** Observer of every call site executed by {@link #run}. */
    public interface CallObserver {
        void call(AbstractInsnNode.MethodInsn mi, Value recv, Value[] args, Value result);
    }

    private CallObserver observer;

    /** Set a call-site observer (or {@code null}) for subsequent runs. */
    public void setObserver(CallObserver o) {
        this.observer = o;
    }

    private static boolean isJdkClass(String owner) {
        return owner.startsWith("java/") || owner.startsWith("javax/")
                || owner.startsWith("sun/") || owner.startsWith("jdk/")
                || owner.startsWith("com/sun/");
    }

    private static int op(AbstractInsnNode.MethodInsn mi) {
        return mi.opcode;
    }

    /**
     * Native-layer delegation: reflectively invoke a real JDK method with the
     * known-constant arguments, so JDK semantics are exactly the JVM's. Values
     * that are symbolic (not constant) cannot be delegated, and opaque real
     * objects (e.g. a {@code Cipher}) are passed through untouched so a chain
     * of calls (Cipher.getInstance → init → doFinal) stays connected.
     */
    private Value jvmDelegate(String owner, String name, String desc, Value recv, Value[] args) {
        try {
            Class<?> c = Class.forName(owner.replace('/', '.'), false,
                    Interpreter.class.getClassLoader());
            Object[] jargs = new Object[args.length];
            for (int i = 0; i < args.length; i++) {
                jargs[i] = toJava(args[i]);
                if (jargs[i] == null) {
                                        return null;
                }
            }
            Object recvObj = recv == null ? null : toJava(recv);
            if (recv != null && recvObj == null) {
                                return null;
            }
            if (name.equals("<init>")) {
                java.lang.reflect.Constructor<?> ctor = findConstructor(c, desc, jargs);
                if (ctor == null) {
                                        return null;
                }
                Object result = ctor.newInstance(jargs);
                return fromJava(result, 'L');
            }
            java.lang.reflect.Method m = findMethod(c, name, desc, jargs);
            if (m == null) {
                                return null;
            }
            Object result = m.invoke(recvObj, jargs);
            return fromJava(result, returnType(desc));
        } catch (Throwable t) {
                        return null;
        }
    }

    /** Find the constructor whose descriptor matches {@code desc}. */
    private static java.lang.reflect.Constructor<?> findConstructor(Class<?> c, String desc,
                                                                    Object[] jargs) {
        Class<?>[] want = paramTypes(desc);
        for (java.lang.reflect.Constructor<?> m : c.getConstructors()) {
            Class<?>[] mt = m.getParameterTypes();
            if (mt.length != want.length) {
                continue;
            }
            if (matches(mt, want)) {
                return m;
            }
        }
        java.lang.reflect.Constructor<?> best = null;
        for (java.lang.reflect.Constructor<?> m : c.getConstructors()) {
            Class<?>[] mt = m.getParameterTypes();
            if (mt.length != want.length) {
                continue;
            }
            if (best == null && assignable(mt, want)) {
                best = m;
            }
        }
        return best;
    }

    /** Convert a constant {@link Value} to a real Java object, or null. */
    private static Object toJava(Value v) {
        if (v == null) {
            return null;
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
        if (v.isString()) {
            return v.asString();
        }
        if (v.type == Value.REF && v.ref instanceof Arr) {
            Arr a = (Arr) v.ref;
            switch (a.elem) {
                case "B": return a.data;
                case "C": return a.data;
                case "S": return a.data;
                case "I": return a.data;
                case "J": return a.data;
                case "F": return a.data;
                case "D": return a.data;
                default: return a.data;
            }
        }
        if (v.type == Value.REF && v.ref instanceof SB) {
            SB sb = (SB) v.ref;
            return sb.content;
        }
        if (v.type == Value.REF && v.ref != null) {
            // Opaque real object (e.g. a Cipher).
            return v.ref;
        }
        return null;
    }

    /** Convert a real Java result to a {@link Value}. */
    private static Value fromJava(Object result, char ret) {
        if (ret == 'V') {
            return Value.top();
        }
        if (result == null) {
            return Value.ref(null);
        }
        if (result instanceof Integer) {
            return Value.of((Integer) result);
        }
        if (result instanceof Long) {
            return Value.of((Long) result);
        }
        if (result instanceof Float) {
            return Value.of((Float) result);
        }
        if (result instanceof Double) {
            return Value.of((Double) result);
        }
        if (result instanceof Boolean) {
            return Value.of((Boolean) result ? 1 : 0);
        }
        if (result instanceof Character) {
            return Value.of((int) (Character) result);
        }
        if (result instanceof Byte) {
            return Value.of(((Byte) result).intValue());
        }
        if (result instanceof Short) {
            return Value.of(((Short) result).intValue());
        }
        if (result instanceof String) {
            return Value.of((String) result);
        }
        if (result instanceof byte[]) {
            byte[] b = (byte[]) result;
            return Value.ref(new Arr("B", b, b.length));
        }
        if (result instanceof char[]) {
            char[] b = (char[]) result;
            return Value.ref(new Arr("C", b, b.length));
        }
        if (result instanceof int[]) {
            int[] b = (int[]) result;
            return Value.ref(new Arr("I", b, b.length));
        }
        if (result instanceof long[]) {
            long[] b = (long[]) result;
            return Value.ref(new Arr("J", b, b.length));
        }
        if (result instanceof short[]) {
            short[] b = (short[]) result;
            return Value.ref(new Arr("S", b, b.length));
        }
        if (result instanceof float[]) {
            float[] b = (float[]) result;
            return Value.ref(new Arr("F", b, b.length));
        }
        if (result instanceof double[]) {
            double[] b = (double[]) result;
            return Value.ref(new Arr("D", b, b.length));
        }
        return Value.ref(result);
    }

    private static char returnType(String desc) {
        return desc.charAt(desc.indexOf(')') + 1);
    }

    private static java.lang.reflect.Method findMethod(Class<?> c, String name, String desc,
                                                       Object[] jargs) throws Exception {
        if (name.equals("<init>")) {
            return null; // constructors handled via newInstance path
        }
        Class<?>[] want = paramTypes(desc);
        java.lang.reflect.Method best = null;
        for (java.lang.reflect.Method m : c.getMethods()) {
            if (!m.getName().equals(name)) {
                continue;
            }
            Class<?>[] mt = m.getParameterTypes();
            if (mt.length != want.length) {
                continue;
            }
            if (matches(mt, want)) {
                return m;
            }
            if (best == null && assignable(mt, want)) {
                best = m;
            }
        }
        return best;
    }

    private static boolean matches(Class<?>[] mt, Class<?>[] want) {
        for (int i = 0; i < mt.length; i++) {
            if (!mt[i].equals(want[i])) {
                return false;
            }
        }
        return true;
    }

    private static boolean assignable(Class<?>[] mt, Class<?>[] want) {
        for (int i = 0; i < mt.length; i++) {
            Class<?> a = mt[i], b = want[i];
            if (a.isPrimitive() || b.isPrimitive()) {
                if (!a.equals(b)) {
                    return false;
                }
            } else if (!a.isAssignableFrom(b)) {
                return false;
            }
        }
        return true;
    }

    private static Class<?>[] paramTypes(String desc) {
        int i = desc.indexOf('(');
        int end = desc.indexOf(')', i);
        java.util.List<Class<?>> out = new java.util.ArrayList<Class<?>>();
        for (int j = i + 1; j < end; j++) {
            char c = desc.charAt(j);
            if (c == '[') {
                int dims = 0;
                while (desc.charAt(j) == '[') {
                    j++;
                    dims++;
                }
                Class<?> comp;
                if (desc.charAt(j) == 'L') {
                    int nameStart = j + 1;
                    while (desc.charAt(j) != ';') {
                        j++;
                    }
                    comp = loadClass(desc.substring(nameStart, j));
                } else {
                    comp = primitive(desc.charAt(j));
                }
                // Build a JDK array class of the right dimensionality.
                Class<?> arr = comp;
                for (int d = 0; d < dims; d++) {
                    arr = java.lang.reflect.Array.newInstance(arr, 0).getClass();
                }
                out.add(arr);
            } else if (c == 'L') {
                int nameStart = j + 1;
                while (desc.charAt(j) != ';') {
                    j++;
                }
                String internal = desc.substring(nameStart, j);
                out.add(loadClass(internal));
            } else {
                out.add(primitive(c));
            }
        }
        return out.toArray(new Class<?>[0]);
    }

    /** Load a JDK class by internal name (slashes), falling back to Object. */
    private static Class<?> loadClass(String internal) {
        try {
            return Class.forName(internal.replace('/', '.'), false,
                    Interpreter.class.getClassLoader());
        } catch (Throwable t) {
            return Object.class;
        }
    }

    private static Class<?> primitive(char c) {
        switch (c) {
            case 'B': return Byte.TYPE;
            case 'C': return Character.TYPE;
            case 'D': return Double.TYPE;
            case 'F': return Float.TYPE;
            case 'I': return Integer.TYPE;
            case 'J': return Long.TYPE;
            case 'S': return Short.TYPE;
            case 'Z': return Boolean.TYPE;
        }
        return Object.class;
    }

    private Value invokeDynamic(AbstractInsnNode.InvokeDynamicInsn id, Value[] args) {
        // String concat: name makeConcatWithConstants / makeConcat
        if (id.name.startsWith("makeConcat")) {
            StringBuilder sb = new StringBuilder();
            for (Value a : args) {
                String s = stringOf(a);
                if (s == null) {
                    return null;
                }
                sb.append(s);
            }
            return Value.of(sb.toString());
        }
        // Bootstrap constant folding: if the bootstrap builds a constant
        // CallSite, fold to that constant (dynamic args are dropped).
        Value c = resolveIndy(contextOwner, id, args);
        if (c != null) {
            return c;
        }
        return null;
    }

    /**
     * Resolve the constant produced by an {@code invokedynamic} whose bootstrap
     * builds a constant CallSite target. The dynamic arguments are dropped, so
     * the result is the constant resolved by the bootstrap. Returns {@code null}
     * when the bootstrap is not interpretable / not constant.
     *
     * <p>Generic: no obfuscator-specific names are matched. The bootstrap
     * method body is interpreted with the same {@link Interpreter} (so any
     * decryptor it calls is folded), and the constant carried by the
     * {@code MethodHandles.constant} / member handle stored via
     * {@code MutableCallSite.setTarget} is extracted.
     */
    public Value resolveIndy(ClassNode owner, AbstractInsnNode.InvokeDynamicInsn id, Value[] args) {
        if (id == null) {
            return null;
        }
        if (args != null) {
            for (Value a : args) {
                if (a == null || !isConstantVal(a)) {
                    return null;
                }
            }
        }
        if (owner == null || owner.bootstrapMethods == null) {
            return null;
        }
        int idx = id.bsmIndex;
        if (idx < 0 || idx >= owner.bootstrapMethods.size()) {
            return null;
        }
        ClassNode.BootstrapMethod bsm = owner.bootstrapMethods.get(idx);
        if (bsm == null || bsm.owner == null) {
            return null;
        }
        ClassNode.MethodNode bsmMethod = resolveMethod(bsm.owner, bsm.name, bsm.desc);
        if (bsmMethod == null || bsmMethod.insns == null) {
            return null;
        }
        // Invoke the bootstrap with (Lookup, String name, MethodType).
        Value[] bsmArgs = new Value[3];
        bsmArgs[0] = Value.ref(new LookupRef(owner.thisName));
        bsmArgs[1] = Value.of(id.name);
        bsmArgs[2] = Value.ref(new MT(id.desc));
        Value r = call(bsm.owner, bsm.name, bsm.desc, bsmArgs);
        if (r == null) {
            return null;
        }
        if (r.ref instanceof MCS) {
            Value c = ((MCS) r.ref).targetConst;
            if (c != null) {
                return c;
            }
            Value t = ((MCS) r.ref).target;
            if (t != null && t.ref instanceof MH) {
                // Executing the target runs the obfuscator's reflection cache
                // (e.g. ZKM's h.c writes the resolved Field back into a static
                // array via AASTORE). Snapshot and restore so the side effects
                // never leak into the main static model.
                Map<String, Map<String, Value>> snap = snapshotStatics();
                try {
                    Value inv = invokeHandle(t, args);
                                        if (inv != null && isConstantVal(inv) && typeMatches(id.desc, inv)) {
                        return inv;
                    }
                    if (inv != null && returnsVoid(id.desc)) {
                        // Void-returning sites (e.g. a field setter gate inside
                        // <clinit>) carry a legitimate side effect: the write
                        // must be kept for the rest of the enclosing <clinit>.
                        // Return a void marker so the run continues; skip the
                        // snapshot restore below to preserve the write.
                        snap = null;
                        return Value.top();
                    }
                } catch (Throwable ignore) {
                    // best-effort: unresolved indy falls through
                } finally {
                    if (snap != null) {
                        restoreStatics(snap);
                    }
                }
            }
        }
        if (r.ref instanceof MH) {
            Value c = constOfHandle((MH) r.ref);
            if (c != null) {
                return c;
            }
        }
        // Fall back to the engine hook (decryptor matching + reflection capture).
        if (indyResolver != null) {
            try {
                return indyResolver.resolve(owner, id, args);
            } catch (Throwable ignore) {
                return null;
            }
        }
        return null;
    }

    private ClassNode.MethodNode resolveMethod(String owner, String name, String desc) {
        if (resolver == null) {
            return null;
        }
        return resolver.resolve(owner, name, desc);
    }

    private static boolean isConstantVal(Value v) {
        if (v == null) {
            return false;
        }
        return v.isConstant() || (v.ref instanceof Arr);
    }

    /** The class whose method is currently being interpreted (for indy owner). */
    private ClassNode contextOwner;

    /** Set the class context for the next interpretation (transformer calls). */
    public void setContextOwner(ClassNode cn) {
        this.contextOwner = cn;
    }

    /** Set a class resolver (used to find the indy owner for each method). */
    public void setClassResolver(ClassResolver r) {
        this.classResolver = r;
    }

    /** Set the external indy-constant resolver hook (engine-level fallback). */
    public void setIndyResolver(IndyResolver r) {
        this.indyResolver = r;
    }

    private static String stringOf(Value v) {
        if (v == null) {
            return null;
        }
        if (v.isString()) {
            return v.asString();
        }
        if (v.isInt()) {
            return String.valueOf(v.asInt());
        }
        if (v.isLong()) {
            return String.valueOf(v.asLong());
        }
        if (v.isFloat()) {
            return String.valueOf(v.asFloat());
        }
        if (v.isDouble()) {
            return String.valueOf(v.asDouble());
        }
        return null;
    }

    /**
     * Model a JDK method call. Returns a constant {@link Value} if the call
     * can be evaluated statically, otherwise {@code null} (unmodeled).
     */
    private Value modelCall(String owner, String name, String desc, Value recv, Value[] a) {
        if ("java/lang/StringBuilder".equals(owner) || "java/lang/StringBuffer".equals(owner)) {
            return modelSB(name, desc, recv, a);
        }
        if ("java/lang/String".equals(owner)) {
            return modelString(name, desc, recv, a);
        }
        if ("java/lang/Character".equals(owner)) {
            return modelCharacter(name, desc, a);
        }
        if ("java/lang/Integer".equals(owner)) {
            return modelInteger(name, desc, a);
        }
        if ("java/lang/Long".equals(owner)) {
            return modelLong(name, desc, a);
        }
        if ("java/lang/Math".equals(owner)) {
            return modelMath(name, desc, a);
        }
        if ("java/lang/System".equals(owner) && "arraycopy".equals(name)) {
            return modelArraycopy(a);
        }
        // ---- java.lang.invoke machinery (bootstrap interpretation) ----
        Value inv = modelInvoke(owner, name, desc, recv, a);
        if (inv != null) {
            return inv;
        }
        return null;
    }

    // =====================================================================
    // java.lang.invoke machinery
    // =====================================================================

    private Value modelInvoke(String owner, String name, String desc, Value recv, Value[] a) {
        if (owner.startsWith("java/lang/invoke/MethodHandles")) {
            if (name.equals("constant")) {
                // MethodHandles.constant(Class, Object) -> MH(const)
                if (a.length >= 2) {
                    return Value.ref(MH.ofConstant(a[1]));
                }
                return null;
            }
            if (name.equals("dropArguments")) {
                // dropArguments(MH, int pos, Class[] types): the dropped args
                // are ignored by the target, so the constant is preserved and
                // the wrapper is recorded for argument unwinding.
                if (a.length >= 1 && a[0].ref instanceof MH) {
                    int pos = a.length >= 2 && a[1].isInt() ? a[1].asInt() : 0;
                    String[] cls = a.length >= 3 ? classNamesOf(a[2]) : null;
                    return Value.ref(((MH) a[0].ref).wrap(1, pos, null, cls, null));
                }
                return a.length >= 1 ? a[0] : null;
            }
            if (name.equals("explicitCastArguments")) {
                if (a.length >= 1 && a[0].ref instanceof MH) {
                    MT t = a.length >= 2 && a[1].ref instanceof MT ? (MT) a[1].ref : null;
                    return Value.ref(((MH) a[0].ref).wrap(3, 0, null, null, t));
                }
                return a.length >= 1 ? a[0] : null;
            }
            if (name.equals("insertArguments")) {
                // insertArguments(MH, int pos, Object... args): the bound args
                // are prepended on invocation.
                if (a.length >= 1 && a[0].ref instanceof MH) {
                    int pos = a.length >= 2 && a[1].isInt() ? a[1].asInt() : 0;
                    Object[] bound = a.length >= 3 && a[2].ref instanceof Arr
                            ? arrElements((Arr) a[2].ref) : null;
                    return Value.ref(((MH) a[0].ref).wrap(2, pos, bound, null, null));
                }
                return a.length >= 1 ? a[0] : null;
            }
            if (name.equals("lookup") || name.equals("publicLookup")) {
                return Value.ref(new LookupRef(null));
            }
            if (name.equals("arrayElementGetter") || name.equals("arrayElementSetter")) {
                return null;
            }
            if (owner.equals("java/lang/invoke/MethodHandles$Lookup")) {
                // fall through to the Lookup member-resolution branch below
            } else {
                return null;
            }
        }
        if (owner.equals("java/lang/invoke/MethodType")) {
            if (name.equals("methodType")) {
                // methodType(Class ret, Class... params) -> MT(desc)
                String d = methodTypeDesc(a);
                return d == null ? null : Value.ref(new MT(d));
            }
            if (name.equals("parameterCount")) {
                if (recv != null && recv.ref instanceof MT) {
                    return Value.of(argCount(((MT) recv.ref).desc));
                }
                return null;
            }
            if (name.equals("toString")) {
                if (recv != null && recv.ref instanceof MT) {
                    return Value.of(prettyType(((MT) recv.ref).desc));
                }
                return null;
            }
            return null;
        }
        if (owner.equals("java/lang/invoke/MethodHandle")) {
            if (name.equals("invoke") || name.equals("invokeExact")) {
                return invokeHandle(recv, a);
            }
            if (name.equals("asCollector")) {
                if (recv != null && recv.ref instanceof MH) {
                    int count = a.length >= 2 && a[1].isInt() ? a[1].asInt() : 0;
                    return Value.ref(((MH) recv.ref).wrap(5, count, null, null, null));
                }
                return recv;
            }
            if (name.equals("asSpreader")) {
                if (recv != null && recv.ref instanceof MH) {
                    int count = a.length >= 2 && a[1].isInt() ? a[1].asInt() : 0;
                    return Value.ref(((MH) recv.ref).wrap(4, count, null, null, null));
                }
                return recv;
            }
            if (name.equals("bindTo")) {
                if (recv != null && recv.ref instanceof MH) {
                    return Value.ref(((MH) recv.ref).wrap(2, 0,
                            new Object[]{a.length >= 1 ? a[0] : null}, null, null));
                }
                return recv;
            }
            if (name.equals("asType") || name.equals("asVarargsCollector")) {
                if (recv != null && recv.ref instanceof MH) {
                    return Value.ref(((MH) recv.ref).wrap(3, 0, null, null, null));
                }
                return recv;
            }
            if (name.equals("type")) {
                return Value.ref(new MT("(Ljava/lang/Object;)Ljava/lang/Object;"));
            }
            return null;
        }
        if (owner.equals("java/lang/invoke/MutableCallSite")
                || owner.equals("java/lang/invoke/CallSite")) {
            if (name.equals("<init>")) {
                // MutableCallSite(MethodType)
                return Value.ref(new MCS());
            }
            if (name.equals("setTarget")) {
                if (recv != null && recv.ref instanceof MCS && a.length >= 1) {
                    MCS cs = (MCS) recv.ref;
                    Value h = a[0];
                    cs.target = h;
                    if (h != null && h.ref instanceof MH) {
                        Value c = constOfHandle((MH) h.ref);
                        if (c != null) {
                            cs.targetConst = c;
                        }
                    }
                }
                return Value.top();
            }
            if (name.equals("getTarget")) {
                if (recv != null && recv.ref instanceof MCS) {
                    Value c = ((MCS) recv.ref).targetConst;
                    return c == null ? Value.ref(null) : Value.ref(MH.ofConstant(c));
                }
                return null;
            }
            if (name.equals("dynamicInvoker")) {
                return null;
            }
            return null;
        }
        if (owner.equals("java/lang/invoke/MethodHandles$Lookup")) {
            // Lookup.findStatic/findVirtual/findSpecial/findGetter/findSetter/...
            String memberName = memberFromLookup(name);
            if (memberName != null) {
                if (a.length >= 3) {
                    String cls = classInternal(a[0]);
                    String mName = a[1].isString() ? a[1].asString() : null;
                    // findStatic/findVirtual/findSpecial take (Class, String, MethodType);
                    // findGetter/findSetter take (Class, String, Class). Derive the
                    // member descriptor from whichever form is used.
                    String mDesc = null;
                    if (a[2] != null && a[2].ref instanceof MT) {
                        mDesc = ((MT) a[2].ref).desc;
                    } else if (a.length >= 4 && a[3] != null && a[3].ref instanceof MT) {
                        mDesc = ((MT) a[3].ref).desc;
                    } else {
                        String ft = a.length >= 3 ? classToDesc(a[2]) : null;
                        if (ft != null) {
                            mDesc = memberFromLookup(name) != null && isFieldLookup(name)
                                    ? (name.endsWith("Getter") ? "()" + ft : "(" + ft + ")V")
                                    : ft;
                        }
                    }
                                        if (cls == null || mName == null || mDesc == null) {
                        return null;
                    }
                    int op = opcodeForLookup(name);
                    return Value.ref(MH.ofMember(cls, mName, mDesc, op));
                }
            }
            return null;
        }
        if (owner.equals("java/lang/Class")) {
            if (name.equals("forName")) {
                if (a.length >= 1 && a[0].isString()) {
                    return Value.ref(new ClassRef(a[0].asString().replace('.', '/')));
                }
                return null;
            }
            if (name.equals("getDeclaredMethods")) {
                                if (classResolver != null) {
                    String cls = classInternal(recv);
                    if (cls != null) {
                        ClassNode cn = classResolver.findClass(cls);
                        if (cn != null) {
                            int n = cn.methods.size();
                            Value[] arr = new Value[n];
                            for (int i = 0; i < n; i++) {
                                ClassNode.MethodNode m = cn.methods.get(i);
                                arr[i] = Value.ref(new MethodRef(cls, m.name, m.desc));
                            }
                            return Value.ref(new Arr("Ljava/lang/reflect/Method;", arr, n));
                        }
                    }
                }
                return null;
            }
            if (name.equals("getDeclaredFields")) {
                if (classResolver != null) {
                    String cls = classInternal(recv);
                    if (cls != null) {
                        ClassNode cn = classResolver.findClass(cls);
                        if (cn != null && cn.fields != null) {
                            int n = cn.fields.size();
                            Value[] arr = new Value[n];
                            for (int i = 0; i < n; i++) {
                                ClassNode.FieldNode f = cn.fields.get(i);
                                arr[i] = Value.ref(new FieldRef(cls, f.name, f.desc));
                            }
                            return Value.ref(new Arr("Ljava/lang/reflect/Field;", arr, n));
                        }
                    }
                }
                return null;
            }
            if (name.equals("getDeclaredMethod") || name.equals("getMethod")) {
                if (a.length >= 2 && a[1].isString()) {
                    String cls = classInternal(recv);
                    if (cls != null) {
                        String mName = a[1].asString();
                        String mDesc = a.length >= 3 ? classArrayDesc(a[2]) : "()V";
                        return mDesc == null ? null : Value.ref(new MethodRef(cls, mName, mDesc));
                    }
                }
                return null;
            }
            if (name.equals("getDeclaredField") || name.equals("getField")) {
                if (a.length >= 1 && a[0].isString()) {
                    String cls = classInternal(recv);
                    if (cls != null) {
                        return Value.ref(new FieldRef(cls, a[0].asString(), "L" + cls + ";"));
                    }
                }
                return null;
            }
            if (name.equals("getName")) {
                String cls = classInternal(recv);
                if (cls != null) {
                    return Value.of(cls.replace('/', '.'));
                }
                return null;
            }
            if (name.equals("getSuperclass")) {
                String cls = classInternal(recv);
                if (cls != null) {
                    String sup = superNameOf(cls);
                    return Value.ref(new ClassRef(sup == null ? "java/lang/Object" : sup));
                }
                return null;
            }
            return null;
        }
        if (owner.equals("java/lang/reflect/Method")) {
            if (name.equals("invoke")) {
                if (recv != null && recv.ref instanceof MethodRef) {
                    return invokeMethodRef((MethodRef) recv.ref, a);
                }
                return null;
            }
            if (name.equals("getDeclaringClass")) {
                if (recv != null && recv.ref instanceof MethodRef) {
                    return Value.ref(new ClassRef(((MethodRef) recv.ref).owner));
                }
                return null;
            }
            if (name.equals("getName")) {
                if (recv != null && recv.ref instanceof MethodRef) {
                    return Value.of(((MethodRef) recv.ref).name);
                }
                return null;
            }
            if (name.equals("getReturnType")) {
                if (recv != null && recv.ref instanceof MethodRef) {
                    return Value.ref(new ClassRef(returnTypeName(((MethodRef) recv.ref).desc)));
                }
                return null;
            }
            if (name.equals("getParameterTypes")) {
                if (recv != null && recv.ref instanceof MethodRef) {
                    return paramClassArray((MethodRef) recv.ref);
                }
                return null;
            }
            return null;
        }
        if (owner.equals("java/lang/reflect/Field")) {
            if (name.equals("getDeclaringClass")) {
                if (recv != null && recv.ref instanceof FieldRef) {
                    return Value.ref(new ClassRef(((FieldRef) recv.ref).owner));
                }
                return null;
            }
            if (name.equals("getName")) {
                if (recv != null && recv.ref instanceof FieldRef) {
                    return Value.of(((FieldRef) recv.ref).name);
                }
                return null;
            }
            if (name.equals("getType")) {
                if (recv != null && recv.ref instanceof FieldRef) {
                    return Value.ref(new ClassRef(returnTypeName(((FieldRef) recv.ref).desc)));
                }
                return null;
            }
            return null;
        }
        return null;
    }

    /** True if {@code v} is type-compatible with the return type of {@code desc}. */
    private static boolean typeMatches(String desc, Value v) {
        if (desc == null || v == null) {
            return false;
        }
        int e = desc.indexOf(')');
        if (e < 0) {
            return false;
        }
        String ret = desc.substring(e + 1);
        if (ret.length() == 0) {
            return false;
        }
        char c0 = ret.charAt(0);
        switch (c0) {
            case 'V': return false;
            case 'I': case 'Z': case 'B': case 'C': case 'S': return v.isInt();
            case 'J': return v.isLong();
            case 'F': return v.isFloat();
            case 'D': return v.isDouble();
            default: return v.isNull() || v.ref != null;
        }
    }

    /** True if a method descriptor returns {@code void}. */
    private static boolean returnsVoid(String desc) {
        if (desc == null) {
            return false;
        }
        int e = desc.indexOf(')');
        return e >= 0 && e + 1 < desc.length() && desc.charAt(e + 1) == 'V';
    }

    /**
     * {@code instanceof} verdict for a known symbolic value: 1 if definitely an
     * instance of {@code type}, 0 if definitely not, -1 if unknown.
     */
    /**
     * Reference equality used by {@code IF_ACMPEQ/NE}. For plain object
     * instances identity is required, but for the symbolic model classes
     * ({@link ClassRef}, {@link MethodRef}, {@link FieldRef}) the same value
     * created at different times must compare equal, as the JVM guarantees
     * {@code Class}/`Method` identity by canonicalization.
     */
    private static boolean refsEqual(Object a, Object b) {
        if (a == b) {
            return true;
        }
        // Class values may be modelled as either a ClassRef or a
        // Sym("java/lang/Class:..."); the JVM canonicalises Class identity, so
        // both forms must compare equal.
        if (a instanceof ClassRef || b instanceof ClassRef
                || (a instanceof Sym && ((Sym) a).type.startsWith("java/lang/Class:"))
                || (b instanceof Sym && ((Sym) b).type.startsWith("java/lang/Class:"))) {
            String x = classInternalName(a);
            String y = classInternalName(b);
            return x != null && x.equals(y);
        }
        if (a instanceof ClassRef && b instanceof ClassRef) {
            return ((ClassRef) a).internalName.equals(((ClassRef) b).internalName);
        }
        if (a instanceof MethodRef && b instanceof MethodRef) {
            MethodRef x = (MethodRef) a, y = (MethodRef) b;
            return x.owner.equals(y.owner) && x.name.equals(y.name) && x.desc.equals(y.desc);
        }
        if (a instanceof FieldRef && b instanceof FieldRef) {
            FieldRef x = (FieldRef) a, y = (FieldRef) b;
            return x.owner.equals(y.owner) && x.name.equals(y.name) && x.desc.equals(y.desc);
        }
        return false;
    }

    /** The internal class name of a modelled Class value (ClassRef or Sym). */
    private static String classInternalName(Object o) {
        if (o instanceof ClassRef) {
            return ((ClassRef) o).internalName;
        }
        if (o instanceof Sym) {
            String t = ((Sym) o).type;
            if (t.startsWith("java/lang/Class:")) {
                return t.substring("java/lang/Class:".length());
            }
        }
        return null;
    }

    private static int instanceOfResult(Value v, String type) {
        if (v == null || v.ref == null) {
            // null literal: instanceof is false for every reference type.
            return 0;
        }
        Object r = v.ref;
        // Symbolic values have no runtime type; only exact/Object are decidable.
        if (r instanceof Sym) {
            String t = ((Sym) r).type;
            if (t != null && t.equals(type)) return 1;
            return type.equals("java/lang/Object") ? 1 : -1;
        }
        // Every other modeled reference is a concrete runtime object whose exact
        // type is known, so `instanceof` is decidable: 1 for the type or any
        // supertype/interface it is modelled as implementing, else 0. A modelled
        // Class value is NOT a String; a String is NOT a Class, etc.
        if (r instanceof String) {
            return (type.equals("java/lang/String") || type.equals("java/lang/Object")) ? 1 : 0;
        }
        if (r instanceof Arr) {
            if (type.startsWith("[")) return 1;
            return (type.equals("java/lang/Object") || type.equals("java/lang/Cloneable")
                    || type.equals("java/io/Serializable")) ? 1 : 0;
        }
        if (r instanceof MH) {
            return (type.equals("java/lang/invoke/MethodHandle") || type.equals("java/lang/Object")) ? 1 : 0;
        }
        if (r instanceof MT) {
            return (type.equals("java/lang/invoke/MethodType") || type.equals("java/lang/Object")) ? 1 : 0;
        }
        if (r instanceof MCS) {
            return (type.equals("java/lang/invoke/MutableCallSite") || type.equals("java/lang/invoke/CallSite")
                    || type.equals("java/lang/Object")) ? 1 : 0;
        }
        if (r instanceof LookupRef) {
            return (type.equals("java/lang/invoke/MethodHandles$Lookup") || type.equals("java/lang/Object")) ? 1 : 0;
        }
        if (r instanceof MethodRef) {
            return (type.equals("java/lang/reflect/Method") || type.equals("java/lang/reflect/Executable")
                    || type.equals("java/lang/reflect/AccessibleObject") || type.equals("java/lang/Object")) ? 1 : 0;
        }
        if (r instanceof FieldRef) {
            return (type.equals("java/lang/reflect/Field") || type.equals("java/lang/reflect/AccessibleObject")
                    || type.equals("java/lang/Object")) ? 1 : 0;
        }
        if (r instanceof ClassRef) {
            return (type.equals("java/lang/Class") || type.equals("java/lang/Object")) ? 1 : 0;
        }
        return type.equals("java/lang/Object") ? 1 : -1;
    }

    /** The constant carried by a handle, or null if it is a member handle. */
    private static Value constOfHandle(MH h) {        if (h == null) {
            return null;
        }
        if (h.kind == MH.KIND_CONST) {
            return h.constValue;
        }
        return null;
    }

    /** Invoke a member {@link MH} with the given arguments (interpreting it). */
    private Value invokeHandle(Value recv, Value[] a) {
                if (recv == null || recv.ref == null || !(recv.ref instanceof MH)) {
            return null;
        }
        MH h = (MH) recv.ref;
        if (h.kind == MH.KIND_CONST) {
            return h.constValue;
        }
        if (h.kind != MH.KIND_MEMBER) {
            return null;
        }
        // Unwind the argument-adapting wrapper chain (innermost first) to get
        // the exact argument list the resolved member is called with.
        Value[] args = unwind(h, a);
        if (args == null) {
            return null;
        }
        return call(h.owner, h.name, h.desc, args);
    }

    /**
     * Unwind a {@link MH} wrapper chain, applying each transform to the
     * incoming arguments so the final member invocation receives the exact
     * argument list the JVM would produce. Returns null when a transform
     * cannot be applied soundly.
     *
     * <p>The JVM applies the <em>outermost</em> wrapper first (e.g. an
     * {@code asSpreader} spreads the trailing {@code Object[]} before an
     * inner {@code dropArguments} drops them), so we walk the chain from the
     * outside in, threading the transformed arguments inward.
     */
    private Value[] unwind(MH h, Value[] args) {
                Value[] cur = args;
        if (h.transform != 0) {
            cur = applyTransform(h, cur);
            if (cur == null) {
                return null;
            }
        }
        if (h.wrapped != null) {
            return unwind(h.wrapped, cur);
        }
        return cur;
    }

    /** Apply one transform to an already-unwrapped argument list. */
    private Value[] applyTransform(MH h, Value[] args) {
        switch (h.transform) {
            case 2: { // insertArguments: bind objArgs at intArg
                if (h.objArgs == null) {
                    return args;
                }
                int pos = h.intArg;
                Value[] out = new Value[args.length + h.objArgs.length];
                int k = 0;
                for (int i = 0; i < pos && i < args.length; i++) {
                    out[k++] = args[i];
                }
                for (Object o : h.objArgs) {
                    out[k++] = o instanceof Value ? (Value) o : Value.ref(o);
                }
                for (int i = pos; i < args.length; i++) {
                    out[k++] = args[i];
                }
                return k == out.length ? out : java.util.Arrays.copyOf(out, k);
            }
            case 5: { // asCollector: collect the trailing intArg args into Object[]
                int count = h.intArg;
                int start = Math.max(0, args.length - count);
                Value[] collect = new Value[count];
                for (int i = 0; i < count; i++) {
                    collect[i] = args[start + i];
                }
                Value[] out = new Value[start + 1];
                for (int i = 0; i < start; i++) {
                    out[i] = args[i];
                }
                out[start] = Value.ref(new Arr("L", collect, count));
                return out;
            }
            case 4: { // asSpreader: spread the trailing Object[] into intArg args
                if (args.length == 0 || !(args[args.length - 1].ref instanceof Arr)) {
                    return null;
                }
                Arr arr = (Arr) args[args.length - 1].ref;
                if (!arr.elem.equals("L")) {
                    return null;
                }
                Value[] data = (Value[]) arr.data;
                int count = h.intArg > 0 ? h.intArg : data.length;
                Value[] out = new Value[args.length - 1 + count];
                for (int i = 0; i < args.length - 1; i++) {
                    out[i] = args[i];
                }
                for (int i = 0; i < count; i++) {
                    out[args.length - 1 + i] = i < data.length ? data[i] : Value.ref(null);
                }
                return out;
            }
            case 1: { // dropArguments: drop args at intArg..intArg+classArgs.length
                int drop = h.classArgs == null ? 1 : h.classArgs.length;
                if (args.length <= h.intArg) {
                    return args;
                }
                int keepBefore = h.intArg;
                int keepAfter = Math.max(0, args.length - h.intArg - drop);
                Value[] out = new Value[keepBefore + keepAfter];
                for (int i = 0; i < keepBefore; i++) {
                    out[i] = args[i];
                }
                for (int i = 0; i < keepAfter; i++) {
                    out[keepBefore + i] = args[h.intArg + drop + i];
                }
                return out;
            }
            case 3: // explicitCastArguments / asType: args unchanged
            default:
                return args;
        }
    }

    /** The string class names of a constant Class[] value (dropArguments types). */
    private static String[] classNamesOf(Value v) {
        if (v == null || v.ref == null || !(v.ref instanceof Arr)) {
            return null;
        }
        Arr arr = (Arr) v.ref;
        if (!arr.elem.equals("L")) {
            return null;
        }
        Value[] data = (Value[]) arr.data;
        String[] out = new String[data.length];
        for (int i = 0; i < data.length; i++) {
            String c = classInternal(data[i]);
            out[i] = c == null ? "java/lang/Object" : c;
        }
        return out;
    }

    /** The raw elements of an Object[] Arr value. */
    private static Object[] arrElements(Arr arr) {
        if (arr == null || !arr.elem.equals("L")) {
            return null;
        }
        return (Value[]) arr.data;
    }

    /** Invoke a symbolic {@link java.lang.reflect.Method}. */
    private Value invokeMethodRef(MethodRef m, Value[] a) {
        Value[] args = null;
        if (a.length >= 2 && a[1].ref instanceof Arr) {
            Arr arr = (Arr) a[1].ref;
            if (arr.elem.equals("L")) {
                Value[] data = (Value[]) arr.data;
                args = new Value[data.length];
                for (int i = 0; i < data.length; i++) {
                    args[i] = data[i];
                }
            }
        }
        if (args == null) {
            args = new Value[0];
        }
        return call(m.owner, m.name, m.desc, args);
    }

    /** {@code methodType(Class ret, Class... params)} -> descriptor. */
    private static String methodTypeDesc(Value[] a) {
        if (a.length < 1) {
            return null;
        }
        String ret = classToDesc(a[0]);
        if (ret == null) {
            return null;
        }
        StringBuilder params = new StringBuilder();
        if (a.length == 2 && a[1] != null && a[1].ref instanceof Arr) {
            // methodType(Class ret, Class[] params): params arrive as a single
            // constant Class[] (ZKM's resolver builds them this way).
            String arrDesc = classArrayDesc(a[1]);
            if (arrDesc == null) {
                return null;
            }
            return "(" + arrDesc + ")" + ret;
        }
        for (int i = 1; i < a.length; i++) {
            String p = classToDesc(a[i]);
            if (p == null) {
                return null;
            }
            params.append(p);
        }
        return "(" + params + ")" + ret;
    }

    /** {@code Class[]} (from a constant array of ClassRef values) -> descriptor params. */
    private static String classArrayDesc(Value v) {
        if (v == null || v.ref == null || !(v.ref instanceof Arr)) {
            return null;
        }
        Arr arr = (Arr) v.ref;
        if (!arr.elem.equals("L")) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (Value e : (Value[]) arr.data) {
            String d = classToDesc(e);
            if (d == null) {
                return null;
            }
            sb.append(d);
        }
        return sb.toString();
    }

    /** Convert a symbolic Class value to a descriptor token, or null. */
    private static String classToDesc(Value v) {
        if (v == null) {
            return null;
        }
        if (v.ref instanceof ClassRef) {
            return classRefToDesc(((ClassRef) v.ref).internalName);
        }
        if (v.ref instanceof Sym) {
            String t = ((Sym) v.ref).type;
            if (t.startsWith("java/lang/Class:")) {
                return classRefToDesc(t.substring("java/lang/Class:".length()));
            }
        }
        return null;
    }

    private static String classRefToDesc(String internalName) {
        if (internalName.equals("int")) return "I";
        if (internalName.equals("long")) return "J";
        if (internalName.equals("float")) return "F";
        if (internalName.equals("double")) return "D";
        if (internalName.equals("boolean")) return "Z";
        if (internalName.equals("char")) return "C";
        if (internalName.equals("byte")) return "B";
        if (internalName.equals("short")) return "S";
        if (internalName.equals("void")) return "V";
        return "L" + internalName + ";";
    }

    private static String classInternal(Value v) {
        if (v == null) {
            return null;
        }
        if (v.ref instanceof ClassRef) {
            return ((ClassRef) v.ref).internalName;
        }
        if (v.ref instanceof Sym) {
            String t = ((Sym) v.ref).type;
            if (t.startsWith("java/lang/Class:")) {
                return t.substring("java/lang/Class:".length());
            }
        }
        return null;
    }

    private static String memberFromLookup(String name) {
        if (name.equals("findStatic")) {
            return "findStatic";
        }
        if (name.equals("findVirtual")) {
            return "findVirtual";
        }
        if (name.equals("findSpecial")) {
            return "findSpecial";
        }
        if (name.equals("findGetter")) {
            return "findGetter";
        }
        if (name.equals("findSetter")) {
            return "findSetter";
        }
        if (name.equals("findStaticGetter")) {
            return "findStaticGetter";
        }
        if (name.equals("findStaticSetter")) {
            return "findStaticSetter";
        }
        return null;
    }

    private static int opcodeForLookup(String name) {
        switch (name) {
            case "findStatic":
            case "findStaticGetter":
            case "findStaticSetter":
                return Opcodes.INVOKESTATIC;
            case "findSpecial":
                return Opcodes.INVOKESPECIAL;
            case "findVirtual":
            case "findGetter":
            case "findSetter":
                return Opcodes.INVOKEVIRTUAL;
            default:
                return Opcodes.INVOKEVIRTUAL;
        }
    }

    /** True for the field-access Lookup methods (findGetter/findSetter/...). */
    private static boolean isFieldLookup(String name) {
        return name.endsWith("Getter") || name.endsWith("Setter");
    }

    private static String returnTypeName(String desc) {
        char c = desc.charAt(desc.indexOf(')') + 1);
        switch (c) {
            case 'I': return "int";
            case 'J': return "long";
            case 'F': return "float";
            case 'D': return "double";
            case 'Z': return "boolean";
            case 'C': return "char";
            case 'B': return "byte";
            case 'S': return "short";
            case 'V': return "void";
            case '[': return desc.substring(desc.indexOf(')') + 1);
            case 'L': return desc.substring(desc.indexOf(')') + 2, desc.length() - 1);
            default: return "java/lang/Object";
        }
    }

    private static Value paramClassArray(MethodRef m) {
        String[] params = paramTokens(m.desc);
        Value[] arr = new Value[params.length];
        for (int i = 0; i < params.length; i++) {
            arr[i] = Value.ref(new ClassRef(tokenInternal(params[i])));
        }
        return Value.ref(new Arr("L", arr, arr.length));
    }

    private static String tokenInternal(String token) {
        if (token.startsWith("L") && token.endsWith(";")) {
            return token.substring(1, token.length() - 1);
        }
        if (token.startsWith("[")) {
            return token;
        }
        switch (token) {
            case "I": return "int";
            case "J": return "long";
            case "F": return "float";
            case "D": return "double";
            case "Z": return "boolean";
            case "C": return "char";
            case "B": return "byte";
            case "S": return "short";
            default: return "java/lang/Object";
        }
    }

    private static String[] paramTokens(String desc) {
        java.util.List<String> out = new java.util.ArrayList<String>();
        int i = desc.indexOf('(');
        int end = desc.indexOf(')', i);
        for (int j = i + 1; j < end; j++) {
            char c = desc.charAt(j);
            if (c == 'L') {
                int k = desc.indexOf(';', j);
                out.add(desc.substring(j, k + 1));
                j = k;
            } else if (c == '[') {
                int k = j;
                while (desc.charAt(k) == '[') {
                    k++;
                }
                if (desc.charAt(k) == 'L') {
                    k = desc.indexOf(';', k);
                }
                out.add(desc.substring(j, k + 1));
                j = k;
            } else {
                out.add(String.valueOf(c));
            }
        }
        return out.toArray(new String[0]);
    }

    private static String prettyType(String desc) {
        int i = desc.indexOf('(');
        return desc.substring(i, desc.indexOf(')', i) + 1);
    }

    /** Superclass internal name (best-effort; no class loading). */
    private String superNameOf(String internalName) {
        if (resolver != null) {
            ClassNode.MethodNode m = resolver.resolve(internalName, "<clinit>", "()V");
            // not used; the superclass requires a findClass hook we don't have.
        }
        if (internalName.startsWith("[")) {
            return "java/lang/Object";
        }
        try {
            Class<?> c = Class.forName(internalName.replace('/', '.'), false,
                    Interpreter.class.getClassLoader());
            Class<?> s = c.getSuperclass();
            return s == null ? null : s.getName().replace('.', '/');
        } catch (Throwable t) {
            return "java/lang/Object";
        }
    }

    private Value modelSB(String name, String desc, Value recv, Value[] a) {
        if (name.equals("<init>")) {
            if (a.length > 0) {
                String s = stringOf(a[0]);
                if (s == null) {
                    return null;
                }
                return Value.ref(new SB(s));
            }
            return Value.ref(new SB(""));
        }
        if (recv == null || recv.ref == null || !(recv.ref instanceof SB)) {
            return null;
        }
        SB sb = (SB) recv.ref;
        if (name.equals("append")) {
            String s = stringOf(a[0]);
            if (sb.content == null || s == null) {
                sb.content = null;
                return recv;
            }
            sb.content = sb.content + s;
            return recv;
        }
        if (name.equals("toString")) {
            if (sb.content == null) {
                return null;
            }
            return Value.of(sb.content);
        }
        if (name.equals("length")) {
            return sb.content == null ? null : Value.of(sb.content.length());
        }
        if (name.equals("charAt")) {
            if (sb.content == null || !a[0].isInt()) {
                return null;
            }
            int i = a[0].asInt();
            return i >= 0 && i < sb.content.length() ? Value.of((int) sb.content.charAt(i)) : null;
        }
        return null;
    }

    private Value modelString(String name, String desc, Value recv, Value[] a) {
                // Constructors: create a new String (receiver is a fresh object, not a String).
        if (name.equals("<init>")) {
            if (a.length == 0) {
                return Value.of("");
            }
            if (a[0].isString()) {
                return Value.of(a[0].asString());
            }
            if (a[0].ref instanceof Arr && "B".equals(((Arr) a[0].ref).elem)) {
                byte[] bytes = (byte[]) ((Arr) a[0].ref).data;
                String charset = a.length > 1 && a[1].isString() ? a[1].asString() : null;
                try {
                    return Value.of(charset != null ? new String(bytes, charset)
                            : new String(bytes));
                } catch (Exception e) {
                    return null;
                }
            }
            return charArrToString(a[0]);
        }
        // static methods
        if (name.equals("valueOf")) {
            String s = stringOf(a[0]);
            return s == null ? null : Value.of(s);
        }
        if (name.equals("copyValueOf")) {
            return charArrToString(a[0]);
        }
        if (name.equals("format")) {
            return null; // too complex
        }
        // instance methods
        if (recv == null || !recv.isString()) {
            return null;
        }
        String self = recv.asString();
        if (name.equals("concat")) {
            String s = stringOf(a[0]);
            return s == null ? null : Value.of(self + s);
        }
        if (name.equals("substring")) {
            if (!a[0].isInt()) {
                return null;
            }
            int from = a[0].asInt();
            int to = a.length > 1 && a[1].isInt() ? a[1].asInt() : self.length();
            return from >= 0 && to >= from && to <= self.length() ? Value.of(self.substring(from, to)) : null;
        }
        if (name.equals("charAt")) {
            if (!a[0].isInt()) {
                return null;
            }
            int i = a[0].asInt();
            return i >= 0 && i < self.length() ? Value.of((int) self.charAt(i)) : null;
        }
        if (name.equals("length")) {
            return Value.of(self.length());
        }
        if (name.equals("toCharArray")) {
            return Value.ref(new Arr("C", self.toCharArray(), self.length()));
        }
        if (name.equals("trim")) {
            return Value.of(self.trim());
        }
        if (name.equals("toUpperCase")) {
            return Value.of(self.toUpperCase());
        }
        if (name.equals("toLowerCase")) {
            return Value.of(self.toLowerCase());
        }
        if (name.equals("isEmpty")) {
            return Value.of(self.isEmpty() ? 1 : 0);
        }
        if (name.equals("intern")) {
            return Value.of(self);
        }
        if (name.equals("startsWith")) {
            String p = stringOf(a[0]);
            return p == null ? null : Value.of(self.startsWith(p) ? 1 : 0);
        }
        if (name.equals("endsWith")) {
            String p = stringOf(a[0]);
            return p == null ? null : Value.of(self.endsWith(p) ? 1 : 0);
        }
        if (name.equals("contains")) {
            String p = stringOf(a[0]);
            return p == null ? null : Value.of(self.contains(p) ? 1 : 0);
        }
        if (name.equals("indexOf")) {
            if (a[0].isInt()) {
                // indexOf(int ch) / indexOf(int ch, int fromIndex)
                int ch = a[0].asInt();
                int from = a.length > 1 && a[1].isInt() ? a[1].asInt() : 0;
                return from >= 0 && from <= self.length() ? Value.of(self.indexOf(ch, from)) : null;
            }
            // indexOf(String) / indexOf(String, int fromIndex)
            String p = stringOf(a[0]);
            if (p == null) {
                return null;
            }
            int from = a.length > 1 && a[1].isInt() ? a[1].asInt() : 0;
            return from >= 0 && from <= self.length() ? Value.of(self.indexOf(p, from)) : null;
        }
        if (name.equals("equals")) {
            String other = stringOf(a[0]);
            return other == null ? null : Value.of(self.equals(other) ? 1 : 0);
        }
        if (name.equals("hashCode")) {
            return Value.of(self.hashCode());
        }
        if (name.equals("getBytes")) {
            try {
                if (a.length > 0 && a[0].isString()) {
                    byte[] b = self.getBytes(a[0].asString());
                    return Value.ref(new Arr("B", b, b.length));
                }
                byte[] b = self.getBytes();
                return Value.ref(new Arr("B", b, b.length));
            } catch (Exception e) {
                return null;
            }
        }
        return null;
    }

    private static Value charArrToString(Value v) {
        if (v == null || v.ref == null || !(v.ref instanceof Arr)) {
                        return null;
        }
        Arr arr = (Arr) v.ref;
        if (!"C".equals(arr.elem)) {
                        return null;
        }
        return Value.of(new String((char[]) arr.data));
    }

    private Value modelCharacter(String name, String desc, Value[] a) {
        if (name.equals("toChars")) {
            if (!a[0].isInt()) {
                return null;
            }
            char[] cs = Character.toChars(a[0].asInt());
            return Value.ref(new Arr("C", cs, cs.length));
        }
        if (name.equals("toString")) {
            if (a[0].isInt()) {
                return Value.of(String.valueOf((char) a[0].asInt()));
            }
        }
        if (name.equals("valueOf")) {
            if (a[0].isInt()) {
                return Value.of(String.valueOf((char) a[0].asInt()));
            }
        }
        if (name.equals("isDigit")) {
            return a[0].isInt() ? Value.of(Character.isDigit(a[0].asInt()) ? 1 : 0) : null;
        }
        if (name.equals("isLetter")) {
            return a[0].isInt() ? Value.of(Character.isLetter(a[0].asInt()) ? 1 : 0) : null;
        }
        if (name.equals("toLowerCase")) {
            return a[0].isInt() ? Value.of((int) Character.toLowerCase(a[0].asInt())) : null;
        }
        if (name.equals("toUpperCase")) {
            return a[0].isInt() ? Value.of((int) Character.toUpperCase(a[0].asInt())) : null;
        }
        return null;
    }

    private Value modelInteger(String name, String desc, Value[] a) {
        if (name.equals("parseInt")) {
            String s = stringOf(a[0]);
            if (s == null) {
                return null;
            }
            try {
                int radix = a.length > 1 && a[1].isInt() ? a[1].asInt() : 10;
                return Value.of(Integer.parseInt(s, radix));
            } catch (NumberFormatException e) {
                return null;
            }
        }
        if (name.equals("toString")) {
            if (a[0].isInt()) {
                return Value.of(Integer.toString(a[0].asInt()));
            }
        }
        if (name.equals("toHexString")) {
            return a[0].isInt() ? Value.of(Integer.toHexString(a[0].asInt())) : null;
        }
        if (name.equals("toBinaryString")) {
            return a[0].isInt() ? Value.of(Integer.toBinaryString(a[0].asInt())) : null;
        }
        if (name.equals("toOctalString")) {
            return a[0].isInt() ? Value.of(Integer.toOctalString(a[0].asInt())) : null;
        }
        if (name.equals("reverse")) {
            return a[0].isInt() ? Value.of(Integer.reverse(a[0].asInt())) : null;
        }
        if (name.equals("rotateLeft")) {
            return a.length > 1 && a[0].isInt() && a[1].isInt()
                    ? Value.of(Integer.rotateLeft(a[0].asInt(), a[1].asInt())) : null;
        }
        if (name.equals("rotateRight")) {
            return a.length > 1 && a[0].isInt() && a[1].isInt()
                    ? Value.of(Integer.rotateRight(a[0].asInt(), a[1].asInt())) : null;
        }
        return null;
    }

    private Value modelLong(String name, String desc, Value[] a) {
        if (name.equals("parseLong")) {
            String s = stringOf(a[0]);
            if (s == null) {
                return null;
            }
            try {
                int radix = a.length > 1 && a[1].isInt() ? a[1].asInt() : 10;
                return Value.of(Long.parseLong(s, radix));
            } catch (NumberFormatException e) {
                return null;
            }
        }
        if (name.equals("toString")) {
            if (a[0].isLong()) {
                return Value.of(Long.toString(a[0].asLong()));
            }
        }
        if (name.equals("toHexString")) {
            return a[0].isLong() ? Value.of(Long.toHexString(a[0].asLong())) : null;
        }
        if (name.equals("reverse")) {
            return a[0].isLong() ? Value.of(Long.reverse(a[0].asLong())) : null;
        }
        return null;
    }

    private Value modelMath(String name, String desc, Value[] a) {
        if (name.equals("abs")) {
            if (a[0].isInt()) {
                return Value.of(Math.abs(a[0].asInt()));
            }
            if (a[0].isLong()) {
                return Value.of(Math.abs(a[0].asLong()));
            }
            if (a[0].isFloat()) {
                return Value.of(Math.abs(a[0].asFloat()));
            }
            if (a[0].isDouble()) {
                return Value.of(Math.abs(a[0].asDouble()));
            }
            return null;
        }
        if (name.equals("max")) {
            if (a[0].isInt() && a[1].isInt()) {
                return Value.of(Math.max(a[0].asInt(), a[1].asInt()));
            }
            if (a[0].isLong() && a[1].isLong()) {
                return Value.of(Math.max(a[0].asLong(), a[1].asLong()));
            }
            return null;
        }
        if (name.equals("min")) {
            if (a[0].isInt() && a[1].isInt()) {
                return Value.of(Math.min(a[0].asInt(), a[1].asInt()));
            }
            if (a[0].isLong() && a[1].isLong()) {
                return Value.of(Math.min(a[0].asLong(), a[1].asLong()));
            }
            return null;
        }
        return null;
    }

    private Value modelArraycopy(Value[] a) {
        // System.arraycopy(src, sp, dst, dp, len)
        if (a.length < 5 || a[0].ref == null || !(a[0].ref instanceof Arr)) {
            return null;
        }
        Arr src = (Arr) a[0].ref;
        Arr dst = a[2] != null && a[2].ref instanceof Arr ? (Arr) a[2].ref : null;
        if (dst == null || !src.elem.equals(dst.elem)) {
            return null;
        }
        if (!a[1].isInt() || !a[3].isInt() || !a[4].isInt()) {
            return null;
        }
        int sp = a[1].asInt(), dp = a[3].asInt(), len = a[4].asInt();
        if (sp < 0 || dp < 0 || len < 0 || sp + len > src.length || dp + len > dst.length) {
            return null;
        }
        switch (src.elem) {
            case "B": System.arraycopy((byte[]) src.data, sp, (byte[]) dst.data, dp, len); break;
            case "C": System.arraycopy((char[]) src.data, sp, (char[]) dst.data, dp, len); break;
            case "S": System.arraycopy((short[]) src.data, sp, (short[]) dst.data, dp, len); break;
            case "I": System.arraycopy((int[]) src.data, sp, (int[]) dst.data, dp, len); break;
            case "J": System.arraycopy((long[]) src.data, sp, (long[]) dst.data, dp, len); break;
            case "F": System.arraycopy((float[]) src.data, sp, (float[]) dst.data, dp, len); break;
            case "D": System.arraycopy((double[]) src.data, sp, (double[]) dst.data, dp, len); break;
            default: System.arraycopy((Value[]) src.data, sp, (Value[]) dst.data, dp, len); break;
        }
        return Value.top(); // void
    }
}
