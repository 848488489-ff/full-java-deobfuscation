# AGENTS.md — Full Java Deobfuscation

Repository guidance for AI coding agents working in this workspace.

## Project

`full-java-deobfuscation` is a Java bytecode **deobfuscator** (the inverse of an
obfuscator). It reads a jar, a `.class` file, or a directory of classes, runs a
transformation pipeline, and writes the result back. It targets strings and
constants encrypted by obfuscators (Zelix KlassMaster, JNIC, Allatori, and
similar), and reverses control-flow obfuscation / dead code.

It has **no runtime dependencies** beyond the JDK and a single bundled library,
`full-asm` (`com.fullasm`, the bytecode parser/writer/IR used here). Both are
Unlicense (public domain).

## Build

- JDK: any JDK 8+. CI/build here uses JDK 27 with `--release 8` for max
  compatibility. A JDK 21 is also available locally for verification.
- Gradle: `gradle build` or `gradle jar`.
- `full-asm` is pulled via a Gradle composite build
  (`includeBuild('../full-asm')` in `settings.gradle`); it must be checked out
  as a sibling directory for a local build.
- Output: `gui/build/libs/full-java-deobfuscation-<version>.jar` (a single fat
  jar bundling `full-asm` and the Compose runtime; main class
  `com.fulljdeobf.EntryKt` — CLI by default, Compose GUI with `--gui`).

## Source layout

```
src/main/java/com/fulljdeobf/
  Main.java            CLI entry point (args, zip/dir/class I/O)
  Deobfuscator.java    pipeline engine (shared Interpreter + call cache)
  io/Io.java           jar / dir / class I/O (shared by CLI + GUI)
  i18n/Lang.java       bilingual strings (en / chinese)
  transform/StringDecryptor.java   global string/constant folding
  transform/ClassRestorer.java     SourceFile class-name restoration + manifest rewrite
  vm/Interpreter.java  static JVM interpreter (jvmDelegate, CallObserver)
  vm/ConstEval.java    call-site argument constant back-tracking
  vm/Value.java        abstract interpretation value lattice

gui/                   Compose Desktop GUI (Kotlin, JVM 11)
  build.gradle.kts     Compose build; `fatJar` bundles core + runtime
gui-shared/            shared Compose UI (GuiApp.kt, GuiLang.kt)
```

## Constraints

- Target `--release 8`: **no** `var`, records, switch expressions,
  `List.of`, `Stream.toList`, text blocks.
- No third-party dependencies except `com.fullasm`.
- All user-facing output is bilingual (`Lang`), default language detected from
  the JVM default locale; `--lang chinese` forces Chinese, `--lang en` English.
- Comments may be Chinese or English; code identifiers stay standard Java.
- Keep the tool obfuscator-agnostic: transformers must work on bytecode
  structure, not on hard-coded obfuscator class names.
- `--sourcefile-classes` (and the GUI checkbox) is opt-in and off by default;
  the CLI core stays Java 8 with zero runtime deps, and the Compose GUI is a
  separate module (JVM 11) that reuses the same core.
- `--dynamic` (and the GUI checkbox) is opt-in and off by default: it spawns
  an isolated JVM that runs the target's `<clinit>` to capture real static
  values. It executes untrusted code, so it is risky by design.
- The final bytecode is rewritten with the real ASM library by default
  (`--asm-lib <path>`, `ASM_LIB`, classpath/current-dir `asm-*.jar`, or the
  toolbox copy); ASM is loaded externally, never bundled, and the bundled
  rewriter is the silent fallback.

## Testing

- Round-trip fidelity: parse a class with `ClassParser`, write with
  `ClassWriter`, then re-parse and `defineClass` (JDK 21). Any
  `ClassFormatError` is a bug in `full-asm`, not in the input.

## Known limits

- Zelix `i.a(int,int,int)` call sites frequently take runtime local variables
  (`lload_1; l2i`), so not every call site folds statically; method-level
  interpretation (`foldMethodCalls`) covers the `clinit`-driven cases.
- A tiny number of classes carry duplicate `RuntimeInvisibleTypeAnnotations`
  attributes; `full-asm` preserves them verbatim and such classes are
  re-emitted as-is.
- SourceFile class-name restoration is opt-in (`--sourcefile-classes`); a
  class whose `SourceFile` no longer matches a meaningful name is left alone
  by default.
- Folded strings that are mostly control characters are treated as garbage
  and left in place.

## License

Unlicense — public domain. See `LICENSE`.
