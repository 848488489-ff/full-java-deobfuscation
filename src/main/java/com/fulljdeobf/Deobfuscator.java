package com.fulljdeobf;

import com.fullasm.asm.AbstractInsnNode;
import com.fullasm.classfile.ClassNode;
import com.fulljdeobf.transform.ArithmeticSimplifier;
import com.fulljdeobf.transform.ClassRestorer;
import com.fulljdeobf.transform.ControlFlowDeobfuscator;
import com.fulljdeobf.transform.IndyFolding;
import com.fulljdeobf.transform.StringDecryptor;
import com.fulljdeobf.vm.CfgInterpreter;
import com.fulljdeobf.vm.ConstEval;
import com.fulljdeobf.vm.Interpreter;
import com.fulljdeobf.vm.Value;

import java.io.File;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * The deobfuscation engine. Holds the whole class collection and drives the
 * transformer pipeline over it, sharing one {@link Interpreter} so static
 * fields resolved from any class's {@code <clinit>} are visible everywhere
 * (cross-class constant folding), one {@link ConstEval} for call-site
 * argument recovery, and one {@link CfgInterpreter} for the instruction-level
 * CFG analysis that powers the control-flow and arithmetic transformers.
 *
 * <p>The three transformers run together until a fixed point, because each one
 * exposes new constant code to the others (e.g. folding an opaque predicate
 * makes a previously-unreachable decryptor call disappear, and folding a
 * decryptor produces constant integers that feed more branch folding).
 */
public final class Deobfuscator {

    private final Map<String, ClassNode> classes;
    private final Map<String, ClassNode> libClasses;
    private final Interpreter interp;
    private final ConstEval eval;
    private final CfgInterpreter cfgInterp;
    private final boolean sourcefileClasses;

    private boolean doStrings = true;
    private boolean doFlow = true;
    private boolean doArith = true;

    /** Statistics. */
    public int stringRewrites;
    public int classCount;
    public int rewrittenClasses;
    /** Number of classes whose SourceFile attribute is present and applied. */
    public int sourceFileApplied;
    /** Number of classes renamed from SourceFile (opt-in). */
    public int classesRenamed;
    /** Renames from SourceFile restoration (old internal → new internal). */
    public final Map<String, String> nameMap = new java.util.HashMap<String, String>();

    // Control-flow deobfuscation statistics.
    public int flowRewrites;
    public int opaqueFolded;
    public int switchFolded;
    public int deadBlocks;
    public int jumpsThreaded;
    public int redundantRemoved;

    // Arithmetic simplification statistics.
    public int arithRewrites;
    public int arithConstFolded;
    public int arithAlgebraic;

    // invokedynamic folding statistics.
    public int indyFolded;
    public int indyStrings;
    public int indyInts;
    public int indyLongs;
    public int indyArrays;
    public int bootstrapResolved;

    private final Map<String, Value> callCache = new java.util.HashMap<String, Value>();
    /** Constants captured by reflectively invoking the bootstrap (subprocess). */
    private Map<String, Value> capturedIndy = new java.util.HashMap<String, Value>();

    public Deobfuscator(Map<String, ClassNode> classes) {
        this(classes, false);
    }

    public Deobfuscator(Map<String, ClassNode> classes, boolean sourcefileClasses) {
        this(classes, null, sourcefileClasses);
    }

    /**
     * @param classes       the classes to deobfuscate and write back
     * @param libClasses    analysis-only dependencies (parent classes, library
     *                      helpers) resolved during interpretation but never
     *                      written to the output; may be {@code null}
     * @param sourcefileClasses restore class names from SourceFile (opt-in)
     */
    public Deobfuscator(Map<String, ClassNode> classes, Map<String, ClassNode> libClasses,
                        boolean sourcefileClasses) {
        this.classes = classes;
        this.libClasses = libClasses;
        this.sourcefileClasses = sourcefileClasses;
        this.interp = new Interpreter(new Interpreter.MethodResolver() {
            public ClassNode.MethodNode resolve(String owner, String name, String desc) {
                ClassNode.MethodNode m = resolveIn(classes, owner, name, desc);
                if (m != null) {
                    return m;
                }
                return resolveIn(libClasses, owner, name, desc);
            }
        });
        this.interp.setClassResolver(new Interpreter.ClassResolver() {
            public ClassNode findClass(String internalName) {
                ClassNode cn = classes.get(internalName);
                if (cn != null) {
                    return cn;
                }
                return libClasses == null ? null : libClasses.get(internalName);
            }
        });
        this.interp.setIndyResolver(new Interpreter.IndyResolver() {
            public Value resolve(ClassNode owner, AbstractInsnNode.InvokeDynamicInsn id,
                                 Value[] args) {
                // Engine-level fallback: decryptor matching + reflection capture.
                return IndyFolding.engineResolve(owner, id, args, interp, classes, capturedIndy);
            }
        });
        this.eval = new ConstEval(new ConstEval.Statics() {
            public Value get(String owner, String name) {
                return interp.statics(owner).get(name);
            }
        });
        this.cfgInterp = new CfgInterpreter(new CfgInterpreter.Resolver() {
            public ClassNode.MethodNode resolve(String owner, String name, String desc) {
                ClassNode.MethodNode m = resolveIn(classes, owner, name, desc);
                if (m != null) {
                    return m;
                }
                return resolveIn(libClasses, owner, name, desc);
            }

            public ClassNode findClass(String internalName) {
                ClassNode cn = classes.get(internalName);
                if (cn != null) {
                    return cn;
                }
                return libClasses == null ? null : libClasses.get(internalName);
            }
        }, interp);
    }

    /**
     * Select which transformers run. {@code spec} is a comma / pipe / space
     * separated list of {@code strings|flow|arith} or {@code all} (the
     * default). {@code none} disables everything.
     */
    public void configureTransforms(String spec) {
        if (spec == null || spec.isEmpty() || spec.equalsIgnoreCase("all")) {
            doStrings = true;
            doFlow = true;
            doArith = true;
            return;
        }
        if (spec.equalsIgnoreCase("none")) {
            doStrings = false;
            doFlow = false;
            doArith = false;
            return;
        }
        doStrings = false;
        doFlow = false;
        doArith = false;
        String[] parts = spec.split("[,|\\s]+");
        for (String p : parts) {
            if (p == null || p.isEmpty()) {
                continue;
            }
            if (p.equalsIgnoreCase("strings") || p.equalsIgnoreCase("string")
                    || p.equalsIgnoreCase("const")) {
                doStrings = true;
            } else if (p.equalsIgnoreCase("flow") || p.equalsIgnoreCase("controlflow")
                    || p.equalsIgnoreCase("cfg") || p.equalsIgnoreCase("control")) {
                doFlow = true;
            } else if (p.equalsIgnoreCase("arith") || p.equalsIgnoreCase("arithmetic")) {
                doArith = true;
            }
        }
    }

    private static ClassNode.MethodNode resolveIn(Map<String, ClassNode> pool,
                                                  String owner, String name, String desc) {
        if (pool == null) {
            return null;
        }
        ClassNode cn = pool.get(owner);
        if (cn == null) {
            return null;
        }
        for (ClassNode.MethodNode m : cn.methods) {
            if (m.name.equals(name) && m.desc.equals(desc)) {
                return m;
            }
        }
        return null;
    }

    /** Run all enabled transformers over every class, to a fixed point. */
    public void run() {
        classCount = classes.size();
        if (sourcefileClasses) {
            classesRenamed = ClassRestorer.restore(classes, nameMap);
        }
        for (ClassNode cn : classes.values()) {
            // SourceFile: if present, it is applied verbatim on output
            // (ClassWriter re-emits it with a remapped constant-pool index).
            if (cn.sourceFile != null) {
                sourceFileApplied++;
            }
        }
        int[] flowStats = new int[ControlFlowDeobfuscator.STAT_COUNT];
        int[] arithStats = new int[ArithmeticSimplifier.STAT_COUNT];
        int[] indyStats = new int[IndyFolding.STAT_COUNT];
        Set<String> changedClasses = new LinkedHashSet<String>();
        int strTotal = 0;
        final int MAX_ROUNDS = 8;
        for (int round = 0; round < MAX_ROUNDS; round++) {
            int roundChanges = 0;
            for (ClassNode cn : classes.values()) {
                int c = 0;
                if (doStrings) {
                    int sd = StringDecryptor.transform(cn, interp, eval, callCache);
                    strTotal += sd;
                    c += sd;
                }
                if (doFlow) {
                    c += ControlFlowDeobfuscator.transform(cn, cfgInterp, flowStats);
                }
                if (doArith) {
                    c += ArithmeticSimplifier.transform(cn, cfgInterp, arithStats);
                }
                if (c > 0) {
                    roundChanges += c;
                    changedClasses.add(cn.thisName);
                }
            }
            // invokedynamic folding exposes new constants to the others (and
            // vice versa), so run it as part of the same fixed-point loop.
            if (doStrings) {
                int indyRound = 0;
                for (ClassNode cn : classes.values()) {
                    int ic = IndyFolding.transform(cn, interp, eval, classes, capturedIndy, indyStats);
                    if (ic > 0) {
                        indyRound += ic;
                        changedClasses.add(cn.thisName);
                    }
                }
                if (indyRound > 0) {
                    roundChanges += indyRound;
                }
            }
            if (roundChanges == 0) {
                break;
            }
        }
        rewrittenClasses = changedClasses.size();
        stringRewrites = strTotal;
        // The counters above are cumulative per-round; keep a running total.
        // (flowStats / arithStats are accumulated inside the transformers.)
        flowRewrites = sum(flowStats);
        opaqueFolded = flowStats[ControlFlowDeobfuscator.BRANCH_FOLDED];
        switchFolded = flowStats[ControlFlowDeobfuscator.SWITCH_FOLDED];
        deadBlocks = flowStats[ControlFlowDeobfuscator.DEAD_BLOCKS];
        jumpsThreaded = flowStats[ControlFlowDeobfuscator.JUMPS_THREADED];
        redundantRemoved = flowStats[ControlFlowDeobfuscator.REDUNDANT_REMOVED];
        arithRewrites = sum(arithStats);
        arithConstFolded = arithStats[ArithmeticSimplifier.CONST_FOLDED];
        arithAlgebraic = arithStats[ArithmeticSimplifier.ALGEBRAIC];
        indyFolded = indyStats[IndyFolding.INDY_FOLDED];
        indyStrings = indyStats[IndyFolding.INDY_STRINGS];
        indyInts = indyStats[IndyFolding.INDY_INTS];
        indyLongs = indyStats[IndyFolding.INDY_LONGS];
        indyArrays = indyStats[IndyFolding.INDY_ARRAYS];
        bootstrapResolved = capturedIndy.size();
    }

    private static int sum(int[] a) {
        int s = 0;
        for (int v : a) {
            s += v;
        }
        return s;
    }

    /**
     * Inject dynamically-observed static field values (keyed
     * {@code <owner-internal-name>.<field>} → {@link Value}) captured by
     * {@link com.fulljdeobf.dyn.DynamicDump}. These take part in the same
     * cross-class folding as statically-resolved statics.
     */
    public void injectDynamic(Map<String, Value> dyn) {
        for (Map.Entry<String, Value> e : dyn.entrySet()) {
            int dot = e.getKey().lastIndexOf('.');
            if (dot < 0) {
                continue;
            }
            interp.injectStatic(e.getKey().substring(0, dot),
                    e.getKey().substring(dot + 1), e.getValue());
        }
    }

    /**
     * Inject constants captured by reflectively invoking the bootstrap of an
     * {@code invokedynamic} (keyed by {@link
     * com.fulljdeobf.transform.IndyFolding#siteKey}). Used by the reflection
     * capture fallback path.
     */
    public void injectCapturedIndy(Map<String, Value> captured) {
        if (captured == null) {
            return;
        }
        this.capturedIndy.putAll(captured);
    }

    /**
     * Run the reflection-capture fallback for every {@code invokedynamic} whose
     * dynamic arguments are all constant, and inject the exact runtime
     * constants. Best-effort: any failure leaves {@code capturedIndy} as-is.
     * Call before {@link #run()}.
     */
    public void captureIndy(File jar, long timeoutMs) {
        if (jar == null || !jar.exists()) {
            return;
        }
        try {
            java.util.List<com.fulljdeobf.dyn.BootstrapDump.Site> sites =
                    com.fulljdeobf.transform.IndyFolding.collectSites(classes, eval);
                        Map<String, Value> cap =
                    com.fulljdeobf.dyn.BootstrapDump.capture(jar, sites, timeoutMs);
                        injectCapturedIndy(cap);
        } catch (Throwable t) {
            t.printStackTrace();
            // best-effort: never abort the pipeline
        }
    }

    /** The shared interpreter (for the Native layer / future transformers). */
    public Interpreter interpreter() {
        return interp;
    }

    /** Number of indy constants resolved by the reflection-capture fallback. */
    public int capturedIndyCount() {
        return capturedIndy.size();
    }
}
