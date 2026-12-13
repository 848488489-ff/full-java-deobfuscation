package com.fulljdeobf.transform;

import com.fullasm.asm.AbstractInsnNode;
import com.fullasm.classfile.ClassNode;
import com.fullasm.classfile.ClassParser;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Class-name restoration driven by the {@code SourceFile} attribute, plus
 * detection of heavy *name* obfuscation.
 *
 * <p>Heavy name obfuscators (Zelix "1il" family, and similar) replace class,
 * method and field identifiers with strings built from the visually
 * confusable characters {@code 1} (digit one), {@code i} (lowercase i) and
 * {@code l} (lowercase L), so a name like {@code 1il1il1lillli1} is
 * unreadable by a human. The {@code SourceFile} attribute, however, often
 * still carries the original source name (e.g. {@code Main.java}); when the
 * class name is such a confused (or trivially short) identifier and the
 * source file is a readable name, the class is renamed back to it, with every
 * cross-class reference updated (this/super/interfaces, field &amp; method
 * descriptors, instruction owners/types, exception tables, annotations,
 * nest/inner/permitted/enclosing, record components, signatures).
 *
 * <p>This is <b>opt-in</b>: callers decide whether to enable it
 * (e.g. {@code --sourcefile-classes}). It never runs implicitly.
 */
public final class ClassRestorer {

    /** Visual-confusion charset used by heavy name obfuscators. */
    private static final String CONFUSED = "1il0oOI";

    private ClassRestorer() {
    }

    /**
     * Is an identifier a heavy obfuscation name — i.e. mostly built from the
     * visually confusable chars {@code 1/i/l/0/o/O/I}? This is the tell-tale
     * of ZKM-style name obfuscation ({@code 1il1il1lillli1} &amp; friends).
     */
    public static boolean isConfusedName(String s) {
        if (s == null || s.length() < 4) {
            return false;
        }
        int hits = 0;
        for (int i = 0; i < s.length(); i++) {
            if (CONFUSED.indexOf(s.charAt(i)) >= 0) {
                hits++;
            }
        }
        return hits * 10 >= s.length() * 6; // >= 60% confusable chars
    }

    /**
     * Restore class names from {@code SourceFile} attributes, updating every
     * cross-class reference and the map keys. Returns the number of classes
     * renamed. No-op when no restoration is possible.
     *
     * @param map receives every rename (old internal name → new internal name)
     */
    public static int restore(Map<String, ClassNode> classes, Map<String, String> map) {
        // ---- 1. build the rename map ----
        for (ClassNode cn : classes.values()) {
            String base = sourceFileBase(cn.sourceFile);
            if (base == null) {
                continue;
            }
            String simple = simpleName(cn.thisName);
            if (simple.equals(base)) {
                continue; // source matches the current name
            }
            String parent = parent(cn.thisName);
            String newName = parent.isEmpty() ? base : parent + "/" + base;
            if (map.containsKey(cn.thisName) || classes.containsKey(newName)) {
                continue; // already mapped or target occupied
            }
            // Only restore when the current name is clearly obfuscated
            // (confused charset or a trivially short identifier) and the
            // source name is a readable, longer one.
            boolean obfuscated = isConfusedName(simple) || simple.length() <= 2;
            boolean readable = !isConfusedName(base) && base.length() > simple.length();
            if (obfuscated && readable) {
                map.put(cn.thisName, newName);
            }
        }
        if (map.isEmpty()) {
            return 0;
        }
        // ---- 2. rewrite every class's references ----
        for (ClassNode cn : classes.values()) {
            apply(cn, map);
        }
        // ---- 3. update map keys to the new internal names ----
        for (String key : new ArrayList<String>(classes.keySet())) {
            ClassNode cn = classes.get(key);
            if (!key.equals(cn.thisName)) {
                classes.remove(key);
                classes.put(cn.thisName, cn);
            }
        }
        return map.size();
    }

    // ------------------------------------------------------------------
    // reference rewriting
    // ------------------------------------------------------------------

    private static void apply(ClassNode cn, Map<String, String> map) {
        cn.thisName = mapGet(map, cn.thisName);
        if (cn.superName != null) {
            cn.superName = mapGet(map, cn.superName);
        }
        for (int i = 0; i < cn.interfaces.size(); i++) {
            cn.interfaces.set(i, mapGet(map, cn.interfaces.get(i)));
        }
        cn.signature = mapType(cn.signature, map);
        if (cn.innerClasses != null) {
            for (Object[] ic : cn.innerClasses) {
                ic[0] = mapGet(map, (String) ic[0]);
                if (ic[1] != null) {
                    ic[1] = mapGet(map, (String) ic[1]);
                }
            }
        }
        if (cn.nestHost != null) {
            cn.nestHost = mapGet(map, cn.nestHost);
        }
        if (cn.nestMembers != null) {
            for (int i = 0; i < cn.nestMembers.size(); i++) {
                cn.nestMembers.set(i, mapGet(map, cn.nestMembers.get(i)));
            }
        }
        if (cn.permittedSubclasses != null) {
            for (int i = 0; i < cn.permittedSubclasses.size(); i++) {
                cn.permittedSubclasses.set(i, mapGet(map, cn.permittedSubclasses.get(i)));
            }
        }
        if (cn.enclosingMethod != null) {
            cn.enclosingMethod[0] = mapGet(map, (String) cn.enclosingMethod[0]);
        }
        if (cn.moduleMainClass != null) {
            cn.moduleMainClass = mapGet(map, cn.moduleMainClass);
        }
        if (cn.recordComponents != null) {
            for (Object[] rc : cn.recordComponents) {
                rc[1] = mapType((String) rc[1], map);
                if (rc.length > 3 && rc[3] != null) {
                    rc[3] = mapType((String) rc[3], map);
                }
            }
        }
        if (cn.visibleAnnotations != null) {
            for (ClassNode.AnnotationNode an : cn.visibleAnnotations) {
                mapAnnotation(an, map);
            }
        }
        if (cn.invisibleAnnotations != null) {
            for (ClassNode.AnnotationNode an : cn.invisibleAnnotations) {
                mapAnnotation(an, map);
            }
        }
        for (ClassNode.FieldNode f : cn.fields) {
            f.desc = mapType(f.desc, map);
            f.signature = mapType(f.signature, map);
            if (f.visibleAnnotations != null) {
                for (ClassNode.AnnotationNode an : f.visibleAnnotations) {
                    mapAnnotation(an, map);
                }
            }
            if (f.invisibleAnnotations != null) {
                for (ClassNode.AnnotationNode an : f.invisibleAnnotations) {
                    mapAnnotation(an, map);
                }
            }
        }
        for (ClassNode.MethodNode m : cn.methods) {
            m.desc = mapType(m.desc, map);
            m.signature = mapType(m.signature, map);
            if (m.exceptions != null) {
                for (int i = 0; i < m.exceptions.size(); i++) {
                    m.exceptions.set(i, mapGet(map, m.exceptions.get(i)));
                }
            }
            if (m.visibleAnnotations != null) {
                for (ClassNode.AnnotationNode an : m.visibleAnnotations) {
                    mapAnnotation(an, map);
                }
            }
            if (m.invisibleAnnotations != null) {
                for (ClassNode.AnnotationNode an : m.invisibleAnnotations) {
                    mapAnnotation(an, map);
                }
            }
            mapParamAnnotations(m.visibleParamAnnotations, map);
            mapParamAnnotations(m.invisibleParamAnnotations, map);
            if (m.localVars != null) {
                for (Object[] lv : m.localVars) {
                    if (lv.length > 3 && lv[3] != null) {
                        lv[3] = mapType((String) lv[3], map);
                    }
                }
            }
            if (m.localVarTypes != null) {
                for (Object[] lv : m.localVarTypes) {
                    if (lv.length > 3 && lv[3] != null) {
                        lv[3] = mapType((String) lv[3], map);
                    }
                }
            }
            if (m.frames != null) {
                for (Object[] fr : m.frames) {
                    mapFrameTypes(fr, map);
                }
            }
            if (m.insns != null) {
                for (AbstractInsnNode n : m.insns.instructions()) {
                    mapInsn(n, map);
                }
            }
            if (m.tryCatch != null) {
                for (Object[] tc : m.tryCatch) {
                    if (tc[3] != null) {
                        tc[3] = mapGet(map, (String) tc[3]);
                    }
                }
            }
        }
    }

    private static void mapFrameTypes(Object[] fr, Map<String, String> map) {
        for (int i = 1; i < fr.length; i++) {
            Object o = fr[i];
            if (o instanceof List) {
                List<?> l = (List<?>) o;
                for (int j = 0; j < l.size(); j++) {
                    Object e = l.get(j);
                    if (e instanceof String) {
                        String m = mapType((String) e, map);
                        if (m != e) {
                            ((List) l).set(j, m);
                        }
                    }
                }
            }
        }
    }

    private static void mapParamAnnotations(List<List<ClassNode.AnnotationNode>> list, Map<String, String> map) {        if (list == null) {
            return;
        }
        for (List<ClassNode.AnnotationNode> inner : list) {
            for (ClassNode.AnnotationNode an : inner) {
                mapAnnotation(an, map);
            }
        }
    }

    private static void mapInsn(AbstractInsnNode n, Map<String, String> map) {
        if (n instanceof AbstractInsnNode.TypeInsn) {
            ((AbstractInsnNode.TypeInsn) n).desc = mapGet(map, ((AbstractInsnNode.TypeInsn) n).desc);
        } else if (n instanceof AbstractInsnNode.FieldInsn) {
            AbstractInsnNode.FieldInsn f = (AbstractInsnNode.FieldInsn) n;
            f.owner = mapGet(map, f.owner);
            f.desc = mapType(f.desc, map);
        } else if (n instanceof AbstractInsnNode.MethodInsn) {
            AbstractInsnNode.MethodInsn m = (AbstractInsnNode.MethodInsn) n;
            m.owner = mapGet(map, m.owner);
            m.desc = mapType(m.desc, map);
        } else if (n instanceof AbstractInsnNode.InvokeDynamicInsn) {
            AbstractInsnNode.InvokeDynamicInsn d = (AbstractInsnNode.InvokeDynamicInsn) n;
            d.desc = mapType(d.desc, map);
        } else if (n instanceof AbstractInsnNode.MultiANewArrayInsn) {
            ((AbstractInsnNode.MultiANewArrayInsn) n).desc = mapType(
                    ((AbstractInsnNode.MultiANewArrayInsn) n).desc, map);
        } else if (n instanceof AbstractInsnNode.LdcInsn) {
            Object c = ((AbstractInsnNode.LdcInsn) n).cst;
            if (c instanceof ClassParser.ClassValue) {
                ((AbstractInsnNode.LdcInsn) n).cst = new ClassParser.ClassValue(
                        mapGet(map, ((ClassParser.ClassValue) c).name));
            } else if (c instanceof ClassParser.MethodTypeValue) {
                ((AbstractInsnNode.LdcInsn) n).cst = new ClassParser.MethodTypeValue(
                        mapType(((ClassParser.MethodTypeValue) c).desc, map));
            } else if (c instanceof ClassParser.HandleValue) {
                ClassParser.HandleValue h = (ClassParser.HandleValue) c;
                ((AbstractInsnNode.LdcInsn) n).cst = new ClassParser.HandleValue(h.kind,
                        mapGet(map, h.owner), h.name, mapType(h.desc, map));
            }
        }
    }

    private static void mapAnnotation(ClassNode.AnnotationNode an, Map<String, String> map) {
        if (an == null) {
            return;
        }
        an.desc = mapType(an.desc, map);
        if (an.values == null) {
            return;
        }
        for (Object[] v : an.values) {
            mapValue(v[1], map);
        }
    }

    private static void mapValue(Object v, Map<String, String> map) {
        if (v instanceof String) {
            // enum descriptor "Lx;", class descriptor "Lx;" — remap if it is a type
            String s = (String) v;
            if (s.startsWith("L") || s.startsWith("[")) {
                v = mapType(s, map);
            }
        } else if (v instanceof Object[]) {
            for (Object o : (Object[]) v) {
                mapValue(o, map);
            }
        } else if (v instanceof ClassNode.AnnotationNode) {
            mapAnnotation((ClassNode.AnnotationNode) v, map);
        }
    }

    // ------------------------------------------------------------------
    // descriptor / signature type mapping
    // ------------------------------------------------------------------

    /**
     * Rewrite every internal class name inside a type descriptor or generic
     * signature ({@code Lxxx;}, arrays, generics, method descriptors).
     */
    private static String mapType(String s, Map<String, String> map) {
        if (s == null || s.indexOf('L') < 0) {
            return s;
        }
        StringBuilder out = new StringBuilder(s.length());
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == 'L') {
                int j = i + 1;
                int k = j;
                while (k < s.length()) {
                    char d = s.charAt(k);
                    if (d == ';' || d == '<' || d == ':') {
                        break;
                    }
                    k++;
                }
                String in = s.substring(j, k);
                out.append('L').append(mapGet(map, in));
                i = k; // keep ';' '<' or ':' for the next iteration
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    private static String mapGet(Map<String, String> map, String name) {
        if (name == null) {
            return null;
        }
        String n = map.get(name);
        return n != null ? n : name;
    }

    // ------------------------------------------------------------------

    /**
     * Rewrite class-name attributes of a manifest ({@code Main-Class},
     * {@code Rsrc-Main-Class}, {@code Premain-Class}, {@code Agent-Class},
     * {@code Launcher-Agent-Class}) through the rename map. Returns the new
     * manifest bytes, or {@code null} when nothing changed.
     */
    public static byte[] rewriteManifest(byte[] manifest, Map<String, String> map) {
        if (manifest == null || map == null || map.isEmpty()) {
            return null;
        }
        java.util.jar.Manifest mf;
        try {
            mf = new java.util.jar.Manifest(new java.io.ByteArrayInputStream(manifest));
        } catch (java.io.IOException e) {
            return null;
        }
        boolean changed = false;
        String[] keys = new String[]{
                "Main-Class", "Rsrc-Main-Class", "Premain-Class",
                "Agent-Class", "Launcher-Agent-Class"};
        for (String k : keys) {
            String v = mf.getMainAttributes().getValue(k);
            if (v == null) {
                continue;
            }
            String nv = mapDotName(v, map);
            if (nv != null && !nv.equals(v)) {
                mf.getMainAttributes().putValue(k, nv);
                changed = true;
            }
        }
        if (!changed) {
            return null;
        }
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        try {
            mf.write(out);
        } catch (java.io.IOException e) {
            return null;
        }
        return out.toByteArray();
    }

    private static String mapDotName(String dotName, Map<String, String> map) {
        // "a.b.C" -> "a/b/C" (internal) -> mapped internal -> "a.b.C".
        String internal = dotName.replace('.', '/');
        String mapped = mapGet(map, internal);
        if (mapped == null || mapped.equals(internal)) {
            return null;
        }
        return mapped.replace('/', '.');
    }

    private static String simpleName(String internal) {
        int i = internal.lastIndexOf('/');
        return i < 0 ? internal : internal.substring(i + 1);
    }

    private static String parent(String internal) {
        int i = internal.lastIndexOf('/');
        return i < 0 ? "" : internal.substring(0, i);
    }

    /** The readable base name of a SourceFile value, or null. */
    private static String sourceFileBase(String sourceFile) {
        if (sourceFile == null || !sourceFile.endsWith(".java")) {
            return null;
        }
        String base = sourceFile.substring(0, sourceFile.length() - 5);
        return base.isEmpty() ? null : base;
    }
}
