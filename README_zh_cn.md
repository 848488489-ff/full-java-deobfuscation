# Full Java Deobfuscation

> **正在开发中** — 版本 `0.1.0`。

一个强大的 Java 反混淆器。它不做混淆，而是还原被混淆的字节码。与普通反混淆器
不同，它自带一个 **JVM 模拟器**，既执行字节码（Java 层）又建模 JDK 原生语义
（Native 层），因此能静态求值字符串/常量/参数解密方法，并还原控制流混淆。
同时支持 CLI 与 Swing 图形界面，且为双语（中文 / 英文）。

## 功能（开发中）

- JVM 模拟器：解释执行字节码，建模 Native / JNI 语义
- 字符串、整数/长整型常量、方法参数解密
- 控制流反混淆（不透明谓词、死代码消除）
- 反射与异常混淆还原
- 重命名还原（mapping + 启发式）
- 混淆器检测与自动推荐 transformer
- CLI 与 Swing GUI，`--lang chinese` 双语输出

## 依赖

- [full-asm](https://github.com/848488489-ff/full-asm) —— 通过 Gradle 复合构建引入
  （`includeBuild('../full-asm')`）

## 构建

需要 JDK 8 或更高版本以及 Gradle。

- `gradle build`（或 `gradlew build`）
- 产物：`build/libs/full-java-deobfuscation-0.1.0.jar`

## 许可证

[Unlicense](LICENSE) —— 已贡献至公有领域。
