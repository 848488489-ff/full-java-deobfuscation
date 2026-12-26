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

In v1.3 the control-flow reversal is upgraded to **instruction-level CFG
abstract interpretation** (`CfgInterpreter`): a worklist dataflow over basic
blocks with a meet at join points, bounded loop iteration and widening, so it
proves — per instruction — reachability, constant results, always/never
branches and constant switch keys. No obfuscator signature is ever matched.
On top of it sit opaque-predicate folding, constant-switch folding, dead /
unreachable-block elimination, jump threading and arithmetic identity
simplification.

In v1.4 static evaluation is extended to **`invokedynamic` call sites**: the
interpreter models ZKM's `MutableCallSite` bootstrap handler, resolves the
`MethodHandle` target it produces (through `asSpreader` / `dropArguments` /
`explicitCastArguments` adapters) and evaluates the call **purely statically**.
That folds the reference / parameter / reflection `indy` encryption of Zelix
KlassMaster 27 at maximum strength — no `--dynamic` subprocess, no obfuscator
signature, no hard-coded decryptor names — while preserving the side effects of
void-returning setter gates (e.g. a field filled inside `<clinit>`), so the
resolved string / int / long / reference / `Class` constants are written back
and the surrounding code decrypts.

It is bilingual (English / Chinese), ships a **single jar** that runs both the
**CLI** and a **Compose Desktop GUI** (`--gui`). The `full-asm` IR library is
**not bundled** (the runtime locates it externally — see Usage), and the final
bytecode is written back with the **real ObjectWeb ASM library** when one is
found, falling back to full-asm's own rewriter. It targets Java 8 bytecode and
is released to the public domain under the **Unlicense**.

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
- [In-depth analysis](#in-depth-analysis)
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

**Instruction-level interpretation & constant propagation**

- **CFG abstract interpretation** (`vm/CfgInterpreter`): a worklist dataflow
  over basic blocks, meet at join points, bounded loop iteration + widening,
  yielding a per-instruction abstract state (verification type + optional
  constant, merged into one `AbsVal`).
- **Reachability**: whether each instruction is reachable (unreachable blocks
  are dead code); **branch outcomes**: always / never / unknown for conditional
  jumps; **constant results** per instruction; **switch keys**: the constant
  selector.
- Types and constants live in the same abstract value, so the frames at join
  points stay compatible with the original StackMapTable (see below).

**Control-flow deobfuscation**

- **Opaque-predicate folding**: a branch whose condition is provably constant is
  rewritten to the one edge it can take — the operands are first consumed with
  `POP`/`POP2`, then a `GOTO` replaces an always-taken branch (or the code falls
  through), so the operand stack matches exactly what the verifier expects.
- **Constant-switch folding**: a `tableswitch`/`lookupswitch` with a provably
  constant selector is folded to a jump to the selected target (selector
  consumed first).
- **Dead / unreachable-block elimination**: unreachable basic blocks are
  removed and the StackMapTable frames, line numbers, local-variable tables and
  exception-table entries that referenced the removed labels are pruned. The
  surviving frames are kept as-is (they are merge types, and the remaining
  incoming edges are only more specific, so they stay valid); no full frame
  recomputation.
- **Jump threading**: jumps to blocks containing only a `GOTO` are retargeted
  to the final destination.
- **Redundant `GOTO`/`NOP` removal**: a `GOTO` to the next instruction and
  unreferenced `NOP`s are removed.
- Methods with legacy `JSR`/`RET` subroutines are skipped (they cannot be
  modelled soundly).

**Arithmetic simplification**

- **Constant folding**: a binary/unary arithmetic or comparison instruction
  whose operand(s) come from immediately preceding constant pushes is replaced
  by a single literal (the operand instructions are removed together with the
  operation, keeping the operand stack balanced).
- **Identities**: `x+0`, `x-0`, `x*1`, `x/1`, `x&0`/`x|0`/`x^0`, `x&-1`,
  `x<<0`, `x%±1`, and the absorbing rules `x*0`/`x&0`/`x|-1`.
- **Strength reduction**: `x*2^n → x<<n` (int and long), `x*-1 → ineg/lneg`.
- **Round-trip elimination**: `i2l;l2i`, `i2d;d2i`, `ineg;ineg`, `lneg;lneg`,
  duplicate narrowings `i2b;i2b`, etc.
- Float/double identities are deliberately avoided (not exact around
  `-0.0`/`NaN`); every rewrite keeps the operand-stack verification types
  unchanged, so the existing frames stay valid.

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
  (`ClassReader` → `ClassWriter`), which is more battle-tested than full-asm's
  own rewriter, so the output is in the standard, stable form.
- ASM is **not bundled** (it would triple the jar size): it is loaded from an
  external jar — `--asm-lib <path>`, the `ASM_LIB` env var, an `asm-*.jar` on
  the classpath or in the current directory, or the toolbox copy. If none is
  found, full-asm's own rewriter is used silently.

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
3. **CFG abstract interpretation.** A basic-block CFG is built per method and a
   worklist dataflow runs over it (meet at joins, bounded loop iteration +
   widening) to derive per-instruction reachability, constant results,
   always/never branches and constant switch keys.
4. **Fold.** The observed results are folded into the IR: `getstatic` of a
   decrypted field becomes `ldc`; a call with constant arguments becomes its
   result; an interpreted decryptor's return is inlined at its call sites;
   always/never branches and constant switches are rewritten to the one edge
   they can take.
5. **Simplify & prune.** Arithmetic identities and constant folding
   (`x*2^n→x<<n`, `x*-1→ineg`, round-trips, …); dead code, unreachable blocks
   and redundant `GOTO`/`NOP`s are removed; jumps are threaded. Surviving blocks
   keep their original StackMapTable frames (only frames of removed blocks and
   metadata referencing removed labels are pruned) — no full frame
   recomputation.
6. **Write.** The IR is re-emitted byte-exactly where untouched; modified code
   gets corrected lengths and re-mapped constant-pool indices.

The core insight: **a decryption routine is just a function of the bytecode**.
Run it, and the plaintext is a side effect of interpretation — no need to
recognize the obfuscator. Control-flow obfuscation is the same: **an opaque
predicate is just a condition provably constant on the bytecode** — abstractly
interpret every instruction and the predicate shows itself.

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
| `--transform <name>` | Select transformers: `strings` \| `flow` \| `arith` \| `all` (default `all`; comma/pipe combinations, `none` disables all) |
| `--gui` | Launch the Compose Desktop GUI (from the merged jar) |

Examples:

```
# Decrypt strings & constants in a Zelix-obfuscated jar, Chinese output
# (v1.3, all transformers enabled by default)
run-cli.cmd --lang chinese app_obf.jar app_clean.jar

# Control-flow deobfuscation only (opaque predicates, unreachable blocks, threading)
run-cli.cmd --transform flow app_obf.jar app_clean.jar

# Arithmetic simplification & constant folding only
run-cli.cmd --transform arith app_obf.jar app_clean.jar

# Strings + control flow combined
run-cli.cmd --transform strings,flow app_obf.jar app_clean.jar

# A single class file
run-cli.cmd Foo.class Foo_clean.class

# A JNIC/Zelix hybrid .bin payload
run-cli.cmd payload.bin payload_clean.bin

# Also restore class names from the SourceFile attribute (opt-in)
run-cli.cmd --sourcefile-classes app_obf.jar app_clean.jar

# Also capture statics dynamically (risky: runs the target's <clinit>)
run-cli.cmd --dynamic app_obf.jar app_clean.jar

# Add an analysis dependency (a parent class / library helper the interpreter
# should resolve, e.g. a shared jar or class dir) without writing it to output
run-cli.cmd --lib libs/shared.jar app_obf.jar app_clean.jar
```

### GUI

`run-cli.cmd --gui` opens the same Compose Desktop window from the **single
jar** (CLI + GUI together, full-asm still provided externally as above): an
input/output picker, a language selector, opt-in "restore class names from
SourceFile" and "capture statics dynamically" checkboxes, a status bar, and
bilingual labels.

## Architecture

```
┌─────────────────────────────────────────────────────────────┐
│ com.fulljdeobf                                              │
│  Main / Entry         CLI + Compose GUI (merged jar)         │
│  Deobfuscator         pipeline engine (shared interpreter,  │
│                       CFG interpreter, per-class fixed      │
│                       point, --transform selector)          │
│  transform/           StringDecryptor — global folding      │
│   StringDecryptor       · foldStatics  (cross-class)        │
│                         · foldCallSites (constant args)     │
│                         · foldMethodCalls (interp observer) │
│  ControlFlowDeobfuscator  opaque predicates / constant      │
│                          switches / unreachable blocks /    │
│                          jump threading / redundant GOTO·NOP│
│  ArithmeticSimplifier     constant folding / identities /   │
│                          strength reduction / round-trips   │
│  vm/Interpreter       static JVM interpreter                │
│    · jvmDelegate      reflective native semantics (DES etc.)│
│    · CallObserver     method-level result observation       │
│  vm/CfgInterpreter    instruction-level CFG abstract        │
│                       interpretation (worklist + meet +     │
│                       widening; per-instruction reach/const/│
│                       branch/switch)                        │
│  vm/AbsVal            abstract value lattice (type+constant)│
│  vm/Cfg               basic-block CFG (labels/jumps/except.)│
│  vm/ConstEval         call-site argument constant tracking  │
│  vm/Value             abstract value lattice                │
├─────────────────────────────────────────────────────────────┤
│ com.fullasm  (external, Unlicense — provided at runtime)      │
│  ClassParser / ClassWriter / ClassNode — byte-exact IR      │
└─────────────────────────────────────────────────────────────┘
```

`Deobfuscator` holds a single `Interpreter` (with a `callCache`) and a
`CfgInterpreter` sharing the same JVM-simulation session, so all transforms
share one session, and runs the three transformers over every class until a
fixed point — each one exposes new constant code to the others.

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
- **Legacy `jsr`/`ret` subroutines are skipped**: the CFG abstract interpreter
  cannot model old-style subroutines soundly, so methods containing `JSR`/`RET`
  are not control-flow transformed (string folding still applies).
- **Frame pruning, not recomputation**: surviving blocks keep their original
  StackMapTable frames (they are merge types; the remaining incoming edges are
  only more specific, hence still valid); only frames of removed blocks and
  line/local-variable/exception entries referencing removed labels are pruned.
- **Duplicate `RuntimeInvisibleTypeAnnotations`**: a tiny number of classes
  carry duplicate such attributes; they are preserved verbatim and re-emitted
  as-is.
- It is a **static** tool: it decrypts what is provably constant. Strings that
  genuinely depend on runtime input are left in place (correctly).

## In-depth analysis

[In-depth JAR obfuscation deep-dive (v1.3)](docs/jar-obfuscation-analysis.md) —
an item-by-item breakdown of a Zelix KlassMaster "maximum strength + no string
encryption" obfuscated output, showing how `CfgInterpreter`'s instruction-level
interpretation finds and folds opaque predicates, unreachable blocks, constant
switches and arithmetic shells on real obfuscated code, with reproducible
commands and before/after numbers.

## License

[Unlicense](LICENSE) — released into the public domain. You may copy, modify,
publish, use, sell, or distribute it freely, with or without attribution.
