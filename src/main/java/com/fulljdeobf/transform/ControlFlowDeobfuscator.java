package com.fulljdeobf.transform;

import com.fullasm.asm.AbstractInsnNode;
import com.fullasm.asm.InsnList;
import com.fullasm.asm.Opcodes;
import com.fullasm.classfile.ClassNode;
import com.fulljdeobf.vm.Cfg;
import com.fulljdeobf.vm.CfgInterpreter;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/**
 * Control-flow deobfuscation driven by the instruction-level abstract
 * interpreter ({@link CfgInterpreter}).
 *
 * <p>No obfuscator-specific patterns are matched: every transformation is
 * justified by the abstract analysis of what each instruction can do.
 *
 * <ul>
 *   <li><b>Opaque predicates</b> — a conditional branch whose condition is
 *       proved constant is rewritten to the one edge it can take. The
 *       operands are consumed with {@code POP}/{@code POP2} so the operand
 *       stack stays exactly as the JVM verifier expects, then a {@code GOTO}
 *       replaces an always-taken branch.</li>
 *   <li><b>Constant switches</b> — a {@code tableswitch}/{@code lookupswitch}
 *       with a provably constant selector is folded to a jump to the selected
 *       target (consuming the selector first).</li>
 *   <li><b>Jump threading</b> — branches to blocks that contain only a
 *       {@code GOTO} are retargeted to the final destination.</li>
 *   <li><b>Redundant GOTO / NOP removal</b> and <b>unreachable block
 *       elimination</b>. When blocks are removed, the original
 *       {@code StackMapTable} is kept for the surviving blocks and only the
 *       frames of removed blocks are dropped; debug and exception-table
 *       entries that reference removed labels are pruned or clamped. Frames
 *       are never recomputed because surviving frames describe a merge of the
 *       original incoming edges and the remaining subset is only more
 *       specific, hence still valid.</li>
 * </ul>
 *
 * Methods with legacy {@code jsr}/{@code ret} subroutines are skipped (the
 * analysis cannot model them soundly).
 */
public final class ControlFlowDeobfuscator {

    public static final int BRANCH_FOLDED = 0;
    public static final int SWITCH_FOLDED = 1;
    public static final int DEAD_BLOCKS = 2;
    public static final int JUMPS_THREADED = 3;
    public static final int REDUNDANT_REMOVED = 4;
    public static final int STAT_COUNT = 5;

    private static final int MAX_ROUNDS = 32;

    private ControlFlowDeobfuscator() {
    }

    /**
     * Apply to one class. Returns the number of transformations performed and
     * accumulates detailed counters into {@code stats} (may be null).
     */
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
        int total = 0;
        for (int round = 0; round < MAX_ROUNDS; round++) {
            CfgInterpreter.Analysis a = ci.analyze(cn, m);
            if (a == null || !a.valid || a.cfg == null) {
                break;
            }
            InsnList insns = m.insns;

            // ---- 1. opaque predicates and constant switches ----
            int folded = 0;
            for (Cfg.Block b : a.cfg.blocks) {
                if (!a.reachable(b)) {
                    continue;
                }
                AbstractInsnNode term = b.terminator();
                if (term == null) {
                    continue;
                }
                if (Cfg.isConditionalJump(term.opcode)) {
                    int outcome = a.branchOutcome(term);
                    if (outcome == CfgInterpreter.OUTCOME_ALWAYS) {
                        AbstractInsnNode target = ((AbstractInsnNode.JumpInsn) term).target;
                        if (target != null) {
                            AbstractInsnNode pop = new AbstractInsnNode.Insn(popForBranch(term.opcode));
                            replaceWith(insns, term,
                                    java.util.Arrays.asList(pop,
                                            new AbstractInsnNode.JumpInsn(Opcodes.GOTO, target)));
                            folded++;
                            bump(stats, BRANCH_FOLDED);
                        }
                    } else if (outcome == CfgInterpreter.OUTCOME_NEVER) {
                        AbstractInsnNode pop = new AbstractInsnNode.Insn(popForBranch(term.opcode));
                        insns.set(term, pop);
                        folded++;
                        bump(stats, BRANCH_FOLDED);
                    }
                } else if (term instanceof AbstractInsnNode.TableSwitchInsn
                        || term instanceof AbstractInsnNode.LookupSwitchInsn) {
                    Integer key = a.switchKey(term);
                    if (key != null) {
                        AbstractInsnNode target = CfgInterpreter.switchTarget(term, key.intValue());
                        if (target != null) {
                            Cfg.Block tb = a.cfg.blockOf(target);
                            Cfg.Block next = b.id + 1 < a.cfg.blocks.size()
                                    ? a.cfg.blocks.get(b.id + 1) : null;
                            AbstractInsnNode pop = new AbstractInsnNode.Insn(Opcodes.POP);
                            if (tb == next) {
                                insns.set(term, pop);
                            } else {
                                replaceWith(insns, term,
                                        java.util.Arrays.asList(pop,
                                                new AbstractInsnNode.JumpInsn(Opcodes.GOTO, target)));
                            }
                            folded++;
                            bump(stats, SWITCH_FOLDED);
                        }
                    }
                }
            }
            if (folded > 0) {
                total += folded;
                continue; // CFG changed: analyse again
            }

            int changed = 0;

            // ---- 2. jump threading ----
            int threaded = 0;
            for (Cfg.Block b : a.cfg.blocks) {
                if (!a.reachable(b)) {
                    continue;
                }
                AbstractInsnNode term = b.terminator();
                if (!(term instanceof AbstractInsnNode.JumpInsn)) {
                    continue;
                }
                int op = term.opcode;
                if (op == Opcodes.JSR || op == Opcodes.JSR_W || op == Opcodes.RET) {
                    continue;
                }
                AbstractInsnNode.JumpInsn j = (AbstractInsnNode.JumpInsn) term;
                AbstractInsnNode now = followGotos(a.cfg, j.target, term);
                if (now != null && now != j.target) {
                    j.target = now;
                    threaded++;
                    bump(stats, JUMPS_THREADED);
                }
            }
            changed += threaded;

            // ---- 3. redundant GOTO / NOP ----
            int removed = removeRedundant(m, a, stats);
            changed += removed;

            // ---- 4. unreachable block elimination ----
            int dead = eliminateDeadBlocks(m, a, stats);
            changed += dead;

            if (changed == 0) {
                break;
            }
            total += changed;
            // The original StackMapTable frames remain valid after any of the
            // above; duplicate offsets can only arise when removing the last
            // real instruction of a block, so normalise them now.
            sanitizeFrames(m);
        }
        return total;
    }

    private static int popForBranch(int op) {
        switch (op) {
            case Opcodes.IFEQ: case Opcodes.IFNE: case Opcodes.IFLT:
            case Opcodes.IFGE: case Opcodes.IFGT: case Opcodes.IFLE:
            case Opcodes.IFNULL: case Opcodes.IFNONNULL:
                return Opcodes.POP;
            case Opcodes.IF_ICMPEQ: case Opcodes.IF_ICMPNE: case Opcodes.IF_ICMPLT:
            case Opcodes.IF_ICMPGE: case Opcodes.IF_ICMPGT: case Opcodes.IF_ICMPLE:
            case Opcodes.IF_ACMPEQ: case Opcodes.IF_ACMPNE:
                return Opcodes.POP2;
            default:
                return Opcodes.POP;
        }
    }

    private static void replaceWith(InsnList insns, AbstractInsnNode old,
                                    List<AbstractInsnNode> nodes) {
        for (AbstractInsnNode n : nodes) {
            insns.insertBefore(old, n);
        }
        insns.removeIfLinked(old);
    }

    /** Follow chains of GOTO-only blocks to the final target label. */
    private static AbstractInsnNode followGotos(Cfg cfg, AbstractInsnNode start,
                                                AbstractInsnNode from) {
        AbstractInsnNode cur = start;
        Set<AbstractInsnNode> seen =
                Collections.newSetFromMap(new IdentityHashMap<AbstractInsnNode, Boolean>());
        for (int i = 0; i < 64 && cur != null; i++) {
            if (!seen.add(cur)) {
                break;
            }
            Cfg.Block tb = cfg.blockOf(cur);
            if (tb == null || tb.real.size() != 1) {
                break;
            }
            AbstractInsnNode only = tb.real.get(0);
            if (only.opcode != Opcodes.GOTO && only.opcode != Opcodes.GOTO_W) {
                break;
            }
            AbstractInsnNode next = ((AbstractInsnNode.JumpInsn) only).target;
            if (next == null || next == cur || only == from) {
                break;
            }
            cur = next;
        }
        return cur;
    }

    private static int removeRedundant(ClassNode.MethodNode m,
                                       CfgInterpreter.Analysis a, int[] stats) {
        InsnList insns = m.insns;
        List<AbstractInsnNode> nodes = insns.instructions();
        Set<AbstractInsnNode> referenced = Collections.newSetFromMap(
                new IdentityHashMap<AbstractInsnNode, Boolean>());
        for (AbstractInsnNode n : nodes) {
            if (n instanceof AbstractInsnNode.JumpInsn) {
                AbstractInsnNode t = ((AbstractInsnNode.JumpInsn) n).target;
                if (t != null) {
                    referenced.add(t);
                }
            } else if (n instanceof AbstractInsnNode.TableSwitchInsn) {
                AbstractInsnNode.TableSwitchInsn ts = (AbstractInsnNode.TableSwitchInsn) n;
                if (ts.dflt != null) {
                    referenced.add(ts.dflt);
                }
                for (AbstractInsnNode t : ts.labels) {
                    if (t != null) {
                        referenced.add(t);
                    }
                }
            } else if (n instanceof AbstractInsnNode.LookupSwitchInsn) {
                AbstractInsnNode.LookupSwitchInsn ls = (AbstractInsnNode.LookupSwitchInsn) n;
                if (ls.dflt != null) {
                    referenced.add(ls.dflt);
                }
                for (AbstractInsnNode t : ls.labels) {
                    if (t != null) {
                        referenced.add(t);
                    }
                }
            }
        }
        if (m.tryCatch != null) {
            for (Object[] tc : m.tryCatch) {
                for (int i = 0; i < 3; i++) {
                    if (tc[i] instanceof AbstractInsnNode) {
                        referenced.add((AbstractInsnNode) tc[i]);
                    }
                }
            }
        }
        int changed = 0;
        for (AbstractInsnNode n : nodes) {
            if (n.prev == null || n.next == null) {
                continue; // already removed
            }
            Cfg.Block b = a.cfg.blockOf(n);
            if (b == null || !a.reachable(b)) {
                continue;
            }
            int op = n.opcode;
            if (op == Opcodes.GOTO || op == Opcodes.GOTO_W) {
                AbstractInsnNode target = ((AbstractInsnNode.JumpInsn) n).target;
                if (target != null && fallsThroughTo(m, n, target)) {
                    if (insns.removeIfLinked(n)) {
                        changed++;
                        bump(stats, REDUNDANT_REMOVED);
                    }
                }
            } else if (op == Opcodes.NOP) {
                if (!referenced.contains(n) && insns.removeIfLinked(n)) {
                    changed++;
                    bump(stats, REDUNDANT_REMOVED);
                }
            }
        }
        return changed;
    }

    /** True when target label is reachable from n by fallthrough with no real instruction between. */
    private static boolean fallsThroughTo(ClassNode.MethodNode m,
                                          AbstractInsnNode n, AbstractInsnNode target) {
        AbstractInsnNode cur = n.next;
        AbstractInsnNode tail = m.insns.tail();
        while (cur != null && cur != tail) {
            if (cur == target) {
                return true;
            }
            if (cur.opcode >= 0) {
                return false;
            }
            cur = cur.next;
        }
        return false;
    }

    /**
     * Remove blocks that the abstract interpretation proved unreachable.
     * Returns the number of removed blocks that contained real instructions.
     */
    private static int eliminateDeadBlocks(ClassNode.MethodNode m,
                                           CfgInterpreter.Analysis a, int[] stats) {
        InsnList insns = m.insns;
        Set<AbstractInsnNode> deadLabels = Collections.newSetFromMap(
                new IdentityHashMap<AbstractInsnNode, Boolean>());
        List<Cfg.Block> dead = new ArrayList<Cfg.Block>();
        for (Cfg.Block b : a.cfg.blocks) {
            if (!a.reachable(b)) {
                dead.add(b);
                for (AbstractInsnNode.Label l : b.labels) {
                    deadLabels.add(l);
                }
            }
        }
        if (dead.isEmpty()) {
            return 0;
        }
        // Exception-table entries whose handler survives are kept; labels they
        // reference at range boundaries are retained so the protected range
        // clamps to the surviving code instead of being lost.
        Set<AbstractInsnNode> keepLabels = Collections.newSetFromMap(
                new IdentityHashMap<AbstractInsnNode, Boolean>());
        List<Object[]> survivingTry = new ArrayList<Object[]>();
        if (m.tryCatch != null) {
            for (Object[] tc : m.tryCatch) {
                AbstractInsnNode handler = (AbstractInsnNode) tc[2];
                if (handler != null && !deadLabels.contains(handler) && linked(handler)) {
                    survivingTry.add(tc);
                    if (tc[0] instanceof AbstractInsnNode.Label) {
                        keepLabels.add((AbstractInsnNode) tc[0]);
                    }
                    if (tc[1] instanceof AbstractInsnNode.Label) {
                        keepLabels.add((AbstractInsnNode) tc[1]);
                    }
                }
            }
        }
        int removedBlocks = 0;
        for (Cfg.Block b : dead) {
            if (!b.real.isEmpty()) {
                removedBlocks++;
            }
            for (AbstractInsnNode n : b.all) {
                if (n instanceof AbstractInsnNode.Label && keepLabels.contains(n)) {
                    continue;
                }
                insns.removeIfLinked(n);
            }
        }

        // ---- prune metadata that pointed at removed labels ----
        if (m.frames != null) {
            List<Object[]> keep = new ArrayList<Object[]>();
            for (Object[] fr : m.frames) {
                if (!deadLabels.contains(fr[0]) && linkedNode(fr[0])) {
                    keep.add(fr);
                }
            }
            m.frames = keep;
        }
        if (m.lineTable != null) {
            List<Object[]> keep = new ArrayList<Object[]>();
            for (Object[] lt : m.lineTable) {
                if (!deadLabels.contains(lt[0]) && linkedNode(lt[0])) {
                    keep.add(lt);
                }
            }
            m.lineTable = keep;
        }
        if (m.localVars != null) {
            List<Object[]> keep = new ArrayList<Object[]>();
            for (Object[] lv : m.localVars) {
                if (!deadLabels.contains(lv[0]) && !deadLabels.contains(lv[1])
                        && linkedNode(lv[0]) && linkedNode(lv[1])) {
                    keep.add(lv);
                }
            }
            m.localVars = keep;
        }
        if (m.localVarTypes != null) {
            List<Object[]> keep = new ArrayList<Object[]>();
            for (Object[] lv : m.localVarTypes) {
                if (!deadLabels.contains(lv[0]) && !deadLabels.contains(lv[1])
                        && linkedNode(lv[0]) && linkedNode(lv[1])) {
                    keep.add(lv);
                }
            }
            m.localVarTypes = keep;
        }
        m.tryCatch = survivingTry;

        if (removedBlocks > 0) {
            for (int i = 0; i < removedBlocks; i++) {
                bump(stats, DEAD_BLOCKS);
            }
        }
        return removedBlocks > 0 ? removedBlocks : (dead.isEmpty() ? 0 : 1);
    }

    private static boolean linked(AbstractInsnNode n) {
        return n != null && n.prev != null && n.next != null;
    }

    private static boolean linkedNode(Object o) {
        if (!(o instanceof AbstractInsnNode)) {
            return false;
        }
        AbstractInsnNode n = (AbstractInsnNode) o;
        return n instanceof AbstractInsnNode.Label ? linked(n) : true;
    }

    /**
     * Collapse frames that now sit at the same bytecode offset (possible when
     * the only real instruction of a block was removed). The later frame is
     * kept: the original verifier required the state at the earlier frame to
     * be assignable to the later frame.
     */
    private static void sanitizeFrames(ClassNode.MethodNode m) {
        if (m.frames == null || m.frames.size() < 2) {
            pruneUnlinkedFrames(m);
            return;
        }
        List<AbstractInsnNode> nodes = m.insns.instructions();
        IdentityHashMap<AbstractInsnNode, Integer> pos =
                new IdentityHashMap<AbstractInsnNode, Integer>();
        int realIndex = 0;
        // Map every label to the index of the next real instruction after it.
        List<AbstractInsnNode.Label> pending = new ArrayList<AbstractInsnNode.Label>();
        for (AbstractInsnNode n : nodes) {
            if (n instanceof AbstractInsnNode.Label) {
                pending.add((AbstractInsnNode.Label) n);
            } else if (n.opcode >= 0) {
                for (AbstractInsnNode.Label l : pending) {
                    pos.put(l, Integer.valueOf(realIndex));
                }
                pending.clear();
                realIndex++;
            }
        }
        for (AbstractInsnNode.Label l : pending) {
            pos.put(l, Integer.valueOf(realIndex));
        }
        List<Object[]> keep = new ArrayList<Object[]>();
        Integer lastPos = null;
        for (Object[] fr : m.frames) {
            Object label = fr[0];
            if (!(label instanceof AbstractInsnNode.Label) || !linked((AbstractInsnNode) label)) {
                continue;
            }
            Integer p = pos.get(label);
            if (p == null) {
                // Anchor label no longer present in the list.
                continue;
            }
            if (lastPos != null && lastPos.equals(p)) {
                // Same emitted offset: keep the later frame.
                keep.set(keep.size() - 1, fr);
            } else {
                keep.add(fr);
                lastPos = p;
            }
        }
        m.frames = keep;
    }

    private static void pruneUnlinkedFrames(ClassNode.MethodNode m) {
        if (m.frames == null) {
            return;
        }
        List<Object[]> keep = new ArrayList<Object[]>();
        for (Object[] fr : m.frames) {
            if (fr[0] instanceof AbstractInsnNode.Label
                    && linked((AbstractInsnNode) fr[0])) {
                keep.add(fr);
            }
        }
        m.frames = keep;
    }

    private static void bump(int[] stats, int idx) {
        if (stats != null && idx >= 0 && idx < stats.length) {
            stats[idx]++;
        }
    }
}
