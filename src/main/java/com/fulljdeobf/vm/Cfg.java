package com.fulljdeobf.vm;

import com.fullasm.asm.AbstractInsnNode;
import com.fullasm.asm.InsnList;
import com.fullasm.asm.Opcodes;
import com.fullasm.classfile.ClassNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Basic-block control-flow graph of a method's {@link InsnList}.
 *
 * <p>Every {@code Label} is a block boundary (labels are the anchors for
 * StackMapTable frames, line numbers, local-variable ranges and try/catch
 * ranges), as is every jump/switch target, the instruction after a control
 * transfer, the first instruction and every exception-handler entry. Blocks are
 * kept in instruction order. Exception edges (protected instruction -> handler)
 * are included so reachability and dataflow are conservative around
 * try/catch.
 */
public final class Cfg {

    /** One straight-line basic block. */
    public static final class Block {
        public final int id;
        /** All nodes belonging to this block, in order (pseudo nodes included). */
        public final List<AbstractInsnNode> all = new ArrayList<AbstractInsnNode>();
        /** Real instructions (opcode >= 0) in this block, in order. */
        public final List<AbstractInsnNode> real = new ArrayList<AbstractInsnNode>();
        /** Leading labels of this block (in order). */
        public final List<AbstractInsnNode.Label> labels =
                new ArrayList<AbstractInsnNode.Label>();
        public final List<Block> succs = new ArrayList<Block>();
        public final List<Block> preds = new ArrayList<Block>();
        public boolean isHandler;
        public boolean reachable;

        Block(int id) {
            this.id = id;
        }

        public AbstractInsnNode terminator() {
            return real.isEmpty() ? null : real.get(real.size() - 1);
        }

        public AbstractInsnNode firstReal() {
            return real.isEmpty() ? null : real.get(0);
        }

        public boolean isEmpty() {
            return real.isEmpty();
        }
    }

    public final List<Block> blocks = new ArrayList<Block>();
    private final Map<AbstractInsnNode, Block> nodeBlock =
            new IdentityHashMap<AbstractInsnNode, Block>();
    private final Map<AbstractInsnNode, Integer> nodeIndex =
            new IdentityHashMap<AbstractInsnNode, Integer>();
    /** True if the method uses legacy jsr/ret subroutines. */
    public boolean hasLegacySubroutine;
    /** First block (method entry). */
    public Block entry;

    private Cfg() {
    }

    /** Block containing a real instruction, or null. */
    public Block blockOf(AbstractInsnNode realInsn) {
        return nodeBlock.get(realInsn);
    }

    /** Position of a node in the underlying instruction list. */
    public int indexOf(AbstractInsnNode node) {
        Integer i = nodeIndex.get(node);
        return i == null ? -1 : i.intValue();
    }

    // ------------------------------------------------------------------

    /** Build the CFG for a method body. Returns null when the body is empty. */
    public static Cfg build(ClassNode.MethodNode m) {
        if (m == null || m.insns == null) {
            return null;
        }
        List<AbstractInsnNode> nodes = m.insns.instructions();
        if (nodes.isEmpty()) {
            return null;
        }
        Cfg cfg = new Cfg();
        for (int i = 0; i < nodes.size(); i++) {
            cfg.nodeIndex.put(nodes.get(i), Integer.valueOf(i));
        }

        // ---- 1. leaders ----
        Set<AbstractInsnNode> leaders =
                java.util.Collections.newSetFromMap(
                        new IdentityHashMap<AbstractInsnNode, Boolean>());
        leaders.add(nodes.get(0));
        for (AbstractInsnNode n : nodes) {
            if (n instanceof AbstractInsnNode.Label) {
                leaders.add(n);
            }
        }
        for (AbstractInsnNode n : nodes) {
            int op = n.opcode;
            if (n instanceof AbstractInsnNode.JumpInsn) {
                AbstractInsnNode.JumpInsn j = (AbstractInsnNode.JumpInsn) n;
                if (j.target != null) {
                    leaders.add(j.target);
                }
                if (op == Opcodes.JSR || op == Opcodes.JSR_W) {
                    cfg.hasLegacySubroutine = true;
                }
                if (op == Opcodes.RET) {
                    cfg.hasLegacySubroutine = true;
                }
                addFallLeader(leaders, n);
            } else if (n instanceof AbstractInsnNode.TableSwitchInsn) {
                AbstractInsnNode.TableSwitchInsn ts = (AbstractInsnNode.TableSwitchInsn) n;
                if (ts.dflt != null) {
                    leaders.add(ts.dflt);
                }
                for (AbstractInsnNode t : ts.labels) {
                    if (t != null) {
                        leaders.add(t);
                    }
                }
                addFallLeader(leaders, n);
            } else if (n instanceof AbstractInsnNode.LookupSwitchInsn) {
                AbstractInsnNode.LookupSwitchInsn ls = (AbstractInsnNode.LookupSwitchInsn) n;
                if (ls.dflt != null) {
                    leaders.add(ls.dflt);
                }
                for (AbstractInsnNode t : ls.labels) {
                    if (t != null) {
                        leaders.add(t);
                    }
                }
                addFallLeader(leaders, n);
            } else if (isReturnOrThrow(op)) {
                addFallLeader(leaders, n);
            }
        }
        if (m.tryCatch != null) {
            for (Object[] tc : m.tryCatch) {
                if (tc[0] != null) {
                    leaders.add((AbstractInsnNode) tc[0]);
                }
                if (tc[1] != null) {
                    leaders.add((AbstractInsnNode) tc[1]);
                }
                if (tc[2] != null) {
                    leaders.add((AbstractInsnNode) tc[2]);
                }
            }
        }

        // ---- 2. partition into blocks ----
        Block cur = null;
        for (AbstractInsnNode n : nodes) {
            if (cur == null || leaders.contains(n)) {
                cur = new Block(cfg.blocks.size());
                cfg.blocks.add(cur);
            }
            cur.all.add(n);
            cfg.nodeBlock.put(n, cur);
            if (n instanceof AbstractInsnNode.Label) {
                cur.labels.add((AbstractInsnNode.Label) n);
            }
            if (n.opcode >= 0) {
                cur.real.add(n);
            }
        }
        cfg.entry = cfg.blocks.isEmpty() ? null : cfg.blocks.get(0);

        // ---- 3. normal edges ----
        for (int bi = 0; bi < cfg.blocks.size(); bi++) {
            Block b = cfg.blocks.get(bi);
            Block next = bi + 1 < cfg.blocks.size() ? cfg.blocks.get(bi + 1) : null;
            AbstractInsnNode term = b.terminator();
            if (term == null) {
                // Pseudo-only block (e.g. trailing label): fall through.
                if (next != null) {
                    cfg.addEdge(b, next);
                }
                continue;
            }
            int op = term.opcode;
            if (op == Opcodes.GOTO || op == Opcodes.GOTO_W) {
                addTarget(cfg, b, ((AbstractInsnNode.JumpInsn) term).target);
            } else if (op == Opcodes.JSR || op == Opcodes.JSR_W) {
                addTarget(cfg, b, ((AbstractInsnNode.JumpInsn) term).target);
                if (next != null) {
                    cfg.addEdge(b, next);
                }
            } else if (op == Opcodes.RET) {
                // Legacy ret: conservatively no edge (handled by skipping CFG
                // transforms on jsr/ret methods).
            } else if (isConditionalJump(op)) {
                addTarget(cfg, b, ((AbstractInsnNode.JumpInsn) term).target);
                if (next != null) {
                    cfg.addEdge(b, next);
                }
            } else if (term instanceof AbstractInsnNode.TableSwitchInsn) {
                AbstractInsnNode.TableSwitchInsn ts = (AbstractInsnNode.TableSwitchInsn) term;
                addTarget(cfg, b, ts.dflt);
                for (AbstractInsnNode t : ts.labels) {
                    addTarget(cfg, b, t);
                }
            } else if (term instanceof AbstractInsnNode.LookupSwitchInsn) {
                AbstractInsnNode.LookupSwitchInsn ls = (AbstractInsnNode.LookupSwitchInsn) term;
                addTarget(cfg, b, ls.dflt);
                for (AbstractInsnNode t : ls.labels) {
                    addTarget(cfg, b, t);
                }
            } else if (isReturnOrThrow(op)) {
                // no successors
            } else {
                if (next != null) {
                    cfg.addEdge(b, next);
                }
            }
        }

        // ---- 4. exception edges ----
        if (m.tryCatch != null) {
            for (Object[] tc : m.tryCatch) {
                AbstractInsnNode start = (AbstractInsnNode) tc[0];
                AbstractInsnNode end = (AbstractInsnNode) tc[1];
                AbstractInsnNode handler = (AbstractInsnNode) tc[2];
                Block hb = cfg.nodeBlock.get(handler);
                if (hb == null || start == null || end == null) {
                    continue;
                }
                hb.isHandler = true;
                int si = cfg.indexOf(start);
                int ei = cfg.indexOf(end);
                if (si < 0) {
                    continue;
                }
                if (ei < 0) {
                    ei = nodes.size();
                }
                for (Block b : cfg.blocks) {
                    if (b == hb || b.real.isEmpty()) {
                        continue;
                    }
                    int first = cfg.indexOf(b.firstReal());
                    int last = cfg.indexOf(b.terminator());
                    if (first >= si && last < ei) {
                        cfg.addEdge(b, hb);
                    }
                }
            }
        }

        return cfg;
    }

    private static void addFallLeader(Set<AbstractInsnNode> leaders, AbstractInsnNode n) {
        if (n.next != null) {
            leaders.add(n.next);
        }
    }

    private static boolean isReturnOrThrow(int op) {
        return op == Opcodes.IRETURN || op == Opcodes.LRETURN || op == Opcodes.FRETURN
                || op == Opcodes.DRETURN || op == Opcodes.ARETURN || op == Opcodes.RETURN
                || op == Opcodes.ATHROW;
    }

    public static boolean isConditionalJump(int op) {
        return (op >= Opcodes.IFEQ && op <= Opcodes.IFLE)
                || (op >= Opcodes.IF_ICMPEQ && op <= Opcodes.IF_ACMPNE)
                || op == Opcodes.IFNULL || op == Opcodes.IFNONNULL;
    }

    private static void addTarget(Cfg cfg, Block from, AbstractInsnNode target) {
        if (target == null) {
            return;
        }
        Block tb = cfg.nodeBlock.get(target);
        if (tb != null) {
            cfg.addEdge(from, tb);
        }
    }

    private void addEdge(Block from, Block to) {
        if (from == null || to == null) {
            return;
        }
        if (!from.succs.contains(to)) {
            from.succs.add(to);
        }
        if (!to.preds.contains(from)) {
            to.preds.add(from);
        }
    }

    // ------------------------------------------------------------------

    /** Compute reachability from the entry block over the CFG. */
    public void computeReachable() {
        for (Block b : blocks) {
            b.reachable = false;
        }
        if (entry == null) {
            return;
        }
        java.util.ArrayDeque<Block> work = new java.util.ArrayDeque<Block>();
        entry.reachable = true;
        work.add(entry);
        while (!work.isEmpty()) {
            Block b = work.poll();
            for (Block s : b.succs) {
                if (!s.reachable) {
                    s.reachable = true;
                    work.add(s);
                }
            }
        }
    }

    /** All labels referenced by jump/switch instructions or exception tables. */
    public Set<AbstractInsnNode> referencedTargets(ClassNode.MethodNode m) {
        Set<AbstractInsnNode> out =
                java.util.Collections.newSetFromMap(
                        new IdentityHashMap<AbstractInsnNode, Boolean>());
        for (AbstractInsnNode n = m.insns.first(); n != null && n != m.insns.tail();
             n = n.next) {
            if (n instanceof AbstractInsnNode.JumpInsn) {
                if (((AbstractInsnNode.JumpInsn) n).target != null) {
                    out.add(((AbstractInsnNode.JumpInsn) n).target);
                }
            } else if (n instanceof AbstractInsnNode.TableSwitchInsn) {
                AbstractInsnNode.TableSwitchInsn ts = (AbstractInsnNode.TableSwitchInsn) n;
                out.add(ts.dflt);
                out.addAll(ts.labels);
            } else if (n instanceof AbstractInsnNode.LookupSwitchInsn) {
                AbstractInsnNode.LookupSwitchInsn ls = (AbstractInsnNode.LookupSwitchInsn) n;
                out.add(ls.dflt);
                out.addAll(ls.labels);
            }
        }
        if (m.tryCatch != null) {
            for (Object[] tc : m.tryCatch) {
                out.add((AbstractInsnNode) tc[0]);
                out.add((AbstractInsnNode) tc[1]);
                out.add((AbstractInsnNode) tc[2]);
            }
        }
        return out;
    }

    /** All nodes in instruction order (convenience for callers). */
    public List<AbstractInsnNode> allNodes(InsnList list) {
        return list.instructions();
    }
}
