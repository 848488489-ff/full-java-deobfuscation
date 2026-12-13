package com.fulljdeobf.dyn;

import com.fulljdeobf.vm.Value;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;

/**
 * Runs {@link DynamicRunner} in an isolated subprocess and reads its captures
 * back. This executes the target's class initialisers on a real JVM, so it is
 * risky by design; callers should only enable it on request ({@code --dynamic})
 * and must handle the returned map as best-effort (any failure yields an empty
 * map rather than aborting the static pipeline).
 */
public final class DynamicDump {

    private DynamicDump() {
    }

    /** Capture static field values of a jar. Never throws; empty on failure. */
    public static Map<String, Value> capture(File jar, long timeoutMs) {
        Map<String, Value> out = new HashMap<String, Value>();
        File tmp = null;
        try {
            tmp = File.createTempFile("dyn", ".properties");
            tmp.deleteOnExit();
            ProcessBuilder pb = new ProcessBuilder(
                    javaExecutable(),
                    "-cp", System.getProperty("java.class.path") + File.pathSeparator + jar.getAbsolutePath(),
                    "com.fulljdeobf.dyn.DynamicRunner",
                    jar.getAbsolutePath(),
                    tmp.getAbsolutePath());
            pb.redirectErrorStream(true);
            Process proc = pb.start();
            boolean done = proc.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
            if (!done) {
                proc.destroyForcibly();
                return out;
            }
            Properties p = new Properties();
            try (InputStream in = new FileInputStream(tmp)) {
                p.load(in);
            }
            for (Map.Entry<Object, Object> e : p.entrySet()) {
                String key = String.valueOf(e.getKey());
                String val = String.valueOf(e.getValue());
                int pipe = key.lastIndexOf('|');
                if (pipe < 0) {
                    continue;
                }
                String ref = key.substring(0, pipe);
                String type = key.substring(pipe + 1);
                Value v = toValue(type, val);
                if (v != null) {
                    out.put(ref, v);
                }
            }
        } catch (Throwable t) {
            // subprocess failed (classpath, JVM, timeout) — return what we have
        } finally {
            if (tmp != null) {
                tmp.delete();
            }
        }
        return out;
    }

    private static Value toValue(String type, String val) {
        try {
            if (type.equals("S")) {
                return Value.of(val);
            } else if (type.equals("I") || type.equals("Z")
                    || type.equals("C") || type.equals("B")) {
                return Value.of(Integer.parseInt(val));
            } else if (type.equals("J")) {
                return Value.of(Long.parseLong(val));
            } else if (type.equals("F")) {
                return Value.of(Float.parseFloat(val));
            } else if (type.equals("D")) {
                return Value.of(Double.parseDouble(val));
            }
        } catch (Throwable t) {
            // unparsable — skip
        }
        return null;
    }

    private static String javaExecutable() {
        String home = System.getProperty("java.home");
        String exe = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT)
                .contains("win") ? "java.exe" : "java";
        return home + File.separator + "bin" + File.separator + exe;
    }
}
