package com.fulljdeobf;

import com.fullasm.classfile.ClassNode;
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

    /** Statistics. */
    public int stringRewrites;
    public int classCount;
    public int rewrittenClasses;
    /** Number of classes whose SourceFile attribute is present and applied. */
    public int sourceFileApplied;

    private final Map<String, Value> callCache = new java.util.HashMap<String, Value>();

    public Deobfuscator(Map<String, ClassNode> classes) {
        this.classes = classes;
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

    /** The shared interpreter (for the Native layer / future transformers). */
    public Interpreter interpreter() {
        return interp;
    }
}
