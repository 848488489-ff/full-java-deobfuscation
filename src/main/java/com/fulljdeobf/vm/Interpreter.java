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

    private final MethodResolver resolver;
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
        try {
            return runMethod(m, args);
        } catch (Throwable t) {
            return null;
        } finally {
            depth--;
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
            if (System.getProperty("fulljdeobf.debug") != null) {
                System.err.println("  pc=" + pc + " " + n.mnemonic() + " stack=" + stack.size());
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
                    pc = take ? idx.get(((AbstractInsnNode.JumpInsn) n).target) : pc + 1;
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
                    b = pop(stack);
                    a = pop(stack);
                    if (a == null || b == null || !isRef(a) || !isRef(b)) {
                        return null;
                    }
                    boolean eq = a.ref == b.ref;
                    boolean take = op == Opcodes.IF_ACMPEQ ? eq : !eq;
                    pc = take ? idx.get(((AbstractInsnNode.JumpInsn) n).target) : pc + 1;
                    continue;
                }
                case Opcodes.IFNULL: case Opcodes.IFNONNULL: {
                    a = pop(stack);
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
                    stack.add(Value.ref(new Sym(((AbstractInsnNode.TypeInsn) n).desc)));
                    break;
                case Opcodes.CHECKCAST:
                    // preserve value; the verifier type is a hint we can ignore
                    break;
                case Opcodes.INSTANCEOF: {
                    a = pop(stack);
                    if (a != null && a.ref != null && a.ref instanceof Sym) {
                        String t = ((Sym) a.ref).type;
                        String c = ((AbstractInsnNode.TypeInsn) n).desc;
                        stack.add(Value.of(t.equals(c) ? 1 : 0));
                    } else {
                        stack.add(Value.top());
                    }
                    break;
                }
                case Opcodes.GETSTATIC: {
                    AbstractInsnNode.FieldInsn f = (AbstractInsnNode.FieldInsn) n;
                    stack.add(fieldGet(f.owner, f.name, f.desc));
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
                    stack.add(r);
                    break;
                }
                case Opcodes.INVOKEDYNAMIC: {
                    AbstractInsnNode.InvokeDynamicInsn id = (AbstractInsnNode.InvokeDynamicInsn) n;
                    Value[] callArgs = popArgs(stack, id.desc);
                    Value r = invokeDynamic(id, callArgs);
                    if (r == null) {
                        return null;
                    }
                    stack.add(r);
                    break;
                }

                // ---------- monitor ----------
                case Opcodes.MONITORENTER: case Opcodes.MONITOREXIT:
                    pop(stack);
                    break;

                // ---------- returns ----------
                case Opcodes.IRETURN: case Opcodes.LRETURN: case Opcodes.FRETURN:
                case Opcodes.DRETURN: case Opcodes.ARETURN:
                    return top(stack);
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
            return Value.ref(new Sym("java/lang/invoke/MethodType"));
        }
        if (cst instanceof ClassParser.HandleValue) {
            return Value.ref(new Sym("java/lang/invoke/MethodHandle"));
        }
        return Value.ref(new Sym("dynamic"));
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
        if (a == null || b == null || !a.isLong() || !b.isLong()) {
            return Value.top();
        }
        long x = a.asLong(), y = b.asLong();
        switch (op) {
            case 0: return Value.of(x + y);
            case 1: return Value.of(x - y);
            case 2: return Value.of(x * y);
            case 3: return y == 0 ? Value.top() : Value.of(x / y);
            case 4: return y == 0 ? Value.top() : Value.of(x % y);
            case 5: return Value.of(x << (y & 63));
            case 6: return Value.of(x >> (y & 63));
            case 7: return Value.of(x >>> (y & 63));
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
        // Resolve a static field's value from the owner's <clinit>.
        Map<String, Value> statics = staticsOf(owner);
        if (statics.containsKey(name)) {
            return statics.get(name);
        }
        return Value.ref(new Sym("field:" + owner + "." + name));
    }

    /** Interpret the owner's {@code <clinit>} to capture static field values. */
    private Map<String, Value> staticsOf(String owner) {
        Map<String, Value> cached = staticValues.get(owner);
        if (cached != null) {
            return cached;
        }
        Map<String, Value> m = new HashMap<String, Value>();
        staticValues.put(owner, m);
        if (resolver != null && depth < 4) {
            ClassNode.MethodNode clinit = resolver.resolve(owner, "<clinit>", "()V");
            if (clinit != null && clinit.insns != null) {
                Map<String, Value> prev = putstaticCapture;
                putstaticCapture = m;
                depth++;
                try {
                    runMethod(clinit, new Value[0]);
                } catch (Throwable ignore) {
                    // capture what we can
                } finally {
                    putstaticCapture = prev;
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
                while (desc.charAt(j) == '[') {
                    j++;
                }
                if (desc.charAt(j) == 'L') {
                    while (desc.charAt(j) != ';') {
                        j++;
                    }
                }
                out.add(java.lang.reflect.Array.class); // array param: use Object[]-compatible
            } else if (c == 'L') {
                while (desc.charAt(j) != ';') {
                    j++;
                }
                out.add(Object.class);
            } else {
                out.add(primitive(c));
            }
        }
        return out.toArray(new Class<?>[0]);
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
        return null;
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
        return null;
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
            String p = stringOf(a[0]);
            return p == null ? null : Value.of(self.indexOf(p));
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
