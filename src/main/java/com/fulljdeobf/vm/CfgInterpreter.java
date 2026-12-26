package com.fulljdeobf.vm;

import com.fullasm.asm.AbstractInsnNode;
import com.fullasm.asm.Opcodes;
import com.fullasm.classfile.ClassNode;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Instruction-level abstract interpreter over the control-flow graph
 * ({@link Cfg}) of a method.
 *
 * <p>Unlike the single-path {@link Interpreter}, this engine explores
 * <b>every</b> reachable path with a worklist dataflow: each instruction is
 * interpreted abstractly with an {@link AbsVal} (verification type + optional
 * constant), states are merged at join points (the constant-propagation
 * lattice), and loops are widened to a fixed point. The result is a
 * per-instruction model of what the method provably computes:
 *
 * <ul>
 *   <li>which instructions are reachable (unreachable code is dead code);</li>
 *   <li>the constant result of every value-producing instruction;</li>
 *   <li>for every conditional branch: always taken / never taken / unknown
 *       (opaque predicates);</li>
 *   <li>for every switch: the constant selector key, when provable.</li>
 * </ul>
 *
 * <p>This is the "instruction-level explanation" the control-flow and constant
 * transformers are built on: no pattern matching over obfuscator signatures,
 * just executing bytecode semantics abstractly at instruction granularity.
 */
public final class CfgInterpreter {

    public static final int OUTCOME_UNKNOWN = 0;
    /** Conditional branch always taken. */
    public static final int OUTCOME_ALWAYS = 1;
    /** Conditional branch never taken. */
    public static final int OUTCOME_NEVER = 2;

    /** Class + method lookup needed for hierarchy, inlining and statics. */
    public interface Resolver extends Interpreter.MethodResolver {
        /** Find a parsed class by internal name, or null when not available. */
        ClassNode findClass(String internalName);
    }

    /** Abstract state: locals by JVM slot + logical operand stack. */
    public static final class State {
        public final AbsVal[] locals;
        public final List<AbsVal> stack;

        State(AbsVal[] locals, List<AbsVal> stack) {
            this.locals = locals;
            this.stack = stack;
        }

        State copy() {
            return new State(locals.clone(), new ArrayList<AbsVal>(stack));
        }

        void push(AbsVal v) {
            stack.add(v);
        }

        AbsVal pop() {
            if (stack.isEmpty()) {
                throw new IllegalStateException("stack underflow");
            }
            return stack.remove(stack.size() - 1);
        }

        AbsVal peek() {
            if (stack.isEmpty()) {
                throw new IllegalStateException("stack underflow");
            }
            return stack.get(stack.size() - 1);
        }
    }

    /** Analysis result for one method. */
    public static final class Analysis {
        public final Cfg cfg;
        /** False when the method uses jsr/ret or could not be modelled. */
        public final boolean valid;
        private final Map<Cfg.Block, State> entries;
        private final Map<AbstractInsnNode, AbsVal> results =
                new IdentityHashMap<AbstractInsnNode, AbsVal>();
        private final Map<AbstractInsnNode, Integer> outcomes =
                new IdentityHashMap<AbstractInsnNode, Integer>();
        private final Map<AbstractInsnNode, Integer> switchKeys =
                new IdentityHashMap<AbstractInsnNode, Integer>();

        Analysis(Cfg cfg, boolean valid, Map<Cfg.Block, State> entries) {
            this.cfg = cfg;
            this.valid = valid;
            this.entries = entries;
        }

        public boolean reachable(Cfg.Block b) {
            return b != null && b.reachable;
        }

        public boolean reachable(AbstractInsnNode n) {
            if (cfg == null || n == null) {
                return false;
            }
            Cfg.Block b = cfg.blockOf(n);
            return b != null && b.reachable;
        }

        public State entryState(Cfg.Block b) {
            return entries == null ? null : entries.get(b);
        }

        /** Constant/typed result produced by an instruction, or null. */
        public AbsVal resultOf(AbstractInsnNode n) {
            return results.get(n);
        }

        /** Outcome of a conditional jump: OUTCOME_ALWAYS / NEVER / UNKNOWN. */
        public int branchOutcome(AbstractInsnNode jump) {
            Integer o = outcomes.get(jump);
            return o == null ? OUTCOME_UNKNOWN : o.intValue();
        }

        /** Constant selector key of a tableswitch/lookupswitch, or null. */
        public Integer switchKey(AbstractInsnNode sw) {
            return switchKeys.get(sw);
        }
    }

    private final Resolver res;
    private final Interpreter interp;
    /** The class currently being analysed (for indy bootstrap resolution). */
    private ClassNode curClass;
    /** Arrays allocated during the current analysis (safe to model writes on). */
    private final java.util.IdentityHashMap<Interpreter.Arr, Boolean> ownedArrays =
            new java.util.IdentityHashMap<Interpreter.Arr, Boolean>();
    /** Arrays whose contents are no longer provably constant. */
    private final java.util.IdentityHashMap<Interpreter.Arr, Boolean> taintedArrays =
            new java.util.IdentityHashMap<Interpreter.Arr, Boolean>();
    private final AbsVal.Hierarchy hierarchy = new AbsVal.Hierarchy() {
        public String superOf(String internalName) {
            return CfgInterpreter.this.superOf(internalName);
        }

        public boolean isSubtype(String sub, String sup) {
            return CfgInterpreter.this.isSubtype(sub, sup);
        }
    };

    public CfgInterpreter(Resolver res, Interpreter interp) {
        this.res = res;
        this.interp = interp;
    }

    // ==================================================================
    // Hierarchy
    // ==================================================================

    private String superOf(String name) {
        if (name == null) {
            return null;
        }
        if (name.startsWith("[")) {
            return "java/lang/Object";
        }
        ClassNode cn = res == null ? null : res.findClass(name);
        if (cn != null) {
            return cn.superName;
        }
        try {
            Class<?> c = Class.forName(name.replace('/', '.'), false,
                    CfgInterpreter.class.getClassLoader());
            Class<?> s = c.getSuperclass();
            return s == null ? null : s.getName().replace('.', '/');
        } catch (Throwable t) {
            return "java/lang/Object";
        }
    }

    private boolean isSubtype(String sub, String sup) {
        if (sub == null || sup == null) {
            return false;
        }
        if (sub.equals(sup) || "java/lang/Object".equals(sup)) {
            return true;
        }
        if (sub.startsWith("[")) {
            if ("java/lang/Cloneable".equals(sup) || "java/io/Serializable".equals(sup)) {
                return true;
            }
            if (!sup.startsWith("[")) {
                return false;
            }
            String a = sub.substring(1);
            String b = sup.substring(1);
            if (a.equals(b)) {
                return true;
            }
            if (a.startsWith("[") || b.startsWith("[")) {
                return a.startsWith("[") && b.startsWith("[") && isSubtype(a, b);
            }
            if (a.startsWith("L") && a.endsWith(";") && b.startsWith("L") && b.endsWith(";")) {
                return isSubtype(a.substring(1, a.length() - 1),
                        b.substring(1, b.length() - 1));
            }
            return false;
        }
        if (sup.startsWith("[")) {
            return false;
        }
        // Breadth-first over the superclass chain and all superinterfaces.
        java.util.ArrayDeque<String> work = new java.util.ArrayDeque<String>();
        java.util.HashSet<String> seen = new java.util.HashSet<String>();
        work.add(sub);
        while (!work.isEmpty()) {
            String cur = work.poll();
            if (!seen.add(cur)) {
                continue;
            }
            if (cur.equals(sup)) {
                return true;
            }
            String sc = superOf(cur);
            if (sc != null) {
                work.add(sc);
            }
            for (String itf : interfacesOf(cur)) {
                work.add(itf);
            }
        }
        return false;
    }

    private List<String> interfacesOf(String name) {
        ClassNode cn = res == null ? null : res.findClass(name);
        if (cn != null) {
            return cn.interfaces;
        }
        try {
            Class<?> c = Class.forName(name.replace('/', '.'), false,
                    CfgInterpreter.class.getClassLoader());
            Class<?>[] is = c.getInterfaces();
            List<String> out = new ArrayList<String>(is.length);
            for (Class<?> i : is) {
                out.add(i.getName().replace('.', '/'));
            }
            return out;
        } catch (Throwable t) {
            return java.util.Collections.emptyList();
        }
    }

    private boolean isInterface(String name) {
        ClassNode cn = res == null ? null : res.findClass(name);
        if (cn != null) {
            return (cn.access & Opcodes.ACC_INTERFACE) != 0;
        }
        try {
            return Class.forName(name.replace('/', '.'), false,
                    CfgInterpreter.class.getClassLoader()).isInterface();
        } catch (Throwable t) {
            return true; // unknown: do not conclude "not instance"
        }
    }

    private boolean isFinalClass(String name) {
        ClassNode cn = res == null ? null : res.findClass(name);
        if (cn != null) {
            return (cn.access & Opcodes.ACC_FINAL) != 0;
        }
        try {
            return java.lang.reflect.Modifier.isFinal(
                    Class.forName(name.replace('/', '.'), false,
                            CfgInterpreter.class.getClassLoader()).getModifiers());
        } catch (Throwable t) {
            return false;
        }
    }

    /** True when no runtime value of type {@code at} can be an instance of {@code desc}. */
    private boolean definitelyNotInstance(String at, String desc) {
        boolean atArr = at.startsWith("[");
        boolean descArr = desc.startsWith("[");
        if (atArr || descArr) {
            if (!atArr || !descArr) {
                return true; // arrays only implement Object/Cloneable/Serializable
            }
            String a = at.substring(1);
            String b = desc.substring(1);
            if (a.startsWith("[") || b.startsWith("[")) {
                return false; // nested arrays: stay conservative
            }
            boolean aPrim = !a.startsWith("L");
            boolean bPrim = !b.startsWith("L");
            if (aPrim || bPrim) {
                return aPrim && bPrim && !a.equals(b);
            }
            String ac = a.substring(1, a.length() - 1);
            String bc = b.substring(1, b.length() - 1);
            return definitelyNotInstanceClass(ac, bc);
        }
        return definitelyNotInstanceClass(at, desc);
    }

    private boolean definitelyNotInstanceClass(String at, String desc) {
        if (at.equals(desc)) {
            return false;
        }
        boolean atI = isInterface(at);
        boolean descI = isInterface(desc);
        if (!atI && !descI) {
            // A subtype instance can only exist when one class extends the other.
            return !isSubtype(desc, at);
        }
        if (!atI) {
            // A subclass of a non-final class may implement the interface.
            return descI && isFinalClass(at);
        }
        if (!descI) {
            // An implementation class of the interface may extend desc.
            if (!isFinalClass(desc)) {
                return false;
            }
            return !isSubtype(desc, at);
        }
        return false;
    }

    // ==================================================================
    // Entry point
    // ==================================================================

    /** Analyze a method: CFG + worklist abstract interpretation. */
    public Analysis analyze(ClassNode cn, ClassNode.MethodNode m) {
        ownedArrays.clear();
        taintedArrays.clear();
        curClass = cn;
        Cfg cfg = Cfg.build(m);
        if (cfg == null || cfg.entry == null) {
            return new Analysis(cfg, false, null);
        }
        if (cfg.hasLegacySubroutine) {
            cfg.computeReachable();
            return new Analysis(cfg, false, null);
        }

        Map<Cfg.Block, State> entries = new IdentityHashMap<Cfg.Block, State>();
        State init = initialState(cn, m);
        entries.put(cfg.entry, init);

        Map<Cfg.Block, Integer> visits = new IdentityHashMap<Cfg.Block, Integer>();
        ArrayDeque<Cfg.Block> work = new ArrayDeque<Cfg.Block>();
        work.add(cfg.entry);
        int totalSteps = 0;
        final int MAX_STEPS = 200000;
        final int MAX_VISITS = 12;

        while (!work.isEmpty()) {
            Cfg.Block b = work.poll();
            Integer vc = visits.get(b);
            int v = vc == null ? 0 : vc.intValue();
            if (v > MAX_VISITS) {
                continue; // frozen after widening
            }
            visits.put(b, Integer.valueOf(v + 1));
            State entry = entries.get(b);
            if (entry == null) {
                continue;
            }
            SimOut out;
            try {
                out = simulate(cfg, b, entry.copy(), null, false);
            } catch (Throwable t) {
                // Internal modelling failure: refuse to keep precise values.
                return new Analysis(cfg, false, null);
            }
            totalSteps++;
            if (totalSteps > MAX_STEPS) {
                return new Analysis(cfg, false, null);
            }
            for (Cfg.Block s : b.succs) {
                if (!edgeAllowed(cfg, b, s, out)) {
                    continue;
                }
                State prop;
                if (s.isHandler) {
                    prop = handlerState(entry, out.exit, cfg, s, m);
                } else {
                    prop = out.exit;
                }
                State cur = entries.get(s);
                boolean changed;
                if (cur == null) {
                    entries.put(s, prop.copy());
                    changed = true;
                } else {
                    Integer sv = visits.get(s);
                    int svc = sv == null ? 0 : sv.intValue();
                    if (svc >= 4) {
                        changed = widenInto(cur, prop);
                    } else {
                        changed = mergeInto(cur, prop);
                    }
                }
                if (changed) {
                    work.add(s);
                }
            }
        }

        // ---- final recording pass ----
        Analysis a = new Analysis(cfg, true, entries);
        for (Cfg.Block b : cfg.blocks) {
            if (entries.get(b) != null) {
                b.reachable = true;
            }
        }
        for (Cfg.Block b : cfg.blocks) {
            State e = entries.get(b);
            if (e == null) {
                continue;
            }
            try {
                simulate(cfg, b, e.copy(), a, true);
            } catch (Throwable t) {
                return new Analysis(cfg, false, null);
            }
        }
        return a;
    }

    /** Whether a CFG edge can actually be taken, given the block's analysis. */
    private boolean edgeAllowed(Cfg cfg, Cfg.Block from, Cfg.Block to, SimOut out) {
        if (to.isHandler) {
            return true;
        }
        AbstractInsnNode term = from.terminator();
        if (term == null) {
            return true;
        }
        int op = term.opcode;
        if (Cfg.isConditionalJump(op)) {
            AbstractInsnNode target = ((AbstractInsnNode.JumpInsn) term).target;
            Cfg.Block tb = target == null ? null : cfg.blockOf(target);
            if (out.outcome == OUTCOME_ALWAYS) {
                return tb == null || to == tb;
            }
            if (out.outcome == OUTCOME_NEVER) {
                // The fallthrough edge always goes to the next block in layout.
                Cfg.Block next = from.id + 1 < cfg.blocks.size()
                        ? cfg.blocks.get(from.id + 1) : null;
                if (tb == next) {
                    return true; // both edges lead to the same block
                }
                return to != tb;
            }
            return true;
        }
        if ((op == Opcodes.TABLESWITCH || op == Opcodes.LOOKUPSWITCH)
                && out.switchKey != null) {
            AbstractInsnNode target = switchTarget(term, out.switchKey.intValue());
            Cfg.Block tb = target == null ? null : cfg.blockOf(target);
            return tb == null || to == tb;
        }
        return true;
    }

    /** Resolve a switch target label for a constant key. */
    public static AbstractInsnNode switchTarget(AbstractInsnNode sw, int key) {
        if (sw instanceof AbstractInsnNode.TableSwitchInsn) {
            AbstractInsnNode.TableSwitchInsn ts = (AbstractInsnNode.TableSwitchInsn) sw;
            if (key >= ts.min && key <= ts.max) {
                int i = key - ts.min;
                if (i >= 0 && i < ts.labels.size()) {
                    return ts.labels.get(i);
                }
            }
            return ts.dflt;
        }
        if (sw instanceof AbstractInsnNode.LookupSwitchInsn) {
            AbstractInsnNode.LookupSwitchInsn ls = (AbstractInsnNode.LookupSwitchInsn) sw;
            for (int i = 0; i < ls.keys.size(); i++) {
                Integer k = ls.keys.get(i);
                if (k != null && k.intValue() == key) {
                    return i < ls.labels.size() ? ls.labels.get(i) : ls.dflt;
                }
            }
            return ls.dflt;
        }
        return null;
    }

    private static final class SimOut {
        final State exit;
        final Object dummy;
        int outcome = OUTCOME_UNKNOWN;
        Integer switchKey = null;

        SimOut(State exit, Object dummy) {
            this.exit = exit;
            this.dummy = dummy;
        }
    }

    private State topState(State e, ClassNode.MethodNode m) {
        AbsVal[] loc = new AbsVal[e.locals.length];
        for (int i = 0; i < loc.length; i++) {
            loc[i] = AbsVal.top();
        }
        return new State(loc, new ArrayList<AbsVal>());
    }

    private State handlerState(State entry, State exit, Cfg cfg, Cfg.Block h,
                               ClassNode.MethodNode m) {
        AbsVal[] loc = new AbsVal[entry.locals.length];
        for (int i = 0; i < loc.length; i++) {
            AbsVal a = i < entry.locals.length ? entry.locals[i] : null;
            AbsVal b = i < exit.locals.length ? exit.locals[i] : null;
            loc[i] = AbsVal.merge(a == null ? AbsVal.top() : a,
                    b == null ? AbsVal.top() : b, hierarchy);
        }
        List<AbsVal> stack = new ArrayList<AbsVal>();
        stack.add(AbsVal.ref(handlerType(m, h)));
        return new State(loc, stack);
    }

    private String handlerType(ClassNode.MethodNode m, Cfg.Block h) {
        if (m.tryCatch != null) {
            for (Object[] tc : m.tryCatch) {
                if (tc[2] != null && cfgBlockContains(m, tc[2], h)) {
                    String type = (String) tc[3];
                    return type == null ? "java/lang/Throwable" : type;
                }
            }
        }
        return "java/lang/Throwable";
    }

    private boolean cfgBlockContains(ClassNode.MethodNode m, Object label, Cfg.Block h) {
        if (label == null) {
            return false;
        }
        for (AbstractInsnNode n : h.all) {
            if (n == label) {
                return true;
            }
        }
        return false;
    }

    // ==================================================================
    // Initial state from the method descriptor
    // ==================================================================

    private State initialState(ClassNode cn, ClassNode.MethodNode m) {
        int maxLocals = Math.max(m.maxLocals, 1);
        AbsVal[] locals = new AbsVal[maxLocals];
        for (int i = 0; i < locals.length; i++) {
            locals[i] = AbsVal.top();
        }
        int slot = 0;
        if (!m.isStatic()) {
            locals[slot++] = AbsVal.ref(cn.thisName);
        }
        List<String> params = paramDescs(m.desc);
        for (String d : params) {
            if (slot >= locals.length) {
                break;
            }
            locals[slot] = fromDesc(d);
            if (d.equals("J") || d.equals("D")) {
                if (slot + 1 < locals.length) {
                    locals[slot + 1] = AbsVal.top();
                }
                slot += 2;
            } else {
                slot++;
            }
        }
        return new State(locals, new ArrayList<AbsVal>());
    }

    // ==================================================================
    // Merge / widen
    // ==================================================================

    private boolean mergeInto(State dst, State src) {
        boolean changed = false;
        int n = Math.min(dst.locals.length, src.locals.length);
        for (int i = 0; i < n; i++) {
            AbsVal da = dst.locals[i] == null ? AbsVal.top() : dst.locals[i];
            AbsVal sa = src.locals[i] == null ? AbsVal.top() : src.locals[i];
            AbsVal m = AbsVal.merge(da, sa, hierarchy);
            if (!equiv(da, m)) {
                dst.locals[i] = m;
                changed = true;
            }
        }
        if (dst.stack.size() != src.stack.size()) {
            if (!(dst.stack.size() == 0 && src.stack.size() == 0)) {
                dst.stack.clear();
                for (int i = 0; i < src.stack.size(); i++) {
                    dst.stack.add(AbsVal.top());
                }
                changed = true;
            }
        } else {
            for (int i = 0; i < src.stack.size(); i++) {
                AbsVal m = AbsVal.merge(dst.stack.get(i), src.stack.get(i), hierarchy);
                if (!equiv(dst.stack.get(i), m)) {
                    dst.stack.set(i, m);
                    changed = true;
                }
            }
        }
        return changed;
    }

    /** Widening: any cell that differs becomes unknown of the same kind. */
    private boolean widenInto(State dst, State src) {
        boolean changed = false;
        int n = Math.min(dst.locals.length, src.locals.length);
        for (int i = 0; i < n; i++) {
            AbsVal da = dst.locals[i] == null ? AbsVal.top() : dst.locals[i];
            AbsVal sa = src.locals[i] == null ? AbsVal.top() : src.locals[i];
            AbsVal w = widen(da, sa);
            if (!equiv(da, w)) {
                dst.locals[i] = w;
                changed = true;
            }
        }
        if (dst.stack.size() == src.stack.size()) {
            for (int i = 0; i < src.stack.size(); i++) {
                AbsVal w = widen(dst.stack.get(i), src.stack.get(i));
                if (!equiv(dst.stack.get(i), w)) {
                    dst.stack.set(i, w);
                    changed = true;
                }
            }
        } else {
            dst.stack.clear();
            for (int i = 0; i < src.stack.size(); i++) {
                dst.stack.add(AbsVal.top());
            }
            changed = true;
        }
        return changed;
    }

    private static AbsVal widen(AbsVal a, AbsVal b) {
        if (equiv(a, b)) {
            return a;
        }
        if (a == null || b == null) {
            return AbsVal.top();
        }
        if (a.kind != b.kind) {
            return AbsVal.top();
        }
        switch (a.kind) {
            case AbsVal.INT: return AbsVal.unknownInt();
            case AbsVal.LONG: return AbsVal.unknownLong();
            case AbsVal.FLOAT: return AbsVal.unknownFloat();
            case AbsVal.DOUBLE: return AbsVal.unknownDouble();
            case AbsVal.REF:
                return AbsVal.ref(a.refType != null && a.refType.equals(b.refType)
                        ? a.refType : null);
            default: return AbsVal.top();
        }
    }

    private static boolean equiv(AbsVal a, AbsVal b) {
        if (a == b) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        if (a.kind != b.kind) {
            return false;
        }
        switch (a.kind) {
            case AbsVal.INT:
            case AbsVal.LONG:
            case AbsVal.FLOAT:
            case AbsVal.DOUBLE:
                return a.hasConst == b.hasConst && (!a.hasConst || a.raw == b.raw);
            case AbsVal.REF:
                if (a.isNull != b.isNull) {
                    return false;
                }
                if (!eq(a.refType, b.refType)) {
                    return false;
                }
                if (a.refConst == b.refConst) {
                    return true;
                }
                if (a.refConst instanceof String && b.refConst instanceof String) {
                    return a.refConst.equals(b.refConst);
                }
                return a.refConst == null && b.refConst == null;
            default:
                return true;
        }
    }

    private static boolean eq(Object a, Object b) {
        return a == null ? b == null : a.equals(b);
    }

    // ==================================================================
    // Instruction simulation
    // ==================================================================

    /**
     * Execute one basic block from {@code st}. When {@code rec} is non-null the
     * per-instruction results / branch outcomes are recorded into it.
     */
    private SimOut simulate(Cfg cfg, Cfg.Block b, State st, Analysis rec, boolean record) {
        SimOut out = new SimOut(st, null);
        for (AbstractInsnNode n : b.real) {
            step(n, st, cfg, rec, record, out);
        }
        return out;
    }

    private void step(AbstractInsnNode n, State st, Cfg cfg, Analysis rec,
                      boolean record, SimOut out) {
        int op = n.opcode;
        AbsVal r = null;
        int sp0 = st.stack.size();
        switch (op) {
            case Opcodes.NOP:
                break;
            case Opcodes.ACONST_NULL:
                st.push(AbsVal.nullVal());
                break;
            case Opcodes.ICONST_M1: case Opcodes.ICONST_0: case Opcodes.ICONST_1:
            case Opcodes.ICONST_2: case Opcodes.ICONST_3: case Opcodes.ICONST_4:
            case Opcodes.ICONST_5:
                st.push(AbsVal.intVal(op - Opcodes.ICONST_0));
                break;
            case Opcodes.LCONST_0: case Opcodes.LCONST_1:
                st.push(AbsVal.longVal(op - Opcodes.LCONST_0));
                break;
            case Opcodes.FCONST_0: case Opcodes.FCONST_1: case Opcodes.FCONST_2:
                st.push(AbsVal.floatVal(op - Opcodes.FCONST_0));
                break;
            case Opcodes.DCONST_0: case Opcodes.DCONST_1:
                st.push(AbsVal.doubleVal(op - Opcodes.DCONST_0));
                break;
            case Opcodes.BIPUSH: case Opcodes.SIPUSH:
                st.push(AbsVal.intVal(((AbstractInsnNode.IntInsn) n).operand));
                break;
            case Opcodes.LDC: case Opcodes.LDC_W: case Opcodes.LDC2_W:
                st.push(ldc(((AbstractInsnNode.LdcInsn) n).cst));
                break;

            case Opcodes.ILOAD: case Opcodes.LLOAD: case Opcodes.FLOAD:
            case Opcodes.DLOAD: case Opcodes.ALOAD:
                st.push(local(st, ((AbstractInsnNode.VarInsn) n).var));
                break;
            case Opcodes.ILOAD_0: case Opcodes.ILOAD_1: case Opcodes.ILOAD_2: case Opcodes.ILOAD_3:
                st.push(local(st, op - Opcodes.ILOAD_0));
                break;
            case Opcodes.LLOAD_0: case Opcodes.LLOAD_1: case Opcodes.LLOAD_2: case Opcodes.LLOAD_3:
                st.push(local(st, op - Opcodes.LLOAD_0));
                break;
            case Opcodes.FLOAD_0: case Opcodes.FLOAD_1: case Opcodes.FLOAD_2: case Opcodes.FLOAD_3:
                st.push(local(st, op - Opcodes.FLOAD_0));
                break;
            case Opcodes.DLOAD_0: case Opcodes.DLOAD_1: case Opcodes.DLOAD_2: case Opcodes.DLOAD_3:
                st.push(local(st, op - Opcodes.DLOAD_0));
                break;
            case Opcodes.ALOAD_0: case Opcodes.ALOAD_1: case Opcodes.ALOAD_2: case Opcodes.ALOAD_3:
                st.push(local(st, op - Opcodes.ALOAD_0));
                break;
            case Opcodes.ISTORE: case Opcodes.LSTORE: case Opcodes.FSTORE:
            case Opcodes.DSTORE: case Opcodes.ASTORE:
                store(st, ((AbstractInsnNode.VarInsn) n).var, st.pop());
                break;
            case Opcodes.ISTORE_0: case Opcodes.ISTORE_1: case Opcodes.ISTORE_2: case Opcodes.ISTORE_3:
                store(st, op - Opcodes.ISTORE_0, st.pop());
                break;
            case Opcodes.LSTORE_0: case Opcodes.LSTORE_1: case Opcodes.LSTORE_2: case Opcodes.LSTORE_3:
                store(st, op - Opcodes.LSTORE_0, st.pop());
                break;
            case Opcodes.FSTORE_0: case Opcodes.FSTORE_1: case Opcodes.FSTORE_2: case Opcodes.FSTORE_3:
                store(st, op - Opcodes.FSTORE_0, st.pop());
                break;
            case Opcodes.DSTORE_0: case Opcodes.DSTORE_1: case Opcodes.DSTORE_2: case Opcodes.DSTORE_3:
                store(st, op - Opcodes.DSTORE_0, st.pop());
                break;
            case Opcodes.ASTORE_0: case Opcodes.ASTORE_1: case Opcodes.ASTORE_2: case Opcodes.ASTORE_3:
                store(st, op - Opcodes.ASTORE_0, st.pop());
                break;
            case Opcodes.IINC: {
                AbstractInsnNode.IincInsn ii = (AbstractInsnNode.IincInsn) n;
                AbsVal v = local(st, ii.var);
                if (v != null && v.isInt()) {
                    store(st, ii.var, v.hasConst
                            ? AbsVal.intVal(v.asInt() + ii.incr)
                            : AbsVal.unknownInt());
                } else {
                    store(st, ii.var, AbsVal.unknownInt());
                }
                break;
            }

            // ---------- stack ops ----------
            case Opcodes.POP:
                st.pop();
                break;
            case Opcodes.POP2: {
                AbsVal v = st.pop();
                if (v.width() == 1) {
                    st.pop();
                }
                break;
            }
            case Opcodes.DUP:
                st.push(st.peek());
                break;
            case Opcodes.DUP_X1: {
                AbsVal v1 = st.pop(), v2 = st.pop();
                st.push(v1); st.push(v2); st.push(v1);
                break;
            }
            case Opcodes.DUP_X2: {
                AbsVal v1 = st.pop(), v2 = st.pop();
                if (v2.width() == 2) {
                    st.push(v1); st.push(v2); st.push(v1);
                } else {
                    AbsVal v3 = st.pop();
                    st.push(v1); st.push(v3); st.push(v2); st.push(v1);
                }
                break;
            }
            case Opcodes.DUP2: {
                AbsVal v1 = st.pop();
                if (v1.width() == 2) {
                    st.push(v1); st.push(v1);
                } else {
                    AbsVal v2 = st.pop();
                    st.push(v2); st.push(v1); st.push(v2); st.push(v1);
                }
                break;
            }
            case Opcodes.DUP2_X1: {
                AbsVal v1 = st.pop();
                if (v1.width() == 2) {
                    AbsVal v2 = st.pop();
                    st.push(v1); st.push(v2); st.push(v1);
                } else {
                    AbsVal v2 = st.pop(), v3 = st.pop();
                    st.push(v2); st.push(v1); st.push(v3); st.push(v2); st.push(v1);
                }
                break;
            }
            case Opcodes.DUP2_X2: {
                AbsVal v1 = st.pop();
                if (v1.width() == 2) {
                    AbsVal v2 = st.pop();
                    if (v2.width() == 2) {
                        st.push(v1); st.push(v2); st.push(v1);
                    } else {
                        AbsVal v3 = st.pop();
                        st.push(v1); st.push(v3); st.push(v2); st.push(v1);
                    }
                } else {
                    AbsVal v2 = st.pop(), v3 = st.pop();
                    if (v3.width() == 2) {
                        st.push(v2); st.push(v1); st.push(v3); st.push(v2); st.push(v1);
                    } else {
                        AbsVal v4 = st.pop();
                        st.push(v2); st.push(v1); st.push(v4); st.push(v3); st.push(v2); st.push(v1);
                    }
                }
                break;
            }
            case Opcodes.SWAP: {
                AbsVal v1 = st.pop(), v2 = st.pop();
                st.push(v1); st.push(v2);
                break;
            }

            // ---------- int arithmetic ----------
            case Opcodes.IADD: case Opcodes.ISUB: case Opcodes.IMUL: case Opcodes.IDIV:
            case Opcodes.IREM: case Opcodes.ISHL: case Opcodes.ISHR: case Opcodes.IUSHR:
            case Opcodes.IAND: case Opcodes.IOR: case Opcodes.IXOR: {
                AbsVal b = st.pop(), a = st.pop();
                r = intOp(op, a, b);
                st.push(r);
                break;
            }
            case Opcodes.LADD: case Opcodes.LSUB: case Opcodes.LMUL: case Opcodes.LDIV:
            case Opcodes.LREM: case Opcodes.LSHL: case Opcodes.LSHR: case Opcodes.LUSHR:
            case Opcodes.LAND: case Opcodes.LOR: case Opcodes.LXOR: {
                AbsVal b = st.pop(), a = st.pop();
                r = longOp(op, a, b);
                st.push(r);
                break;
            }
            case Opcodes.FADD: case Opcodes.FSUB: case Opcodes.FMUL: case Opcodes.FDIV:
            case Opcodes.FREM: {
                AbsVal b = st.pop(), a = st.pop();
                r = floatOp(op, a, b);
                st.push(r);
                break;
            }
            case Opcodes.DADD: case Opcodes.DSUB: case Opcodes.DMUL: case Opcodes.DDIV:
            case Opcodes.DREM: {
                AbsVal b = st.pop(), a = st.pop();
                r = doubleOp(op, a, b);
                st.push(r);
                break;
            }
            case Opcodes.INEG: {
                AbsVal a = st.pop();
                r = a.isInt() && a.hasConst ? AbsVal.intVal(-a.asInt()) : AbsVal.unknownInt();
                st.push(r);
                break;
            }
            case Opcodes.LNEG: {
                AbsVal a = st.pop();
                r = a.isLong() && a.hasConst ? AbsVal.longVal(-a.asLong()) : AbsVal.unknownLong();
                st.push(r);
                break;
            }
            case Opcodes.FNEG: {
                AbsVal a = st.pop();
                r = a.isFloat() && a.hasConst ? AbsVal.floatVal(-a.asFloat()) : AbsVal.unknownFloat();
                st.push(r);
                break;
            }
            case Opcodes.DNEG: {
                AbsVal a = st.pop();
                r = a.isDouble() && a.hasConst ? AbsVal.doubleVal(-a.asDouble()) : AbsVal.unknownDouble();
                st.push(r);
                break;
            }

            // ---------- conversions ----------
            case Opcodes.I2L: { AbsVal a = st.pop(); r = a.isInt() && a.hasConst ? AbsVal.longVal((long) a.asInt()) : AbsVal.unknownLong(); st.push(r); break; }
            case Opcodes.I2F: { AbsVal a = st.pop(); r = a.isInt() && a.hasConst ? AbsVal.floatVal((float) a.asInt()) : AbsVal.unknownFloat(); st.push(r); break; }
            case Opcodes.I2D: { AbsVal a = st.pop(); r = a.isInt() && a.hasConst ? AbsVal.doubleVal((double) a.asInt()) : AbsVal.unknownDouble(); st.push(r); break; }
            case Opcodes.L2I: { AbsVal a = st.pop(); r = a.isLong() && a.hasConst ? AbsVal.intVal((int) a.asLong()) : AbsVal.unknownInt(); st.push(r); break; }
            case Opcodes.L2F: { AbsVal a = st.pop(); r = a.isLong() && a.hasConst ? AbsVal.floatVal((float) a.asLong()) : AbsVal.unknownFloat(); st.push(r); break; }
            case Opcodes.L2D: { AbsVal a = st.pop(); r = a.isLong() && a.hasConst ? AbsVal.doubleVal((double) a.asLong()) : AbsVal.unknownDouble(); st.push(r); break; }
            case Opcodes.F2I: { AbsVal a = st.pop(); r = a.isFloat() && a.hasConst ? AbsVal.intVal((int) a.asFloat()) : AbsVal.unknownInt(); st.push(r); break; }
            case Opcodes.F2L: { AbsVal a = st.pop(); r = a.isFloat() && a.hasConst ? AbsVal.longVal((long) a.asFloat()) : AbsVal.unknownLong(); st.push(r); break; }
            case Opcodes.F2D: { AbsVal a = st.pop(); r = a.isFloat() && a.hasConst ? AbsVal.doubleVal((double) a.asFloat()) : AbsVal.unknownDouble(); st.push(r); break; }
            case Opcodes.D2I: { AbsVal a = st.pop(); r = a.isDouble() && a.hasConst ? AbsVal.intVal((int) a.asDouble()) : AbsVal.unknownInt(); st.push(r); break; }
            case Opcodes.D2L: { AbsVal a = st.pop(); r = a.isDouble() && a.hasConst ? AbsVal.longVal((long) a.asDouble()) : AbsVal.unknownLong(); st.push(r); break; }
            case Opcodes.D2F: { AbsVal a = st.pop(); r = a.isDouble() && a.hasConst ? AbsVal.floatVal((float) a.asDouble()) : AbsVal.unknownFloat(); st.push(r); break; }
            case Opcodes.I2B: { AbsVal a = st.pop(); r = a.isInt() && a.hasConst ? AbsVal.intVal((byte) a.asInt()) : AbsVal.unknownInt(); st.push(r); break; }
            case Opcodes.I2C: { AbsVal a = st.pop(); r = a.isInt() && a.hasConst ? AbsVal.intVal((char) a.asInt()) : AbsVal.unknownInt(); st.push(r); break; }
            case Opcodes.I2S: { AbsVal a = st.pop(); r = a.isInt() && a.hasConst ? AbsVal.intVal((short) a.asInt()) : AbsVal.unknownInt(); st.push(r); break; }

            // ---------- comparisons ----------
            case Opcodes.LCMP: {
                AbsVal b = st.pop(), a = st.pop();
                r = a.isLong() && b.isLong() && a.hasConst && b.hasConst
                        ? AbsVal.intVal(Long.compare(a.asLong(), b.asLong())) : AbsVal.unknownInt();
                st.push(r);
                break;
            }
            case Opcodes.FCMPL: case Opcodes.FCMPG: {
                AbsVal b = st.pop(), a = st.pop();
                boolean g = op == Opcodes.FCMPG;
                if (a.isFloat() && b.isFloat() && a.hasConst && b.hasConst) {
                    r = AbsVal.intVal(fcmp(a.asFloat(), b.asFloat(), g));
                } else {
                    r = AbsVal.unknownInt();
                }
                st.push(r);
                break;
            }
            case Opcodes.DCMPL: case Opcodes.DCMPG: {
                AbsVal b = st.pop(), a = st.pop();
                boolean g = op == Opcodes.DCMPG;
                if (a.isDouble() && b.isDouble() && a.hasConst && b.hasConst) {
                    r = AbsVal.intVal(dcmp(a.asDouble(), b.asDouble(), g));
                } else {
                    r = AbsVal.unknownInt();
                }
                st.push(r);
                break;
            }

            // ---------- branches ----------
            case Opcodes.IFEQ: case Opcodes.IFNE: case Opcodes.IFLT:
            case Opcodes.IFGE: case Opcodes.IFGT: case Opcodes.IFLE: {
                AbsVal a = st.pop();
                recordOutcome(rec, record, n, out,
                        a.isInt() && a.hasConst ? (cond(op, a.asInt()) ? OUTCOME_ALWAYS : OUTCOME_NEVER) : OUTCOME_UNKNOWN);
                break;
            }
            case Opcodes.IF_ICMPEQ: case Opcodes.IF_ICMPNE: case Opcodes.IF_ICMPLT:
            case Opcodes.IF_ICMPGE: case Opcodes.IF_ICMPGT: case Opcodes.IF_ICMPLE: {
                AbsVal b = st.pop(), a = st.pop();
                int oc = OUTCOME_UNKNOWN;
                if (a.isInt() && b.isInt() && a.hasConst && b.hasConst) {
                    oc = intCond(op, a.asInt(), b.asInt()) ? OUTCOME_ALWAYS : OUTCOME_NEVER;
                }
                recordOutcome(rec, record, n, out, oc);
                break;
            }
            case Opcodes.IF_ACMPEQ: case Opcodes.IF_ACMPNE: {
                AbsVal b = st.pop(), a = st.pop();
                boolean isEq = false, isNeq = false;
                if (a.isRef() && b.isRef()) {
                    if (a.isNull && b.isNull) {
                        isEq = true;
                    } else if (a.isNull && definitelyNonNull(b)
                            || b.isNull && definitelyNonNull(a)) {
                        isNeq = true;
                    } else if (a.refConst instanceof Interpreter.Arr
                            && b.refConst instanceof Interpreter.Arr) {
                        // Arrays are fresh objects with identity.
                        if (a.refConst == b.refConst) {
                            isEq = true;
                        } else {
                            isNeq = true;
                        }
                    }
                }
                int oc = OUTCOME_UNKNOWN;
                if (isEq || isNeq) {
                    oc = (op == Opcodes.IF_ACMPEQ) == isEq ? OUTCOME_ALWAYS : OUTCOME_NEVER;
                }
                recordOutcome(rec, record, n, out, oc);
                break;
            }
            case Opcodes.IFNULL: case Opcodes.IFNONNULL: {
                AbsVal a = st.pop();
                int oc = OUTCOME_UNKNOWN;
                if (a.isRef()) {
                    if (a.isNull) {
                        oc = op == Opcodes.IFNULL ? OUTCOME_ALWAYS : OUTCOME_NEVER;
                    } else if (definitelyNonNull(a)) {
                        oc = op == Opcodes.IFNULL ? OUTCOME_NEVER : OUTCOME_ALWAYS;
                    }
                }
                recordOutcome(rec, record, n, out, oc);
                break;
            }
            case Opcodes.GOTO: case Opcodes.GOTO_W:
                break;
            case Opcodes.TABLESWITCH: case Opcodes.LOOKUPSWITCH: {
                AbsVal a = st.pop();
                if (a.isInt() && a.hasConst) {
                    Integer key = Integer.valueOf(a.asInt());
                    out.switchKey = key;
                    if (rec != null && record) {
                        rec.switchKeys.put(n, key);
                    }
                }
                break;
            }
            case Opcodes.IRETURN: case Opcodes.LRETURN: case Opcodes.FRETURN:
            case Opcodes.DRETURN: case Opcodes.ARETURN:
                st.pop();
                break;
            case Opcodes.RETURN:
                break;
            case Opcodes.ATHROW:
                st.pop();
                break;

            // ---------- arrays ----------
            case Opcodes.ARRAYLENGTH: {
                AbsVal a = st.pop();
                if (a.isRef() && a.refConst instanceof Interpreter.Arr) {
                    r = AbsVal.intVal(((Interpreter.Arr) a.refConst).length);
                } else {
                    r = AbsVal.unknownInt();
                }
                st.push(r);
                break;
            }
            case Opcodes.NEWARRAY: {
                AbsVal len = st.pop();
                int at = ((AbstractInsnNode.IntInsn) n).operand;
                String desc = newArrayDesc(at);
                String elem = newArrayElem(at);
                if (len.hasConst && len.isInt() && len.asInt() >= 0 && len.asInt() <= 65535) {
                    Interpreter.Arr arr = alloc(elem, len.asInt());
                    ownedArrays.put(arr, Boolean.TRUE);
                    r = AbsVal.refConst(desc, arr);
                } else {
                    r = AbsVal.ref(desc);
                }
                st.push(r);
                break;
            }
            case Opcodes.ANEWARRAY: {
                AbsVal len = st.pop();
                String desc = ((AbstractInsnNode.TypeInsn) n).desc;
                String arrDesc = desc.startsWith("[") ? "[" + desc : "[L" + desc + ";";
                if (len.hasConst && len.isInt() && len.asInt() >= 0 && len.asInt() <= 65535) {
                    Interpreter.Arr arr = alloc("L", len.asInt());
                    ownedArrays.put(arr, Boolean.TRUE);
                    r = AbsVal.refConst(arrDesc, arr);
                } else {
                    r = AbsVal.ref(arrDesc);
                }
                st.push(r);
                break;
            }
            case Opcodes.MULTIANEWARRAY: {
                AbstractInsnNode.MultiANewArrayInsn ma = (AbstractInsnNode.MultiANewArrayInsn) n;
                for (int i = 0; i < ma.dims; i++) {
                    st.pop();
                }
                st.push(AbsVal.ref(ma.desc));
                break;
            }
            case Opcodes.IALOAD: case Opcodes.LALOAD: case Opcodes.FALOAD: case Opcodes.DALOAD:
            case Opcodes.AALOAD: case Opcodes.BALOAD: case Opcodes.CALOAD: case Opcodes.SALOAD: {
                AbsVal idx = st.pop(), arr = st.pop();
                r = arrayLoad(op, arr, idx);
                st.push(r);
                break;
            }
            case Opcodes.IASTORE: case Opcodes.LASTORE: case Opcodes.FASTORE: case Opcodes.DASTORE:
            case Opcodes.AASTORE: case Opcodes.BASTORE: case Opcodes.CASTORE: case Opcodes.SASTORE: {
                AbsVal val = st.pop(), idx = st.pop(), arr = st.pop();
                arrayStore(op, arr, idx, val);
                break;
            }

            // ---------- objects ----------
            case Opcodes.NEW: {
                String desc = ((AbstractInsnNode.TypeInsn) n).desc;
                st.push(AbsVal.uninit(n, desc));
                break;
            }
            case Opcodes.CHECKCAST: {
                AbsVal a = st.pop();
                String desc = ((AbstractInsnNode.TypeInsn) n).desc;
                if (a.isRef()) {
                    if (a.isNull) {
                        r = a;
                    } else if (a.refConst != null) {
                        r = AbsVal.refConst(desc, a.refConst);
                    } else if (a.uninitId != null) {
                        r = AbsVal.uninit(a.uninitId, desc);
                    } else {
                        r = AbsVal.ref(desc);
                    }
                } else {
                    r = a;
                }
                st.push(r);
                break;
            }
            case Opcodes.INSTANCEOF: {
                AbsVal a = st.pop();
                String desc = ((AbstractInsnNode.TypeInsn) n).desc;
                int res = -1; // unknown
                if (a.isRef()) {
                    if (a.isNull) {
                        res = 0;
                    } else {
                        String at = a.refConst instanceof String
                                ? "java/lang/String" : a.refType;
                        if (at != null) {
                            if (at.equals(desc) || isSubtype(at, desc)) {
                                res = 1;
                            } else if (definitelyNotInstance(at, desc)) {
                                res = 0;
                            }
                        }
                    }
                }
                st.push(res < 0 ? AbsVal.unknownInt() : AbsVal.intVal(res));
                break;
            }
            case Opcodes.GETSTATIC: {
                AbstractInsnNode.FieldInsn f = (AbstractInsnNode.FieldInsn) n;
                AbsVal fv = staticField(f.owner, f.name, f.desc);
                st.push(fv);
                break;
            }
            case Opcodes.PUTSTATIC:
                st.pop();
                break;
            case Opcodes.GETFIELD: {
                AbstractInsnNode.FieldInsn f = (AbstractInsnNode.FieldInsn) n;
                st.pop();
                st.push(fromDesc(f.desc));
                break;
            }
            case Opcodes.PUTFIELD:
                st.pop();
                st.pop();
                break;

            // ---------- invoke ----------
            case Opcodes.INVOKEVIRTUAL: case Opcodes.INVOKESPECIAL:
            case Opcodes.INVOKESTATIC: case Opcodes.INVOKEINTERFACE: {
                AbstractInsnNode.MethodInsn mi = (AbstractInsnNode.MethodInsn) n;
                int argc = paramDescs(mi.desc).size();
                AbsVal[] args = new AbsVal[argc];
                for (int i = argc - 1; i >= 0; i--) {
                    args[i] = st.pop();
                }
                AbsVal recv = null;
                if (op != Opcodes.INVOKESTATIC) {
                    recv = st.pop();
                }
                r = invokeValue(op, mi.owner, mi.name, mi.desc, recv, args);
                if (r != null) {
                    st.push(r);
                }
                break;
            }
            case Opcodes.INVOKEDYNAMIC: {
                AbstractInsnNode.InvokeDynamicInsn id = (AbstractInsnNode.InvokeDynamicInsn) n;
                int argc = paramDescs(id.desc).size();
                AbsVal[] args = new AbsVal[argc];
                for (int i = argc - 1; i >= 0; i--) {
                    args[i] = st.pop();
                }
                r = invokeDynamic(n, id, args);
                if (r != null) {
                    st.push(r);
                }
                break;
            }

            case Opcodes.MONITORENTER: case Opcodes.MONITOREXIT:
                st.pop();
                break;

            default:
                throw new IllegalStateException("unmodelled opcode " + op);
        }
        if (r == null && st.stack.size() == sp0 + 1) {
            r = st.peek();
        }
        if (rec != null && record && r != null) {
            rec.results.put(n, r);
        }
    }

    // ==================================================================
    // Helpers: locals, arrays, ldc
    // ==================================================================

    private static AbsVal local(State st, int slot) {
        if (slot < 0 || slot >= st.locals.length) {
            return AbsVal.top();
        }
        AbsVal v = st.locals[slot];
        return v == null ? AbsVal.top() : v;
    }

    private static void store(State st, int slot, AbsVal v) {
        if (slot < 0 || slot >= st.locals.length) {
            return;
        }
        st.locals[slot] = v;
        if (v != null && v.width() == 2 && slot + 1 < st.locals.length) {
            st.locals[slot + 1] = AbsVal.top();
        }
    }

    private static boolean definitelyNonNull(AbsVal a) {
        return a != null && !a.isNull && (a.refConst != null || a.uninitId != null);
    }

    private static String newArrayDesc(int atype) {
        switch (atype) {
            case 4: return "[Z";
            case 5: return "[C";
            case 6: return "[F";
            case 7: return "[D";
            case 8: return "[B";
            case 9: return "[S";
            case 10: return "[I";
            case 11: return "[J";
        }
        return "[I";
    }

    private static String newArrayElem(int atype) {
        switch (atype) {
            case 4: return "B";
            case 5: return "C";
            case 6: return "F";
            case 7: return "D";
            case 8: return "B";
            case 9: return "S";
            case 10: return "I";
            case 11: return "J";
        }
        return "I";
    }

    private static Interpreter.Arr alloc(String elem, int len) {
        switch (elem) {
            case "Z": case "B": return new Interpreter.Arr("B", new byte[len], len);
            case "C": return new Interpreter.Arr("C", new char[len], len);
            case "S": return new Interpreter.Arr("S", new short[len], len);
            case "I": return new Interpreter.Arr("I", new int[len], len);
            case "J": return new Interpreter.Arr("J", new long[len], len);
            case "F": return new Interpreter.Arr("F", new float[len], len);
            case "D": return new Interpreter.Arr("D", new double[len], len);
            default: return new Interpreter.Arr("L", new Value[len], len);
        }
    }

    private static AbsVal ldc(Object cst) {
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
        if (cst instanceof com.fullasm.classfile.ClassParser.ClassValue) {
            return AbsVal.ref("java/lang/Class");
        }
        if (cst instanceof com.fullasm.classfile.ClassParser.MethodTypeValue) {
            return AbsVal.ref("java/lang/invoke/MethodType");
        }
        if (cst instanceof com.fullasm.classfile.ClassParser.HandleValue) {
            return AbsVal.ref("java/lang/invoke/MethodHandle");
        }
        return AbsVal.ref("java/lang/Object");
    }

    private AbsVal fromDesc(String desc) {
        if (desc == null || desc.isEmpty()) {
            return AbsVal.top();
        }
        char c = desc.charAt(0);
        switch (c) {
            case 'Z': case 'B': case 'C': case 'S': case 'I': return AbsVal.unknownInt();
            case 'J': return AbsVal.unknownLong();
            case 'F': return AbsVal.unknownFloat();
            case 'D': return AbsVal.unknownDouble();
            case 'L': return AbsVal.ref(desc.substring(1, desc.length() - 1));
            case '[': return AbsVal.ref(desc);
            default: return AbsVal.top();
        }
    }

    private static AbsVal arrayLoad(int op, AbsVal arrV, AbsVal idxV) {
        if (arrV.isRef() && arrV.refConst instanceof Interpreter.Arr
                && idxV.isInt() && idxV.hasConst) {
            Interpreter.Arr a = (Interpreter.Arr) arrV.refConst;
            int i = idxV.asInt();
            if (i < 0 || i >= a.length) {
                return loadUnknown(op);
            }
            switch (a.elem) {
                case "B": return AbsVal.intVal(((byte[]) a.data)[i]);
                case "C": return AbsVal.intVal(((char[]) a.data)[i]);
                case "S": return AbsVal.intVal(((short[]) a.data)[i]);
                case "I": return AbsVal.intVal(((int[]) a.data)[i]);
                case "J": return AbsVal.longVal(((long[]) a.data)[i]);
                case "F": return AbsVal.floatVal(((float[]) a.data)[i]);
                case "D": return AbsVal.doubleVal(((double[]) a.data)[i]);
                default: {
                    Object[] d = (Object[]) a.data;
                    Object v = d[i];
                    if (v instanceof AbsVal) {
                        return (AbsVal) v;
                    }
                    if (v instanceof Value) {
                        return AbsVal.fromValue((Value) v);
                    }
                    return AbsVal.nullVal();
                }
            }
        }
        return loadUnknown(op);
    }

    private static AbsVal loadUnknown(int op) {
        switch (op) {
            case Opcodes.LALOAD: return AbsVal.unknownLong();
            case Opcodes.FALOAD: return AbsVal.unknownFloat();
            case Opcodes.DALOAD: return AbsVal.unknownDouble();
            case Opcodes.AALOAD: return AbsVal.ref(null);
            default: return AbsVal.unknownInt();
        }
    }

    private static void arrayStore(int op, AbsVal arrV, AbsVal idxV, AbsVal val) {
        if (!(arrV.isRef() && arrV.refConst instanceof Interpreter.Arr
                && idxV.isInt() && idxV.hasConst)) {
            return;
        }
        Interpreter.Arr a = (Interpreter.Arr) arrV.refConst;
        int i = idxV.asInt();
        if (i < 0 || i >= a.length) {
            return;
        }
        switch (a.elem) {
            case "B": ((byte[]) a.data)[i] = val.hasConst ? (byte) val.asInt() : 0; break;
            case "C": ((char[]) a.data)[i] = val.hasConst ? (char) val.asInt() : 0; break;
            case "S": ((short[]) a.data)[i] = val.hasConst ? (short) val.asInt() : 0; break;
            case "I": ((int[]) a.data)[i] = val.hasConst ? val.asInt() : 0; break;
            case "J": ((long[]) a.data)[i] = val.hasConst ? val.asLong() : 0L; break;
            case "F": ((float[]) a.data)[i] = val.hasConst ? val.asFloat() : 0f; break;
            case "D": ((double[]) a.data)[i] = val.hasConst ? val.asDouble() : 0d; break;
            default: {
                if (a.data instanceof Value[]) {
                    Value v = val.toValue();
                    ((Value[]) a.data)[i] = v != null ? v : Value.top();
                } else {
                    ((Object[]) a.data)[i] = val;
                }
                break;
            }
        }
    }

    // ==================================================================
    // Arithmetic helpers
    // ==================================================================

    private static AbsVal intOp(int op, AbsVal a, AbsVal b) {
        if (!a.isInt() || !b.isInt()) {
            return AbsVal.unknownInt();
        }
        boolean ac = a.hasConst, bc = b.hasConst;
        // Identity / absorbing rules that hold even without constants.
        switch (op) {
            case Opcodes.IADD:
                if (ac && a.asInt() == 0) return b;
                if (bc && b.asInt() == 0) return a;
                break;
            case Opcodes.ISUB:
                if (bc && b.asInt() == 0) return a;
                break;
            case Opcodes.IMUL:
                if (ac && a.asInt() == 0) return AbsVal.intVal(0);
                if (bc && b.asInt() == 0) return AbsVal.intVal(0);
                if (ac && a.asInt() == 1) return b;
                if (bc && b.asInt() == 1) return a;
                break;
            case Opcodes.IDIV:
                if (bc && b.asInt() == 1) return a;
                break;
            case Opcodes.IREM:
                if (bc && (b.asInt() == 1 || b.asInt() == -1)) return AbsVal.intVal(0);
                break;
            case Opcodes.IAND:
                if ((ac && a.asInt() == 0) || (bc && b.asInt() == 0)) return AbsVal.intVal(0);
                if (ac && a.asInt() == -1) return b;
                if (bc && b.asInt() == -1) return a;
                break;
            case Opcodes.IOR:
                if ((ac && a.asInt() == -1) || (bc && b.asInt() == -1)) return AbsVal.intVal(-1);
                if (ac && a.asInt() == 0) return b;
                if (bc && b.asInt() == 0) return a;
                break;
            case Opcodes.IXOR:
                if (ac && a.asInt() == 0) return b;
                if (bc && b.asInt() == 0) return a;
                if (ac && bc && a.asInt() == b.asInt()) return AbsVal.intVal(0);
                break;
            case Opcodes.ISHL: case Opcodes.ISHR: case Opcodes.IUSHR:
                if (bc && (b.asInt() & 31) == 0) return a;
                break;
            default:
                break;
        }
        if (!ac || !bc) {
            return AbsVal.unknownInt();
        }
        int x = a.asInt(), y = b.asInt();
        switch (op) {
            case Opcodes.IADD: return AbsVal.intVal(x + y);
            case Opcodes.ISUB: return AbsVal.intVal(x - y);
            case Opcodes.IMUL: return AbsVal.intVal(x * y);
            case Opcodes.IDIV: return y == 0 ? AbsVal.unknownInt() : AbsVal.intVal(x / y);
            case Opcodes.IREM: return y == 0 ? AbsVal.unknownInt() : AbsVal.intVal(x % y);
            case Opcodes.ISHL: return AbsVal.intVal(x << (y & 31));
            case Opcodes.ISHR: return AbsVal.intVal(x >> (y & 31));
            case Opcodes.IUSHR: return AbsVal.intVal(x >>> (y & 31));
            case Opcodes.IAND: return AbsVal.intVal(x & y);
            case Opcodes.IOR: return AbsVal.intVal(x | y);
            case Opcodes.IXOR: return AbsVal.intVal(x ^ y);
            default: return AbsVal.unknownInt();
        }
    }

    private static AbsVal longOp(int op, AbsVal a, AbsVal b) {
        boolean shift = op == Opcodes.LSHL || op == Opcodes.LSHR || op == Opcodes.LUSHR;
        if (shift) {
            if (!a.isLong() || !b.isInt()) {
                return AbsVal.unknownLong();
            }
        } else if (!a.isLong() || !b.isLong()) {
            return AbsVal.unknownLong();
        }
        boolean ac = a.hasConst, bc = b.hasConst;
        if (shift && bc && (b.asInt() & 63) == 0) {
            return a;
        }
        if (!ac || !bc) {
            if (!shift) {
                if (op == Opcodes.LADD && bc && b.asLong() == 0) return a;
                if (op == Opcodes.LADD && ac && a.asLong() == 0) return b;
                if (op == Opcodes.LSUB && bc && b.asLong() == 0) return a;
                if (op == Opcodes.LMUL && bc && b.asLong() == 1) return a;
                if (op == Opcodes.LMUL && ac && a.asLong() == 1) return b;
                if (op == Opcodes.LMUL && ((bc && b.asLong() == 0) || (ac && a.asLong() == 0))) {
                    return AbsVal.longVal(0);
                }
                if (op == Opcodes.LAND && ((bc && b.asLong() == 0) || (ac && a.asLong() == 0))) {
                    return AbsVal.longVal(0);
                }
                if (op == Opcodes.LAND && bc && b.asLong() == -1L) return a;
                if (op == Opcodes.LAND && ac && a.asLong() == -1L) return b;
                if (op == Opcodes.LOR && bc && b.asLong() == 0) return a;
                if (op == Opcodes.LOR && ac && a.asLong() == 0) return b;
                if (op == Opcodes.LXOR && bc && b.asLong() == 0) return a;
                if (op == Opcodes.LXOR && ac && a.asLong() == 0) return b;
            }
            return AbsVal.unknownLong();
        }
        long x = a.asLong();
        if (shift) {
            int y = b.asInt();
            switch (op) {
                case Opcodes.LSHL: return AbsVal.longVal(x << (y & 63));
                case Opcodes.LSHR: return AbsVal.longVal(x >> (y & 63));
                case Opcodes.LUSHR: return AbsVal.longVal(x >>> (y & 63));
                default: return AbsVal.unknownLong();
            }
        }
        long y = b.asLong();
        switch (op) {
            case Opcodes.LADD: return AbsVal.longVal(x + y);
            case Opcodes.LSUB: return AbsVal.longVal(x - y);
            case Opcodes.LMUL: return AbsVal.longVal(x * y);
            case Opcodes.LDIV: return y == 0 ? AbsVal.unknownLong() : AbsVal.longVal(x / y);
            case Opcodes.LREM: return y == 0 ? AbsVal.unknownLong() : AbsVal.longVal(x % y);
            case Opcodes.LAND: return AbsVal.longVal(x & y);
            case Opcodes.LOR: return AbsVal.longVal(x | y);
            case Opcodes.LXOR: return AbsVal.longVal(x ^ y);
            default: return AbsVal.unknownLong();
        }
    }

    private static AbsVal floatOp(int op, AbsVal a, AbsVal b) {
        if (!a.isFloat() || !b.isFloat() || !a.hasConst || !b.hasConst) {
            return AbsVal.unknownFloat();
        }
        float x = a.asFloat(), y = b.asFloat();
        switch (op) {
            case Opcodes.FADD: return AbsVal.floatVal(x + y);
            case Opcodes.FSUB: return AbsVal.floatVal(x - y);
            case Opcodes.FMUL: return AbsVal.floatVal(x * y);
            case Opcodes.FDIV: return AbsVal.floatVal(x / y);
            case Opcodes.FREM: return AbsVal.floatVal(x % y);
            default: return AbsVal.unknownFloat();
        }
    }

    private static AbsVal doubleOp(int op, AbsVal a, AbsVal b) {
        if (!a.isDouble() || !b.isDouble() || !a.hasConst || !b.hasConst) {
            return AbsVal.unknownDouble();
        }
        double x = a.asDouble(), y = b.asDouble();
        switch (op) {
            case Opcodes.DADD: return AbsVal.doubleVal(x + y);
            case Opcodes.DSUB: return AbsVal.doubleVal(x - y);
            case Opcodes.DMUL: return AbsVal.doubleVal(x * y);
            case Opcodes.DDIV: return AbsVal.doubleVal(x / y);
            case Opcodes.DREM: return AbsVal.doubleVal(x % y);
            default: return AbsVal.unknownDouble();
        }
    }

    private static boolean cond(int op, int c) {
        switch (op) {
            case Opcodes.IFEQ: return c == 0;
            case Opcodes.IFNE: return c != 0;
            case Opcodes.IFLT: return c < 0;
            case Opcodes.IFGE: return c >= 0;
            case Opcodes.IFGT: return c > 0;
            case Opcodes.IFLE: return c <= 0;
        }
        return false;
    }

    private static boolean intCond(int op, int a, int b) {
        switch (op) {
            case Opcodes.IF_ICMPEQ: return a == b;
            case Opcodes.IF_ICMPNE: return a != b;
            case Opcodes.IF_ICMPLT: return a < b;
            case Opcodes.IF_ICMPGE: return a >= b;
            case Opcodes.IF_ICMPGT: return a > b;
            case Opcodes.IF_ICMPLE: return a <= b;
        }
        return false;
    }

    private static int fcmp(float a, float b, boolean g) {
        if (Float.isNaN(a) || Float.isNaN(b)) {
            return g ? 1 : -1;
        }
        return a > b ? 1 : (a < b ? -1 : 0);
    }

    private static int dcmp(double a, double b, boolean g) {
        if (Double.isNaN(a) || Double.isNaN(b)) {
            return g ? 1 : -1;
        }
        return a > b ? 1 : (a < b ? -1 : 0);
    }

    private void recordOutcome(Analysis rec, boolean record, AbstractInsnNode n,
                               SimOut out, int oc) {
        out.outcome = oc;
        if (rec != null && record) {
            rec.outcomes.put(n, Integer.valueOf(oc));
        }
    }

    // ==================================================================
    // Fields / calls
    // ==================================================================

    private AbsVal staticField(String owner, String name, String desc) {
        // Well-known JDK constants.
        AbsVal known = wellKnownStatic(owner, name);
        if (known != null) {
            return known;
        }
        // ConstantValue attribute (static final compile-time constants).
        ClassNode ownerCn = res == null ? null : res.findClass(owner);
        if (ownerCn != null) {
            for (ClassNode.FieldNode f : ownerCn.fields) {
                if (f.name.equals(name) && f.desc.equals(desc) && f.value != null) {
                    AbsVal v = AbsVal.fromValue(Value.fromConstant(f.value));
                    if (v != null && v.kind != AbsVal.TOP) {
                        return v;
                    }
                }
            }
        }
        // Values the static Interpreter resolved from <clinit>.
        if (interp != null) {
            try {
                Map<String, Value> statics = interp.statics(owner);
                Value v = statics.get(name);
                if (v != null) {
                    AbsVal a = AbsVal.fromValue(v);
                    if (a.kind != AbsVal.TOP) {
                        return a;
                    }
                }
            } catch (Throwable ignore) {
                // fall through to the typed unknown
            }
        }
        return fromDesc(desc);
    }

    private static AbsVal wellKnownStatic(String owner, String name) {
        if ("java/lang/Integer".equals(owner)) {
            if ("MAX_VALUE".equals(name)) return AbsVal.intVal(Integer.MAX_VALUE);
            if ("MIN_VALUE".equals(name)) return AbsVal.intVal(Integer.MIN_VALUE);
        } else if ("java/lang/Long".equals(owner)) {
            if ("MAX_VALUE".equals(name)) return AbsVal.longVal(Long.MAX_VALUE);
            if ("MIN_VALUE".equals(name)) return AbsVal.longVal(Long.MIN_VALUE);
        } else if ("java/lang/Character".equals(owner)) {
            if ("MAX_VALUE".equals(name)) return AbsVal.intVal(Character.MAX_VALUE);
            if ("MIN_VALUE".equals(name)) return AbsVal.intVal(Character.MIN_VALUE);
        } else if ("java/lang/Short".equals(owner)) {
            if ("MAX_VALUE".equals(name)) return AbsVal.intVal(Short.MAX_VALUE);
            if ("MIN_VALUE".equals(name)) return AbsVal.intVal(Short.MIN_VALUE);
        } else if ("java/lang/Byte".equals(owner)) {
            if ("MAX_VALUE".equals(name)) return AbsVal.intVal(Byte.MAX_VALUE);
            if ("MIN_VALUE".equals(name)) return AbsVal.intVal(Byte.MIN_VALUE);
        } else if ("java/lang/Boolean".equals(owner)) {
            if ("TRUE".equals(name) || "FALSE".equals(name)) return AbsVal.ref("java/lang/Boolean");
        }
        return null;
    }

    private AbsVal invokeValue(int opcode, String owner, String name, String desc,
                               AbsVal recv, AbsVal[] args) {
        String ret = returnDesc(desc);
        boolean isVoid = ret.equals("V");
        boolean allConst = true;
        Value[] vargs = new Value[args.length];
        for (int i = 0; i < args.length; i++) {
            Value v = args[i] == null ? null : args[i].toValue();
            if (v == null) {
                allConst = false;
                break;
            }
            vargs[i] = v;
        }
        Value vrecv = null;
        if (!allConst) {
            // fall through: typed unknown result
        } else {
            if (opcode != Opcodes.INVOKESTATIC && !name.equals("<init>")) {
                vrecv = recv == null ? null : recv.toValue();
                if (vrecv == null) {
                    allConst = false;
                }
            }
            if (allConst && interp != null) {
                Value r = interp.evaluateInvoke(opcode, owner, name, desc, vrecv, vargs);
                if (r != null) {
                    AbsVal av = AbsVal.fromValue(r);
                    if (!isVoid && av.kind != AbsVal.TOP) {
                        return av;
                    }
                }
            }
        }
        if (isVoid) {
            return null;
        }
        AbsVal typed = fromDesc(ret);
        // Preserve the declared type for String-returning calls.
        return typed;
    }

    private AbsVal invokeDynamic(AbstractInsnNode n, AbstractInsnNode.InvokeDynamicInsn id,
                                 AbsVal[] args) {
        String ret = returnDesc(id.desc);
        if (id.name.startsWith("makeConcat")) {
            boolean allConst = true;
            for (AbsVal a : args) {
                if (a == null || a.toValue() == null) {
                    allConst = false;
                    break;
                }
            }
            String recipe = null;
            if (id.name.equals("makeConcatWithConstants") && id.bsmArgs != null
                    && id.bsmArgs.length > 0 && id.bsmArgs[0] instanceof String) {
                recipe = (String) id.bsmArgs[0];
            }
            if (allConst) {
                StringBuilder sb = new StringBuilder();
                int ai = 0;
                int ci = 1;
                for (int i = 0; recipe != null && i < recipe.length(); i++) {
                    char c = recipe.charAt(i);
                    if (c == '\u0001') {
                        appendValue(sb, args[ai++]);
                    } else if (c == '\u0002') {
                        Object cst = id.bsmArgs != null && ci < id.bsmArgs.length
                                ? id.bsmArgs[ci++] : null;
                        if (cst != null) {
                            sb.append(cst);
                        }
                    } else {
                        sb.append(c);
                    }
                }
                if (recipe == null) {
                    for (AbsVal a : args) {
                        appendValue(sb, a);
                    }
                }
                return AbsVal.string(sb.toString());
            }
            return AbsVal.ref("java/lang/String");
        }
        // Bootstrap constant folding: if all args are constant and the
        // bootstrap builds a constant CallSite, fold to that constant.
        if (interp != null) {
            boolean allConst = true;
            Value[] vargs = new Value[args.length];
            for (int i = 0; i < args.length; i++) {
                Value v = args[i] == null ? null : args[i].toValue();
                if (v == null) {
                    allConst = false;
                    break;
                }
                vargs[i] = v;
            }
            if (allConst && curClass != null) {
                try {
                    Value r = interp.resolveIndy(curClass, id, vargs);
                    if (r != null) {
                        AbsVal av = AbsVal.fromValue(r);
                        if (!ret.equals("V") && av.kind != AbsVal.TOP) {
                            return av;
                        }
                    }
                } catch (Throwable ignore) {
                    // fall through to the typed unknown
                }
            }
        }
        return ret.equals("V") ? null : fromDesc(ret);
    }

    private static void appendValue(StringBuilder sb, AbsVal a) {
        if (a == null) {
            return;
        }
        if (a.refConst instanceof String) {
            sb.append((String) a.refConst);
        } else if (a.hasConst) {
            switch (a.kind) {
                case AbsVal.INT: sb.append(a.asInt()); break;
                case AbsVal.LONG: sb.append(a.asLong()); break;
                case AbsVal.FLOAT: sb.append(a.asFloat()); break;
                case AbsVal.DOUBLE: sb.append(a.asDouble()); break;
                default: sb.append('?'); break;
            }
        } else if (a.isNull) {
            sb.append("null");
        } else {
            sb.append('?');
        }
    }

    // ==================================================================
    // Descriptor helpers
    // ==================================================================

    static String returnDesc(String methodDesc) {
        return methodDesc.substring(methodDesc.indexOf(')') + 1);
    }

    /** Parameter type descriptors of a method descriptor. */
    static List<String> paramDescs(String desc) {
        List<String> out = new ArrayList<String>();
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
        return out;
    }
}
