# Full Java Deobfuscation

> **Under active development** — version `0.1.0`.

A powerful Java deobfuscator. It obfuscates nothing; it restores obfuscated
bytecode. Unlike a typical deobfuscator it ships a **JVM simulator** that
executes bytecode (Java layer) and models JDK native semantics (native layer),
so it can statically evaluate string/constant/parameter decryption methods and
reverse control-flow obfuscation. It supports both a CLI and a Swing GUI and
is bilingual (English / Chinese).

## Features (in progress)

- JVM simulator: interprets bytecode and models native / JNI semantics
- String, integer/long constant, and method-parameter decryption
- Control-flow deobfuscation (opaque predicates, dead code elimination)
- Reflection and exception-obfuscation reversal
- Rename restoration (mapping + heuristics)
- Obfuscator detection and automatic transformer recommendation
- CLI and Swing GUI, `--lang chinese` bilingual output

## Dependencies

- [full-asm](https://github.com/848488489-ff/full-asm) — included via a Gradle
  composite build (`includeBuild('../full-asm')`)

## Build

Requires JDK 8 or newer and Gradle.

- `gradle build` (or `gradlew build`)
- Output: `build/libs/full-java-deobfuscation-0.1.0.jar`

## License

[Unlicense](LICENSE) — released into the public domain.
