# Full Java Deobfuscation

<p align="center">
  <a href="README.md"><img src="https://raw.githubusercontent.com/848488489-ff/svg-assets/main/lang/english.svg" alt="English"></a>
  <a href="README_zh_cn.md"><img src="https://raw.githubusercontent.com/848488489-ff/svg-assets/main/lang/chinese.svg" alt="Chinese"></a>
</p>

<p align="center">
  <img src="https://raw.githubusercontent.com/848488489-ff/svg-assets/main/licenses/unlicense.svg" alt="license Unlicense">
  <img src="https://raw.githubusercontent.com/848488489-ff/svg-assets/main/meta/jdk-8.svg" alt="runs on JDK 8+">
  <img src="https://raw.githubusercontent.com/848488489-ff/svg-assets/main/meta/gui-cli.svg" alt="GUI + CLI">
  <img src="https://raw.githubusercontent.com/848488489-ff/svg-assets/main/tech/java.svg" alt="pure Java">
</p>

> A powerful, obfuscator-agnostic **Java bytecode deobfuscator**. It does not
> obfuscate anything — it restores the *original* semantics of code that an
> obfuscator (Zelix KlassMaster, JNIC, Allatori, and similar) has scrambled.

Unlike a typical deobfuscator that only rewrites names, this tool ships a
**static JVM interpreter** (a bytecode simulator) that executes the target
bytecode at analysis time and models JDK native semantics. That lets it
**statically evaluate string / constant / parameter decryption methods** and
**reverse control-flow obfuscation** — the two things string-obfuscating
packers actually do — across classes and call sites, without running the
program.

It is bilingual (English / Chinese), ships a **single fat jar** that runs both
the **CLI** and a **Compose Desktop GUI** (`--gui`), and uses the **real ASM
library** for the final bytecode write-back by default — loaded externally
(not bundled, so the jar stays small), with a silent fallback to the bundled
rewriter. It has **no mandatory runtime dependencies** (JDK plus the bundled
`full-asm`), targets Java 8 bytecode, and is released to the public domain
under the **Unlicense**.

---

## Table of contents

- [Why this exists](#why-this-exists)
- [Features](#features)
- [How it works](#how-it-works)
- [Obfuscators handled](#obfuscators-handled)
- [Usage](#usage)
- [Architecture](#architecture)
- [Build](#build)
- [Known limits](#known-limits)
- [License](#license)

---

## Why this exists

Real-world Java packers encrypt string literals and scramble control flow.
A normal deobfuscator can't decrypt them, because the decryption key and the
algorithm live in the bytecode itself — the *only* reliable way to recover the
plaintext is to **execute the decryption logic**. That's what this tool does:
it interprets the obfuscator's own decryption routines with a built-in JVM
simulator and folds the results back into the bytecode.

Because it derives everything from the bytecode (not from a hard-coded list of
obfuscator names), it is **obfuscator-agnostic**: it works on Zelix KlassMaster,
JNIC, Allatori, and any packer that uses the same shape of "decrypt in
`<clinit>` / a static method, load into a `static` field or `ldc`".

## Features

**String & constant decryption**

- Global **string folding**: decrypts `getstatic` → `ldc` chains across
  classes, including strings hidden behind static fields populated in
  `<clinit>`.
- **Call-site folding**: resolves calls whose arguments are compile-time
  constants (e.g. Zelix's `i.a(int, int, int)` decryptor) and replaces the
  result at the call site.
- **Method-level interpretation**: interprets a whole decryptor method with an
  observer, so even call sites with runtime local-variable arguments (the
  common Zelix shape) are folded when the method's outcome is provably
  constant.
- Integer / long / double constant folding, arithmetic simplification, and
  `new String(byte[], charset)` / `String(byte[])` reconstruction.

**Control-flow deobfuscation**

- Dead-code elimination and unreachable-branch pruning.
- Opaque-predicate detection (branches whose condition is provably constant)
  with branch folding.
- Stack-map / frame re-derivation on modified code.

**JVM simulation**

- A bytecode interpreter (`vm/Interpreter`) that executes the *entire* Java
  instruction set at analysis time with abstract values.
- **Native-layer delegation**: JDK methods the simulator doesn't model (DES,
  `MessageDigest`, `Charset`, `String` builders, etc.) are invoked on the real
  JVM reflectively, so crypto-based decryptors evaluate exactly.
- Exception-aware: interpreter `run`/`call` capture throwables and return
  null instead of aborting, so hostile or partially-modelled code doesn't
  crash the pipeline.

**Dynamic capture (opt-in, risky)**

- `--dynamic` runs the target's `<clinit>` in an isolated subprocess and
  captures the real static field values a static interpreter cannot reach —
  reflection-based decryptors (Zelix `p.d` + `Method.invoke`) and
  JNI/native-filled fields. Captured values feed the same cross-class folding,
  so `getstatic` of a dynamically-decrypted field becomes `ldc`.
- Off by default; it executes untrusted class initialisers, so only enable it
  on inputs you trust.

**Real-ASM write-back (default, external)**

- The final bytecode is rewritten with the **real ObjectWeb ASM library**
  (`ClassReader` → `ClassWriter`), which is more battle-tested than the bundled
  rewriter, so the output is in the standard, stable form.
- ASM is **not bundled** (it would triple the jar size): it is loaded from an
  external jar — `--asm-lib <path>`, the `ASM_LIB` env var, an `asm-*.jar` on
  the classpath or in the current directory, or the toolbox copy. If none is
  found the bundled rewriter is used silently.

**Class-name restoration (opt-in)**

- Restores original class names from the `SourceFile` attribute when an
  obfuscator has renamed classes to meaningless names (`a`, `b`, ... or the
  Zelix `1il1il1lillli1` style). Opt-in via `--sourcefile-classes` (or the GUI
  checkbox); **off by default**.
- Re-maps every reference — `extends`/`implements`, descriptors, signatures,
  annotations, bytecode, stack-map frames, inner / nest / record / module
  attributes — and rewrites `Main-Class` & `Rsrc-Main-Class` in
  `META-INF/MANIFEST.MF`.
- Detects Zelix-style visually-confused names (`1il1il1lillli1`, mixing the
  `1`/`i`/`l` glyphs) and reports them.

**Output**

- CLI + Compose Desktop GUI, `--lang chinese` / `--lang en` bilingual output.
- Reads jars, directories of classes, single `.class` files, and raw ZIP-like
  `.bin` payloads (detected by `PK` magic regardless of extension) — the form
  in which JNIC/Zelix hybrid packers ship their classes.
- Non-class resources in a jar are copied through byte-for-byte.

## How it works

1. **Parse.** Every `.class` is parsed with `full-asm` into an IR
   (`ClassNode`), preserving constant pool, attributes, and bytecode.
2. **Interpret.** The pipeline runs the simulator over `<clinit>` and static
   decryptor methods, sharing a single interpreter and a per-run call cache.
3. **Fold.** The observed results are folded into the IR: `getstatic` of a
   decrypted field becomes `ldc`; a call with constant arguments becomes its
   result; an interpreted decryptor's return is inlined at its call sites.
4. **Prune.** Dead code and provably-unreachable branches are removed and
   stack maps are re-derived.
5. **Write.** The IR is re-emitted byte-exactly where untouched; modified code
   gets corrected lengths and re-mapped constant-pool indices.

The core insight: **a decryption routine is just a function of the bytecode**.
Run it, and the plaintext is a side effect of interpretation — no need to
recognize the obfuscator.

## Obfuscators handled

| Obfuscator | String scheme | Tool support |
|---|---|---|
| **Zelix KlassMaster** | `StringEncryptor`: DES/CBC/PKCS5 + keyed-XOR loop (`(x>>3\|x<<5)^char`, alternating `k1`/`k2`), main decryptor `i.a(int,int,int)` with index `= (a0^a2)^29133 & 0xFFFF` | Full: global folding, call-site folding, method-level interpretation |
| **JNIC** | Java-layer strings decrypted into `static String` fields at runtime | Java-layer string decryption (foldStatics/foldCallSites) |
| **Allatori** | BCEL-style `DecryptorSimulator` | Generic interpretation (obfuscator-agnostic path) |
| Generic / unknown | Any "decrypt in `<clinit>`/static method, publish via `static` field or `ldc`" | Works structurally |

The tool deliberately focuses on the **Java layer** of each packer.

## Usage

### CLI

full-asm is **not bundled** (compile-time only). The runtime must provide it
externally, so `java -jar` alone will not work. Use `run-cli.cmd` (auto-locates
`full-asm-*.jar` next to the script or in `../full-asm/build/libs`) or run
directly with it on the classpath:

```
run-cli.cmd [options] <input> <output>
java -cp "<full-asm.jar>;<this jar>" com.fulljdeobf.Main [options] <input> <output>
```

Updating full-asm = replace its jar; no rebuild of full-java-deobfuscation is
needed.

| Argument | Meaning |
|---|---|
| `<input>` | A `.jar`, a directory of `.class` files, a single `.class`, or a ZIP-like `.bin` (auto-detected by `PK` magic) |
| `<output>` | Target path; jar → jar, dir → dir, class → class, `.bin` → `.bin` |
| `--lang en` \| `--lang chinese` | Output language (default: JVM locale) |
| `--sourcefile-classes` | Restore class names from the `SourceFile` attribute (opt-in, default off) |
| `--dynamic` | Capture static values by running the target (opt-in, risky, default off) |
| `--asm-lib <path>` | Use the real ASM library from `<path>` (default: locate externally, not bundled) |
| `--lib <path>` | Add an analysis dependency (jar / class dir / class file; repeatable, used to resolve methods & statics during interpretation, never written to output) |
| `--transform <name>` | Select a specific transformer |
| `--gui` | Launch the Compose Desktop GUI (from the merged jar) |

Examples:

```
# Decrypt strings in a Zelix-obfuscated jar, Chinese output
java -jar full-java-deobfuscation-1.2.1.jar --lang chinese app_obf.jar app_clean.jar

# A single class file
java -jar full-java-deobfuscation-1.2.1.jar Foo.class Foo_clean.class

# A JNIC/Zelix hybrid .bin payload
java -jar full-java-deobfuscation-1.2.1.jar payload.bin payload_clean.bin

# Also restore class names from the SourceFile attribute (opt-in)
java -jar full-java-deobfuscation-1.2.1.jar --sourcefile-classes app_obf.jar app_clean.jar

# Also capture statics dynamically (risky: runs the target's <clinit>)
java -jar full-java-deobfuscation-1.2.1.jar --dynamic app_obf.jar app_clean.jar

# Add an analysis dependency (a parent class / library helper the interpreter
# should resolve, e.g. a shared jar or class dir) without writing it to output
java -jar full-java-deobfuscation-1.2.1.jar --lib libs/shared.jar app_obf.jar app_clean.jar
```

### GUI

`java -jar full-java-deobfuscation-<version>.jar --gui` opens the same Compose
Desktop window from the **single fat jar** (CLI + GUI together): an
input/output picker, a language selector, opt-in "restore class names from
SourceFile" and "capture statics dynamically" checkboxes, a status bar, and
bilingual labels.

## Architecture

```
┌─────────────────────────────────────────────────────────────┐
│ com.fulljdeobf                                              │
│  Main / Entry         CLI + Compose GUI (merged jar)         │
│  Deobfuscator         pipeline engine (shared interpreter,  │
│                       per-run call cache)                   │
│  transform/           StringDecryptor — global folding      │
│   StringDecryptor       · foldStatics  (cross-class)        │
│                         · foldCallSites (constant args)     │
│                         · foldMethodCalls (interp observer) │
│  vm/Interpreter       static JVM interpreter                │
│    · jvmDelegate      reflective native semantics (DES etc.)│
│    · CallObserver     method-level result observation       │
│  vm/ConstEval         call-site argument constant tracking  │
│  vm/Value             abstract value lattice                │
├─────────────────────────────────────────────────────────────┤
│ com.fullasm  (bundled, Unlicense)                           │
│  ClassParser / ClassWriter / ClassNode — byte-exact IR      │
└─────────────────────────────────────────────────────────────┘
```

`Deobfuscator` holds a single `Interpreter` (with a `callCache`) so all
transforms share one JVM-simulation session, and threads it through
`StringDecryptor`.

## Build

Requires **JDK 8 or newer** (built with `--release 8` for compatibility) and
Gradle. `full-asm` is a **compile-time only** dependency, pulled via a Gradle
composite build (`includeBuild('../full-asm')`), so it must be checked out as a
sibling directory to build:

```
git clone https://github.com/848488489-ff/full-asm.git ../full-asm
gradle build
```

Output: `build/libs/full-java-deobfuscation-<version>.jar` — a **thin jar**
(main class `com.fulljdeobf.Main`) that does **not** bundle `full-asm`. To run
it, put the full-asm jar on the classpath (see Usage) or use `run-cli.cmd`.
Because full-asm stays external, you can update full-asm by replacing its jar —
no rebuild of full-java-deobfuscation is required.

## Known limits

- **Runtime-local-argument call sites**: Zelix's `i.a(int,int,int)` is often
  called with runtime locals (`lload_1; l2i`), so those specific call sites
  cannot fold *statically*; method-level interpretation covers the
  `<clinit>`-driven cases instead.
- **Duplicate `RuntimeInvisibleTypeAnnotations`**: a tiny number of classes
  carry duplicate such attributes; they are preserved verbatim and re-emitted
  as-is.
- It is a **static** tool: it decrypts what is provably constant. Strings that
  genuinely depend on runtime input are left in place (correctly).

## License

[Unlicense](LICENSE) — released into the public domain. You may copy, modify,
publish, use, sell, or distribute it freely, with or without attribution.
