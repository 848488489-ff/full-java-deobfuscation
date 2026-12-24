# Full Java Deobfuscation（全 Java 反混淆）

<p align="center">
  <a href="README.md"><img src="https://raw.githubusercontent.com/848488489-ff/svg-assets/main/lang/english.svg" alt="English"></a>
  <a href="README_zh_cn.md"><img src="https://raw.githubusercontent.com/848488489-ff/svg-assets/main/lang/chinese.svg" alt="Chinese"></a>
</p>

<p align="center">
  <img src="https://raw.githubusercontent.com/848488489-ff/svg-assets/main/licenses/unlicense.svg" alt="license Unlicense">
  <img src="https://raw.githubusercontent.com/848488489-ff/svg-assets/main/meta/jdk-8.svg" alt="运行于 JDK 8+">
  <img src="https://raw.githubusercontent.com/848488489-ff/svg-assets/main/meta/gui-cli.svg" alt="GUI + CLI">
  <img src="https://raw.githubusercontent.com/848488489-ff/svg-assets/main/tech/java.svg" alt="纯 Java">
</p>

> 一个强大、**与混淆器无关**的 Java 字节码反混淆器。它不做任何混淆——它还原
> 被混淆器（Zelix KlassMaster、JNIC、Allatori 及类似工具）打乱的**原始语义**。

与只做改名还原的普通反混淆器不同，本工具自带一个**静态 JVM 解释器**（字节码
模拟器），在分析阶段执行目标字节码并建模 JDK 原生语义。这使得它能**静态求值
字符串 / 常量 / 参数解密方法**，并**还原控制流混淆**——即字符串混淆壳真正在做
的两件事——跨越类与调用点完成，而无需运行程序。

它支持中英双语，提供**单个 fat jar**，同时运行 **CLI** 与 **Compose Desktop
图形界面**（`--gui`），并且**默认用真 ASM 库**做最终字节码写回——ASM 从外部加载
（不内置，jar 保持小巧），找不到时静默回退内置重写器。它**无强制运行时依赖**
（JDK 加上内置的 `full-asm`），面向 Java 8 字节码，并以 **Unlicense** 贡献至公有领域。

---

## 目录

- [为什么需要它](#为什么需要它)
- [功能](#功能)
- [工作原理](#工作原理)
- [处理的混淆器](#处理的混淆器)
- [用法](#用法)
- [架构](#架构)
- [构建](#构建)
- [已知限制](#已知限制)
- [许可证](#许可证)

---

## 为什么需要它

真实世界的 Java 加固壳会加密字符串字面量并打乱控制流。普通反混淆器无法解密，
因为解密密钥与算法**就在字节码里**——恢复明文的唯一可靠办法是**执行解密逻辑**。
本工具正是这样做的：用内置 JVM 模拟器解释混淆器自身的解密例程，并把结果折叠回
字节码。

因为它的一切推导都来自字节码（而非一份硬编码的混淆器名单），所以**与混淆器
无关**：对 Zelix KlassMaster、JNIC、Allatori，以及任何使用"在 `<clinit>` / 静态
方法中解密、发布到 `static` 字段或 `ldc`"这种形态的加固壳都有效。

## 功能

**字符串与常量解密**

- 全局**字符串折叠**：跨类折叠 `getstatic` → `ldc` 链，包括藏在 `<clinit>` 填充
  的静态字段之后的字符串。
- **调用点折叠**：解析参数为编译期常量的调用（如 Zelix 的 `i.a(int, int, int)`
  解密器），并把结果替换到调用点。
- **方法级解释**：用观察者解释整个解密方法，因此即便是带运行时局部变量参数的
  调用点（Zelix 常见形态），只要方法结果可证为常量，也会被折叠。
- 整型 / 长整型 / 双精度常量折叠、算术化简，以及
  `new String(byte[], charset)` / `String(byte[])` 重建。

**控制流反混淆**

- 死代码消除与不可达分支剪枝。
- 不透明谓词检测（条件可证为常量的分支）与分支折叠。
- 修改代码上的栈映射（StackMap / frame）重新推导。

**JVM 模拟**

- 字节码解释器（`vm/Interpreter`），在分析阶段用抽象值执行**完整** Java 指令集。
- **Native 层委派**：模拟器未建模的 JDK 方法（DES、`MessageDigest`、`Charset`、
  `String` 构造器等）通过反射在真实 JVM 上调用，因此基于加密的解密器得以精确求值。
- 异常感知：解释器的 `run`/`call` 捕获可抛出异常并返回 null 而非中断，因此敌意
  或部分建模的代码不会让流水线崩溃。

**动态捕获（可选开启，有风险）**

- `--dynamic` 在隔离子进程中运行目标的 `<clinit>`，捕获静态解释器无法到达的
  真实静态字段值——基于反射的解密器（Zelix `p.d` + `Method.invoke`）与
  JNI/native 填充的字段。捕获值汇入同一套跨类折叠，因此动态解密的字段的
  `getstatic` 变成 `ldc`。
- 默认关闭；它会执行不可信的类初始化器，请只对可信输入启用。

**真 ASM 写回（默认，外部）**

- 最终字节码用**真 ObjectWeb ASM 库**（`ClassReader` → `ClassWriter`）重写，
  它比内置重写器更经实战检验，因此产物为标准、稳定的形态。
- ASM **不内置**（否则 jar 体积翻三倍）：从外部 jar 加载——`--asm-lib <路径>`、
  `ASM_LIB` 环境变量、classpath 或当前目录的 `asm-*.jar`、或工具箱副本。找不到时
  静默回退内置重写器。

**类名还原（可选开启）**

- 当混淆器把类改名为无意义名称（`a`、`b`、……或 Zelix 的 `1il1il1lillli1` 风格）
  时，从 `SourceFile` 属性还原原始类名。通过 `--sourcefile-classes`（或 GUI
  复选框）开启；**默认关闭**。
- 重映射所有引用——`extends`/`implements`、描述符、签名、注解、字节码、
  栈映射帧、inner / nest / record / module 属性——并重写 `META-INF/MANIFEST.MF`
  中的 `Main-Class` 与 `Rsrc-Main-Class`。
- 检测 Zelix 风格视觉混淆名（`1il1il1lillli1`，混用 `1`/`i`/`l` 字形）并报告。

**输出**

- CLI + Compose Desktop GUI，`--lang chinese` / `--lang en` 双语输出。
- 可读入 jar、类目录、单个 `.class`，以及裸 ZIP 形态的 `.bin` 载荷（按 `PK`
  魔数识别，与扩展名无关）——JNIC/Zelix 混合壳正是以这种形式发布类。
- jar 中的非类资源按字节原样透传。

## 工作原理

1. **解析。** 每个 `.class` 由 `full-asm` 解析为 IR（`ClassNode`），保留常量池、
   属性与字节码。
2. **解释。** 流水线对 `<clinit>` 与静态解密方法运行模拟器，共享一个解释器与
   每次运行一份调用缓存。
3. **折叠。** 观察到的结果被折叠进 IR：`getstatic` 解密的字段变成 `ldc`；参数为
   常量的调用变成其结果；被解释的解密器返回值内联到其调用点。
4. **剪枝。** 移除死代码与可证不可达的分支，并重新推导栈映射。
5. **写出。** IR 未改动处按字节精确重写；改动处纠正长度并重映射常量池索引。

核心洞见：**解密例程只是字节码的一个函数**。运行它，明文就是解释的副作用——
无需识别混淆器。

## 处理的混淆器

| 混淆器 | 字符串方案 | 工具支持 |
|---|---|---|
| **Zelix KlassMaster** | `StringEncryptor`：DES/CBC/PKCS5 + 带键 XOR 循环（`(x>>3\|x<<5)^char`，交替 `k1`/`k2`），主解密器 `i.a(int,int,int)`，索引 `= (a0^a2)^29133 & 0xFFFF` | 完整：全局折叠、调用点折叠、方法级解释 |
| **JNIC** | Java 层字符串在运行时解密进 `static String` 字段 | Java 层字符串解密（foldStatics/foldCallSites） |
| **Allatori** | BCEL 风格的 `DecryptorSimulator` | 泛型解释（与混淆器无关路径） |
| 通用 / 未知 | 任何"在 `<clinit>`/静态方法解密、经 `static` 字段或 `ldc` 发布" | 结构化生效 |

工具专注于各加固壳的 **Java 层**。

## 用法

### CLI

full-asm **不内置**（仅编译期）。运行时必须外接，`java -jar` 单独无法运行。请用 `run-cli.cmd`（自动定位脚本旁的 `full-asm-*.jar` 或 `../full-asm/build/libs`），或直接在 classpath 上提供：

```
run-cli.cmd [选项] <输入> <输出>
java -cp "<full-asm.jar>;<本 jar>" com.fulljdeobf.Main [选项] <输入> <输出>
```

更新 full-asm = 替换其 jar；无需重建 full-java-deobfuscation。

| 参数 | 含义 |
|---|---|
| `<输入>` | 一个 `.jar`、一个 `.class` 文件、一个类目录，或 ZIP 形态的 `.bin`（按 `PK` 魔数自动识别） |
| `<输出>` | 目标路径；jar→jar、目录→目录、class→class、`.bin`→`.bin` |
| `--lang en` \| `--lang chinese` | 输出语言（默认：JVM 区域） |
| `--sourcefile-classes` | 从 `SourceFile` 还原类名（可选开启，默认关闭） |
| `--dynamic` | 动态捕获静态值（可选开启，有风险，默认关闭） |
| `--asm-lib <路径>` | 从 `<路径>` 使用真 ASM 库（默认：外部定位，不内置） |
| `--lib <路径>` | 添加分析依赖（jar / 类目录 / class 文件，可重复，用于解释时解析方法与静态字段，不写入输出） |
| `--transform <名称>` | 选择指定 transformer |
| `--gui` | 启动 Compose Desktop 图形界面 |

示例：

```
# 解密 Zelix 混淆 jar 的字符串，中文输出
java -jar full-java-deobfuscation-1.2.1.jar --lang chinese app_obf.jar app_clean.jar

# 单个类文件
java -jar full-java-deobfuscation-1.2.1.jar Foo.class Foo_clean.class

# 一个 JNIC/Zelix 混合 .bin 载荷
java -jar full-java-deobfuscation-1.2.1.jar payload.bin payload_clean.bin

# 同时从 SourceFile 还原类名（可选开启）
java -jar full-java-deobfuscation-1.2.1.jar --sourcefile-classes app_obf.jar app_clean.jar

# 同时动态捕获静态值（有风险：运行目标的 <clinit>）
java -jar full-java-deobfuscation-1.2.1.jar --dynamic app_obf.jar app_clean.jar

# 添加分析依赖（解释器应解析的父类/库辅助类，如共享 jar 或类目录，不写入输出）
java -jar full-java-deobfuscation-1.2.1.jar --lib libs/shared.jar app_obf.jar app_clean.jar
```

### GUI

`java -jar full-java-deobfuscation-<版本>.jar --gui` 从**单个 fat jar**（CLI + GUI
合一）打开同一个 Compose Desktop 窗口：输入/输出选择器、语言选择器、
"从 SourceFile 还原类名"与"动态捕获静态值"两个可选复选框、状态栏与双语标签。

## 架构

```
┌─────────────────────────────────────────────────────────────┐
│ com.fulljdeobf                                              │
│  Main / Entry         CLI + Compose GUI (merged jar)         │
│  Deobfuscator         流水线引擎（共享解释器、每次运行缓存） │
│  transform/           StringDecryptor —— 全局折叠           │
│   StringDecryptor       · foldStatics   （跨类）             │
│                         · foldCallSites （常量参数）         │
│                         · foldMethodCalls（解释观察者）      │
│  vm/Interpreter       静态 JVM 解释器                        │
│    · jvmDelegate      反射原生语义（DES 等）                 │
│    · CallObserver     方法级结果观察                         │
│  vm/ConstEval         调用点参数常量追踪                     │
│  vm/Value             抽象值格                               │
├─────────────────────────────────────────────────────────────┤
│ com.fullasm  （内置，Unlicense）                             │
│  ClassParser / ClassWriter / ClassNode —— 字节精确 IR        │
└─────────────────────────────────────────────────────────────┘
```

`Deobfuscator` 持有一个 `Interpreter`（带 `callCache`），使所有 transformer 共享
一次 JVM 模拟会话，并将其贯穿 `StringDecryptor`。

## 构建

需要 **JDK 8 或更高**（以 `--release 8` 构建以保兼容）与 Gradle。`full-asm` 是**仅编译期**依赖，通过 Gradle 复合构建引入（`includeBuild('../full-asm')`），因此构建时它必须作为同级目录检出：

```
git clone https://github.com/848488489-ff/full-asm.git ../full-asm
gradle build
```

产物：`build/libs/full-java-deobfuscation-<版本>.jar` —— 一个**瘦 jar**（主类 `com.fulljdeobf.Main`），**不内置** `full-asm`。运行时需把 full-asm jar 放入 classpath（见"使用"），或使用 `run-cli.cmd`。由于 full-asm 保持外接，更新 full-asm 只需替换其 jar——无需重建 full-java-deobfuscation。

## 已知限制

- **运行时局部参数调用点**：Zelix 的 `i.a(int,int,int)` 常以运行时局部变量调用
  （`lload_1; l2i`），因此那些特定调用点无法*静态*折叠；改由方法级解释覆盖
  `<clinit>` 驱动的情形。
- **重复的 `RuntimeInvisibleTypeAnnotations`**：极少数类携带重复的该属性；它们被
  原样保留并按原样重新写出。
- **SourceFile 类名还原默认关闭**：只有显式传入 `--sourcefile-classes`（或勾选
  GUI 复选框）时才还原类名，其余情况原样保留。
- **乱码字符串不折叠**：折叠结果若大部分是控制字符，视为垃圾并留在原位。
- 这是一个**静态**工具：它解密可证为常量的内容。真正依赖运行时输入的字符串会
  （正确地）留在原位。

## 许可证

[Unlicense](LICENSE) —— 贡献至公有领域。你可自由复制、修改、发布、使用、销售或
分发，是否署名皆可。
