package com.fulljdeobf.dyn;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.invoke.CallSite;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.Properties;
import java.util.TreeSet;

/**
 * Reflection-based {@code invokedynamic} bootstrap capture, run as an isolated
 * subprocess on a JVM that can load the target classes.
 *
 * <p>For each recorded call site the real bootstrap is invoked with a
 * full-access {@link MethodHandles.Lookup} for the caller class, the CallSite
 * target is invoked with the recorded constant dynamic arguments, and the exact
 * runtime constant is written back. This resolves obfuscator bootstrap chains
 * that a static interpreter cannot model (reflection-based decryptors, opaque
 * class/method tables) without hardcoding any obfuscator class name.
 *
 * <p>Request format (a {@link Properties} file), per site key:
 * <ul>
 *   <li>{@code site.<key>.class} — caller class internal name</li>
 *   <li>{@code site.<key>.name} — indy name (raw string)</li>
 *   <li>{@code site.<key>.desc} — indy descriptor</li>
 *   <li>{@code site.<key>.bsm} — {@code owner.name.desc} of the bootstrap</li>
 *   <li>{@code site.<key>.argcount} — number of dynamic args</li>
 *   <li>{@code site.<key>.arg.<i>} — string form of arg i (boxed by desc)</li>
 * </ul>
 *
 * <p>Response format (a {@link Properties} file), per site key:
 * <ul>
 *   <li>{@code site.<key>.type} — S / I / J / F / D / Z / C / B / A</li>
 *   <li>{@code site.<key>.value} — string form (scalars) or {@code elemtype:count}
 *       for arrays</li>
 *   <li>{@code site.<key>.arr.<i>} — string form of array element i (arrays)</li>
 * </ul>
 */
public final class BootstrapRunner {

    private BootstrapRunner() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.err.println("usage: BootstrapRunner <jar> <request> <response>");
            System.exit(2);
        }
        File jar = new File(args[0]);
        Properties req = new Properties();
        try (InputStream in = new FileInputStream(args[1])) {
            req.load(in);
        }
        Properties resp = new Properties();
        URLClassLoader cl = new URLClassLoader(
                new URL[]{jar.toURI().toURL()}, ClassLoader.getSystemClassLoader());
        TreeSet<String> keys = new TreeSet<String>();
        for (String k : req.stringPropertyNames()) {
            if (k.startsWith("site.") && k.endsWith(".class")) {
                keys.add(k.substring(5, k.length() - 6));
            }
        }
        for (String key : keys) {
            try {
                capture(cl, req, resp, key);
            } catch (Throwable t) {
                // skip: leave the site unresolved in the response
            }
        }
        try (OutputStream os = new FileOutputStream(args[2])) {
            resp.store(os, "bootstrap captures");
        }
    }

    private static void capture(URLClassLoader cl, Properties req, Properties resp,
                                String key) throws Throwable {
        String cls = req.getProperty("site." + key + ".class");
        String name = req.getProperty("site." + key + ".name");
        String desc = req.getProperty("site." + key + ".desc");
        String bsm = req.getProperty("site." + key + ".bsm");
        System.err.println("[br] key=" + key + " cls=" + cls + " name=U+" + Integer.toHexString(name == null || name.isEmpty() ? 0 : name.charAt(0)) + " desc=" + desc + " bsm=" + bsm);
        if (cls == null || name == null || desc == null || bsm == null) {
            return;
        }
        Class<?> c = Class.forName(cls.replace('/', '.'), true, cl);

        // Locate and invoke the bootstrap method.
        int firstDot = bsm.indexOf('.');
        int secondDot = bsm.indexOf('.', firstDot + 1);
        if (firstDot < 0 || secondDot < 0) {
            return;
        }
        Class<?> bsmOwner = Class.forName(bsm.substring(0, firstDot).replace('/', '.'), true, cl);
        String bsmName = bsm.substring(firstDot + 1, secondDot);
        String bsmDesc = bsm.substring(secondDot + 1);
        Method bsmMethod = findBootstrap(bsmOwner, bsmName, bsmDesc);
        System.err.println("[br] bsmOwner=" + bsmOwner + " bsmName=" + bsmName + " found=" + (bsmMethod != null));
        if (bsmMethod == null) {
            return;
        }

        MethodHandles.Lookup lookup = fullLookup(c);
        MethodType type = MethodType.fromMethodDescriptorString(desc, cl);
        Object[] boxed = boxArgs(req, key, desc, cl);
        CallSite cs = (CallSite) bsmMethod.invoke(null, lookup, name, type);
        System.err.println("[br] got callsite target=" + cs.getTarget());
        Object result = cs.getTarget().invokeWithArguments(boxed);
        System.err.println("[br] result=" + result);
        encode(resp, key, result);
    }

    /** Find the bootstrap method by name and descriptor. */
    private static Method findBootstrap(Class<?> owner, String name, String desc) {
        String[] params = paramTypes(desc);
        Class<?>[] pt = new Class<?>[params.length];
        for (int i = 0; i < params.length; i++) {
            pt[i] = resolveType(params[i]);
        }
        System.err.println("[br-fb] params=" + params.length + " ret=" + retType(desc) + " methods=" + owner.getDeclaredMethods().length);
        for (Method m : owner.getDeclaredMethods()) {
            if (!m.getName().equals(name)) {
                continue;
            }
            if (!m.getReturnType().getName().equals(resolveType(retType(desc)).getName())) {
                System.err.println("[br-fb] skip ret " + m + " vs " + resolveType(retType(desc)));
                continue;
            }
            Class<?>[] mpt = m.getParameterTypes();
            if (mpt.length != pt.length) {
                System.err.println("[br-fb] skip argc " + m);
                continue;
            }
            boolean ok = true;
            for (int i = 0; i < mpt.length; i++) {
                if (!mpt[i].getName().equals(pt[i].getName())) {
                    System.err.println("[br-fb] skip arg " + m + " " + mpt[i] + " vs " + pt[i]);
                    ok = false;
                    break;
                }
            }
            if (ok) {
                try {
                    m.setAccessible(true);
                } catch (Throwable ignore) {
                    // accessible via the module open
                }
                return m;
            }
        }
        return null;
    }

    /** Box the dynamic arguments according to the indy descriptor param types. */
    private static Object[] boxArgs(Properties req, String key, String desc,
                                    ClassLoader cl) {
        String[] params = paramTypes(desc);
        int n = Integer.parseInt(req.getProperty("site." + key + ".argcount", "0"));
        Object[] out = new Object[params.length];
        for (int i = 0; i < params.length && i < n; i++) {
            String v = req.getProperty("site." + key + ".arg." + i);
            out[i] = box(params[i], v, cl);
        }
        return out;
    }

    private static Object box(String type, String v, ClassLoader cl) {
        if (v == null) {
            return null;
        }
        switch (type) {
            case "I": case "Z": case "C": case "B": case "S":
                return Integer.valueOf(v);
            case "J":
                return Long.valueOf(v);
            case "F":
                return Float.valueOf(v);
            case "D":
                return Double.valueOf(v);
            default:
                // Reference: the string form is the constant's toString form.
                return v;
        }
    }

    private static void encode(Properties resp, String key, Object result) {
        if (result == null) {
            resp.setProperty("site." + key + ".type", "N"); // null ref
            return;
        }
        if (result instanceof String) {
            resp.setProperty("site." + key + ".type", "S");
            resp.setProperty("site." + key + ".value", (String) result);
        } else if (result instanceof Integer) {
            resp.setProperty("site." + key + ".type", "I");
            resp.setProperty("site." + key + ".value", result.toString());
        } else if (result instanceof Long) {
            resp.setProperty("site." + key + ".type", "J");
            resp.setProperty("site." + key + ".value", result.toString());
        } else if (result instanceof Float) {
            resp.setProperty("site." + key + ".type", "F");
            resp.setProperty("site." + key + ".value", result.toString());
        } else if (result instanceof Double) {
            resp.setProperty("site." + key + ".type", "D");
            resp.setProperty("site." + key + ".value", result.toString());
        } else if (result instanceof Boolean) {
            resp.setProperty("site." + key + ".type", "Z");
            resp.setProperty("site." + key + ".value", result.toString());
        } else if (result instanceof Character) {
            resp.setProperty("site." + key + ".type", "C");
            resp.setProperty("site." + key + ".value", result.toString());
        } else if (result instanceof Byte) {
            resp.setProperty("site." + key + ".type", "B");
            resp.setProperty("site." + key + ".value", result.toString());
        } else if (result instanceof Short) {
            resp.setProperty("site." + key + ".type", "S");
            resp.setProperty("site." + key + ".value", result.toString());
        } else if (result.getClass().isArray()) {
            Class<?> comp = result.getClass().getComponentType();
            String elemType;
            if (comp == String.class) {
                elemType = "L"; // reference array of strings; decoded as Value[]
            } else if (comp == int.class) {
                elemType = "I";
            } else if (comp == long.class) {
                elemType = "J";
            } else if (comp == float.class) {
                elemType = "F";
            } else if (comp == double.class) {
                elemType = "D";
            } else if (comp == boolean.class) {
                elemType = "Z";
            } else if (comp == byte.class) {
                elemType = "B";
            } else if (comp == char.class) {
                elemType = "C";
            } else if (comp == short.class) {
                elemType = "S";
            } else {
                elemType = "L";
            }
            int len = java.lang.reflect.Array.getLength(result);
            resp.setProperty("site." + key + ".type", "A");
            resp.setProperty("site." + key + ".value", elemType + ":" + len);
            for (int i = 0; i < len; i++) {
                Object e = java.lang.reflect.Array.get(result, i);
                resp.setProperty("site." + key + ".arr." + i,
                        e == null ? "" : e.toString());
            }
        } else {
            // Unsupported object: report its class name as a marker (unfoldable).
            resp.setProperty("site." + key + ".type", "U");
            resp.setProperty("site." + key + ".value", result.getClass().getName());
        }
    }

    private static MethodHandles.Lookup fullLookup(Class<?> c) {
        // Java 9+ private Lookup(Class, Class, int) constructor via reflection,
        // so the subprocess class still compiles under --release 8 while the
        // real invocation happens on a Java 17+ JVM.
        try {
            Constructor<MethodHandles.Lookup> ctor =
                    MethodHandles.Lookup.class.getDeclaredConstructor(
                            Class.class, Class.class, int.class);
            ctor.setAccessible(true);
            return ctor.newInstance(c, null, 0x1F);
        } catch (Throwable t) {
            // Fall back to the calling context's lookup (public access only).
            return MethodHandles.lookup();
        }
    }

    static String[] paramTypes(String desc) {
        int i = desc.indexOf('(');
        int end = desc.indexOf(')', i);
        java.util.List<String> out = new java.util.ArrayList<String>();
        int j = i + 1;
        while (j < end) {
            char c = desc.charAt(j);
            if (c == 'L' || c == '[') {
                int k = c == 'L' ? desc.indexOf(';', j) : j + 1;
                while (k < end && desc.charAt(k) == '[') {
                    k++;
                }
                if (desc.charAt(k) == 'L') {
                    k = desc.indexOf(';', k);
                }
                out.add(desc.substring(j, k + 1));
                j = k + 1;
            } else {
                out.add(String.valueOf(c));
                j++;
            }
        }
        return out.toArray(new String[0]);
    }

    static String retType(String desc) {
        return desc.substring(desc.indexOf(')') + 1);
    }

    static Class<?> resolveType(String t) {
        if (t.equals("V")) {
            return void.class;
        }
        if (t.equals("I")) {
            return int.class;
        }
        if (t.equals("J")) {
            return long.class;
        }
        if (t.equals("F")) {
            return float.class;
        }
        if (t.equals("D")) {
            return double.class;
        }
        if (t.equals("Z")) {
            return boolean.class;
        }
        if (t.equals("C")) {
            return char.class;
        }
        if (t.equals("B")) {
            return byte.class;
        }
        if (t.equals("S")) {
            return short.class;
        }
        if (t.startsWith("[")) {
            // Array: resolve the element type; we only need a Class marker.
            return java.lang.reflect.Array.newInstance(Object.class, 0).getClass();
        }
        if (t.startsWith("L")) {
            t = t.substring(1);
        }
        String n = t.replace("/", ".").replace(";", "");
        if (n.startsWith("[")) {
            return java.lang.reflect.Array.newInstance(Object.class, 0).getClass();
        }
        try {
            return Class.forName(n, false, BootstrapRunner.class.getClassLoader());
        } catch (Throwable e) {
            return Object.class;
        }
    }
}
