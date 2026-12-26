package com.fulljdeobf.dyn;

import com.fulljdeobf.vm.Interpreter;
import com.fulljdeobf.vm.Value;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * Parent side of {@link BootstrapRunner}: collects {@link Site}s (an
 * {@code invokedynamic} with constant dynamic arguments), runs the capture
 * subprocess on a JVM that can load the target classes, and reads back the
 * exact runtime constants keyed by {@link
 * com.fulljdeobf.transform.IndyFolding#siteKey}.
 *
 * <p>This executes the target's bootstrap and CallSite target on a real JVM,
 * so it is best-effort by design: any failure (no suitable JVM, subprocess
 * timeout, class init error) yields an empty map rather than aborting the
 * static pipeline.
 */
public final class BootstrapDump {

    private BootstrapDump() {
    }

    /** One candidate call site (all dynamic args constant). */
    public static final class Site {
        public final String key;
        public final String className;   // internal name, e.g. "y"
        public final String name;        // raw indy name
        public final String desc;        // indy descriptor
        public final String bsm;         // "owner.name.desc"
        public final Value[] args;       // constant dynamic arguments

        public Site(String key, String className, String name, String desc,
                    String bsm, Value[] args) {
            this.key = key;
            this.className = className;
            this.name = name;
            this.desc = desc;
            this.bsm = bsm;
            this.args = args;
        }
    }

    /**
     * Run the bootstrap capture for {@code sites}. Returns a map of site key →
     * captured {@link Value}; never throws, empty on any failure.
     */
    public static Map<String, Value> capture(File jar, List<Site> sites, long timeoutMs) {
        Map<String, Value> out = new HashMap<String, Value>();
        if (jar == null || sites == null || sites.isEmpty()) {
            return out;
        }
        File req = null;
        File resp = null;
        try {
            req = File.createTempFile("bscap", ".properties");
            resp = File.createTempFile("bscap", ".properties");
            req.deleteOnExit();
            resp.deleteOnExit();
            writeRequest(req, sites);

            String jvm = findJvm();
            System.err.println("[bscap] jvm=" + jvm);
            if (jvm == null) {
                return out;
            }
            ProcessBuilder pb = new ProcessBuilder(
                    jvm,
                    "--add-opens", "java.base/java.lang.invoke=ALL-UNNAMED",
                    "-cp", System.getProperty("java.class.path")
                            + File.pathSeparator + jar.getAbsolutePath(),
                    "com.fulljdeobf.dyn.BootstrapRunner",
                    jar.getAbsolutePath(),
                    req.getAbsolutePath(),
                    resp.getAbsolutePath());
            pb.redirectErrorStream(true);
            Process proc = pb.start();
            boolean done = proc.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
            if (!done) {
                proc.destroyForcibly();
                System.err.println("[bscap] timeout");
                return out;
            }
            System.err.println("[bscap] exit=" + proc.exitValue());
            java.io.BufferedReader br = new java.io.BufferedReader(
                    new java.io.InputStreamReader(proc.getInputStream()));
            String line;
            while ((line = br.readLine()) != null) {
                System.err.println("[bscap-out] " + line);
            }
            Properties p = new Properties();
            try (InputStream in = new FileInputStream(resp)) {
                p.load(in);
            }
            for (Site s : sites) {
                Value v = toValue(p, s.key);
                if (v != null) {
                    out.put(s.key, v);
                }
            }
        } catch (Throwable t) {
            // subprocess failed — return what we have (empty)
        } finally {
            if (req != null) {
                req.delete();
            }
            if (resp != null) {
                resp.delete();
            }
        }
        return out;
    }

    private static void writeRequest(File req, List<Site> sites) throws Exception {
        Properties p = new Properties();
        for (Site s : sites) {
            String pre = "site." + s.key + ".";
            p.setProperty(pre + "class", s.className);
            p.setProperty(pre + "name", s.name);
            p.setProperty(pre + "desc", s.desc);
            p.setProperty(pre + "bsm", s.bsm);
            p.setProperty(pre + "argcount", String.valueOf(s.args == null ? 0 : s.args.length));
            if (s.args != null) {
                for (int i = 0; i < s.args.length; i++) {
                    Value a = s.args[i];
                    p.setProperty(pre + "arg." + i, argString(a));
                }
            }
        }
        try (OutputStream os = new FileOutputStream(req)) {
            p.store(os, "bootstrap capture requests");
        }
    }

    private static String argString(Value a) {
        if (a == null) {
            return "";
        }
        if (a.isString()) {
            return a.asString();
        }
        if (a.isInt()) {
            return String.valueOf(a.asInt());
        }
        if (a.isLong()) {
            return String.valueOf(a.asLong());
        }
        if (a.isFloat()) {
            return String.valueOf(a.asFloat());
        }
        if (a.isDouble()) {
            return String.valueOf(a.asDouble());
        }
        return a.toString();
    }

    private static Value toValue(Properties p, String key) {
        String type = p.getProperty("site." + key + ".type");
        if (type == null) {
            return null;
        }
        String val = p.getProperty("site." + key + ".value", "");
        try {
            if (type.equals("N")) {
                return Value.ref(null);
            }
            if (type.equals("S")) {
                return Value.of(val);
            }
            if (type.equals("I") || type.equals("Z") || type.equals("C")
                    || type.equals("B") || type.equals("S")) {
                return Value.of(Integer.parseInt(val));
            }
            if (type.equals("J")) {
                return Value.of(Long.parseLong(val));
            }
            if (type.equals("F")) {
                return Value.of(Float.parseFloat(val));
            }
            if (type.equals("D")) {
                return Value.of(Double.parseDouble(val));
            }
            if (type.equals("A")) {
                return arrayValue(p, key, val);
            }
        } catch (Throwable t) {
            // unparsable — skip
        }
        return null;
    }

    private static Value arrayValue(Properties p, String key, String val) {
        int colon = val.indexOf(':');
        if (colon < 0) {
            return null;
        }
        String elem = val.substring(0, colon);
        int len = Integer.parseInt(val.substring(colon + 1));
        if (len < 0 || len > 4096) {
            return null;
        }
        if (elem.equals("L")) {
            Value[] data = new Value[len];
            for (int i = 0; i < len; i++) {
                String s = p.getProperty("site." + key + ".arr." + i, "");
                data[i] = s.isEmpty() ? Value.ref(null) : Value.of(s);
            }
            return Value.ref(new Interpreter.Arr("L", data, len));
        }
        if (elem.equals("I")) {
            int[] d = new int[len];
            for (int i = 0; i < len; i++) {
                d[i] = Integer.parseInt(p.getProperty("site." + key + ".arr." + i, "0"));
            }
            return Value.ref(new Interpreter.Arr("I", d, len));
        }
        if (elem.equals("J")) {
            long[] d = new long[len];
            for (int i = 0; i < len; i++) {
                d[i] = Long.parseLong(p.getProperty("site." + key + ".arr." + i, "0"));
            }
            return Value.ref(new Interpreter.Arr("J", d, len));
        }
        if (elem.equals("F")) {
            float[] d = new float[len];
            for (int i = 0; i < len; i++) {
                d[i] = Float.parseFloat(p.getProperty("site." + key + ".arr." + i, "0"));
            }
            return Value.ref(new Interpreter.Arr("F", d, len));
        }
        if (elem.equals("D")) {
            double[] d = new double[len];
            for (int i = 0; i < len; i++) {
                d[i] = Double.parseDouble(p.getProperty("site." + key + ".arr." + i, "0"));
            }
            return Value.ref(new Interpreter.Arr("D", d, len));
        }
        if (elem.equals("B")) {
            byte[] d = new byte[len];
            for (int i = 0; i < len; i++) {
                d[i] = (byte) Integer.parseInt(p.getProperty("site." + key + ".arr." + i, "0"));
            }
            return Value.ref(new Interpreter.Arr("B", d, len));
        }
        if (elem.equals("C")) {
            char[] d = new char[len];
            for (int i = 0; i < len; i++) {
                d[i] = (char) Integer.parseInt(p.getProperty("site." + key + ".arr." + i, "0"));
            }
            return Value.ref(new Interpreter.Arr("C", d, len));
        }
        if (elem.equals("S")) {
            short[] d = new short[len];
            for (int i = 0; i < len; i++) {
                d[i] = (short) Integer.parseInt(p.getProperty("site." + key + ".arr." + i, "0"));
            }
            return Value.ref(new Interpreter.Arr("S", d, len));
        }
        return null;
    }

    /**
     * Find a JVM that can load the target classes (Java 17+). Uses the current
     * JVM if suitable, else {@code JAVA_HOME}, else common install locations.
     */
    private static String findJvm() {
        String current = javaExecutable(System.getProperty("java.home"));
        if (current != null && versionAtLeast17(current)) {
            return current;
        }
        String jh = System.getenv("JAVA_HOME");
        if (jh != null && !jh.isEmpty()) {
            String j = javaExecutable(jh);
            if (j != null && versionAtLeast17(j)) {
                return j;
            }
        }
        for (String cand : new String[]{
                "C:\\Program Files\\Java",
                "C:\\Program Files\\Eclipse Adoptium",
                "C:\\Program Files\\Zulu",
                "D:\\java", "D:\\Zulu", "D:\\Program Files\\Java",
        }) {
            String j = scanDir(cand);
            if (j != null) {
                return j;
            }
        }
        return null;
    }

    private static String scanDir(String dir) {
        File d = new File(dir);
        File[] kids = d.listFiles();
        if (kids == null) {
            return null;
        }
        List<String> vers = new ArrayList<String>();
        for (File k : kids) {
            if (k.isDirectory()) {
                vers.add(k.getAbsolutePath());
            }
        }
        // Prefer the newest by a crude sort (descending).
        vers.sort(new java.util.Comparator<String>() {
            public int compare(String a, String b) {
                return b.compareTo(a);
            }
        });
        for (String v : vers) {
            String j = javaExecutable(v);
            if (j != null && versionAtLeast17(j)) {
                return j;
            }
        }
        return null;
    }

    private static String javaExecutable(String home) {
        if (home == null) {
            return null;
        }
        String exe = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT)
                .contains("win") ? "java.exe" : "java";
        File f = new File(new File(home, "bin"), exe);
        return f.exists() ? f.getAbsolutePath() : null;
    }

    private static boolean versionAtLeast17(String javaExe) {
        try {
            Process p = new ProcessBuilder(javaExe, "-version")
                    .redirectErrorStream(true).start();
            java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(p.getInputStream()));
            String line = r.readLine();
            p.waitFor();
            if (line == null) {
                return false;
            }
            int i = line.indexOf('"');
            int j = line.lastIndexOf('"');
            if (i < 0 || j <= i) {
                return false;
            }
            String v = line.substring(i + 1, j);
            int dot = v.indexOf('.');
            int maj = Integer.parseInt(dot < 0 ? v : v.substring(0, dot));
            return maj >= 17;
        } catch (Throwable t) {
            return false;
        }
    }
}
