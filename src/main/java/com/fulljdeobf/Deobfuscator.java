package com.fulljdeobf;

import com.fullasm.classfile.ClassNode;
import com.fulljdeobf.transform.ClassRestorer;
import com.fulljdeobf.transform.StringDecryptor;
import com.fulljdeobf.vm.ConstEval;
import com.fulljdeobf.vm.Interpreter;
import com.fulljdeobf.vm.Value;

import java.util.Map;

/**
 * The deobfuscation engine. Holds the whole class collection and drives the
 * transformer pipeline over it, sharing one {@link Interpreter} so static
 * fields resolved from any class's {@code <clinit>} are visible everywhere
 * (cross-class constant folding), and one {@link ConstEval} for call-site
 * argument recovery.
 */
public final class Deobfuscator {

    private final Map<String, ClassNode> classes;
    private final Interpreter interp;
    private final ConstEval eval;
    private final boolean sourcefileClasses;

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

    private final Map<String, Value> callCache = new java.util.HashMap<String, Value>();

    public Deobfuscator(Map<String, ClassNode> classes) {
        this(classes, false);
    }

    public Deobfuscator(Map<String, ClassNode> classes, boolean sourcefileClasses) {
        this.classes = classes;
        this.sourcefileClasses = sourcefileClasses;
        this.interp = new Interpreter(new Interpreter.MethodResolver() {
            public ClassNode.MethodNode resolve(String owner, String name, String desc) {
                ClassNode cn = classes.get(owner);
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
        });
        this.eval = new ConstEval(new ConstEval.Statics() {
            public Value get(String owner, String name) {
                return interp.statics(owner).get(name);
            }
        });
    }

    /** Run all transformers over every class. */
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
            int before = stringRewrites;
            stringRewrites += StringDecryptor.transform(cn, interp, eval, callCache);
            if (stringRewrites != before) {
                rewrittenClasses++;
            }
        }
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

    /** The shared interpreter (for the Native layer / future transformers). */
    public Interpreter interpreter() {
        return interp;
    }
}
