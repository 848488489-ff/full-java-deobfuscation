package com.fulljdeobf;

/**
 * Full Java Deobfuscation CLI entry point.
 *
 * <p>Under active development. The CLI will grow the full deobfuscation
 * surface (JVM simulator, string/constant/parameter decryption, control-flow
 * deobfuscation, rename restoration, detection, bilingual output). The version
 * is read from the jar manifest {@code Implementation-Version} so it always
 * matches the build version from {@code gradle.properties}.
 */
public final class Main {

    private Main() {
    }

    public static void main(String[] args) {
        System.out.println("Full Java Deobfuscation " + version());
        System.out.println("under development: the deobfuscation engine is being built");
    }

    public static String version() {
        String v = Main.class.getPackage().getImplementationVersion();
        return v != null ? v : "0.1.0";
    }
}
