import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.5.0"
    id("org.jetbrains.kotlin.plugin.compose") version "2.5.0"
    id("org.jetbrains.compose") version "1.13.0"
}

repositories {
    mavenCentral()
    google()
}

dependencies {
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    // full-asm is compile-time only and NOT bundled into the GUI fat jar; the
    // runtime must provide it externally (see run-gui.cmd / README), so
    // updating full-asm never requires rebuilding this project.
    compileOnly("com.fullasm:full-asm")
}

kotlin {
    jvmToolchain(27)
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_11)
    }
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(27))
    }
}

// Compile both Java and Kotlin to JVM 11 (Compose runtime requires 11+); the
// toolchain provides JDK 27 while the bytecode stays compatible.
tasks.withType<JavaCompile>().configureEach {
    options.release.set(11)
    // The main sources (../src/main/java) are UTF-8 encoded; without this the
    // platform default (GBK on this machine) makes compilation fail on the
    // non-ASCII comment characters.
    options.encoding = "UTF-8"
}

sourceSets {
    main {
        // Reuse the Java 8 deobfuscation core from the parent project and the
        // shared Compose UI (Kotlin) from ../gui-shared.
        java.srcDirs("../src/main/java")
        kotlin.srcDir("../gui-shared")
    }
}

compose.desktop {
    application {
        mainClass = "com.fulljdeobf.EntryKt"
    }
}

// Self-contained runnable JAR (Compose runtime + CLI core), so
// `java -jar full-java-deobfuscation-<v>.jar` runs the CLI and
// `java -jar full-java-deobfuscation-<v>.jar --gui` opens the Compose GUI.
tasks.register<Jar>("fatJar") {
    group = "build"
    description = "Build the self-contained full-java-deobfuscation jar (CLI + GUI)"
    archiveFileName.set("full-java-deobfuscation-${project.version}.jar")
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    manifest {
        attributes["Main-Class"] = "com.fulljdeobf.EntryKt"
        attributes["Implementation-Title"] = "Full Java Deobfuscation"
        attributes["Implementation-Version"] = project.version
    }
    from(sourceSets.main.get().output)
    dependsOn(configurations.runtimeClasspath)
    from({
        configurations.runtimeClasspath.get()
            .filter { it.name.endsWith(".jar") }
            .map { zipTree(it) }
    })
    exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "META-INF/INDEX.LIST")
}
