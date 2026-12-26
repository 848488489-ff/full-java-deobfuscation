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

在 v1.3 中，控制流还原升级为**指令级 CFG 抽象解释**（`CfgInterpreter`）：在基本块
上做数据流分析、在汇合点取 meet、对循环做有限迭代并 widening，从而**逐条指令**地
判定可达性、常量结果、恒真/恒假分支与常量 switch 键值——不再依赖任何混淆器特征
签名。基于它实现了不透明谓词折叠、常量 switch 折叠、死代码/不可达块消除、跳转
串接与算术恒等化简。

在 v1.4 中，静态求值扩展至 **`invokedynamic` 调用点**：解释器建模 ZKM 的
`MutableCallSite` bootstrap handler，解析其产出的 `MethodHandle` 目标（穿过
`asSpreader` / `dropArguments` / `explicitCastArguments` 适配器），**纯静态**求值
该调用——从而折叠 Zelix KlassMaster 27 最高强度下的引用 / 参数 / 反射 indy
加密：不启动 `--dynamic` 子进程、不匹配混淆器签名、不硬编码解密器名，同时保留
void 返回 setter 门（如 `<clinit>` 内写字段）的副作用，使解析出的字符串 / 整数 /
长整型 / 引用 / `Class` 常量写回、周围代码随之解密。

它支持中英双语，提供**单个 jar**，同时运行 **CLI** 与 **Compose Desktop
图形界面**（`--gui`）。`full-asm` IR 库**不内置**（运行时在外部定位，见「用法」），
最终字节码写回在找到真 **ObjectWeb ASM** 库时使用它，否则回退到 full-asm 自带
重写器。它面向 Java 8 字节码，并以 **Unlicense** 贡献至公有领域。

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
- [深度分析](#深度分析)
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

**指令级解释与常量传播**

- **CFG 抽象解释**（`vm/CfgInterpreter`）：以工作队列（worklist）在基本块上做
  数据流分析，汇合点取 meet，循环做有限次迭代并 widening，得到**每条指令**的
  抽象状态（验证类型 + 可选常量，合并为 `AbsVal`）。
- **可达性**：每条指令是否可达，不可达块即死代码；**分支判定**：条件跳转是否
  恒真 / 恒假、分支目标是否唯一；**常量结果**：指令产出的常量；**switch 键值**：
  常量选择器。
- 合并类型与验证类型在同一个抽象值中，因此汇合后的帧类型仍与旧
  StackMapTable 一致（见下文）。

**控制流反混淆**

- **不透明谓词折叠**：条件可证为恒真/恒假的分支改写为唯一可达边（先以
  `POP`/`POP2` 消费操作数，再 `GOTO` 或落入下一条），因此操作数栈与验证器
  期望完全一致。
- **常量 switch 折叠**：`tableswitch`/`lookupswitch` 的选择器可证为常量时折叠为
  到目标块的跳转（同样先消费选择器）。
- **死代码 / 不可达块消除**：删除不可达基本块，并裁剪 StackMapTable 帧、行号、
  局部变量表与异常表中引用已删除标签的条目；存活块的旧帧保留（旧帧是汇合类型，
  剩下来的入边类型只会更具体，故依然有效），不进行全量帧重算。
- **跳转串接（jump threading）**：跳向仅含 `GOTO` 的块时重定向到最终目标。
- **冗余 `GOTO`/`NOP` 清理**：跳转到下一条指令的 `GOTO` 与无引用 `NOP` 移除。
- 含 `JSR`/`RET` 的传统子例程方法跳过（分析无法可靠建模）。

**算术化简**

- **常量折叠**：二元/一元算术与比较指令的两个/一个操作数紧邻为常量压栈时，
  整体替换为单个字面量（连同操作数指令一起移除，栈保持平衡）。
- **恒等规则**：`x+0`、`x-0`、`x*1`、`x/1`、`x&0`/`x|0`/`x^0`、`x&-1`、
  `x<<0`、`x%±1`、吸收律 `x*0`/`x&0`/`x|-1`。
- **强度削减**：`x*2^n → x<<n`（含 long）、`x*-1 → ineg/lneg`。
- **往返转换消除**：`i2l;l2i`、`i2d;d2i`、`ineg;ineg`、`lneg;lneg`、
  重复窄化 `i2b;i2b` 等。
- 浮点/双精度恒等式**刻意不做**（`-0.0`/`NaN` 下不精确）；所有重写保持操作数栈
  验证类型不变，旧帧依然有效。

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
  它比 full-asm 自带重写器更经实战检验，因此产物为标准、稳定的形态。
- ASM **不内置**（否则 jar 体积翻三倍）：从外部 jar 加载——`--asm-lib <路径>`、
  `ASM_LIB` 环境变量、classpath 或当前目录的 `asm-*.jar`、或工具箱副本。找不到时
  静默回退到 full-asm 自带重写器。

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
3. **CFG 抽象解释。** 对每个方法构建基本块 CFG，用工作队列做数据流抽象解释
   （汇合取 meet、循环有限迭代 + widening），得出逐指令可达性、常量结果、
   恒真/恒假分支与常量 switch 键值。
4. **折叠。** 观察到的结果被折叠进 IR：`getstatic` 解密的字段变成 `ldc`；参数为
   常量的调用变成其结果；被解释的解密器返回值内联到其调用点；恒真/恒假分支与
   常量 switch 改写为唯一可达边。
5. **化简与剪枝。** 算术恒等化简与常量折叠（`x*2^n→x<<n`、`x*-1→ineg`、
   往返转换消除等）；移除死代码、不可达块与冗余 `GOTO`/`NOP`；跳转串接。
   存活块保留原 StackMapTable 帧（旧帧是汇合类型，仅裁剪已删除块的帧与引用
   已删除标签的元数据），不进行全量帧重算。
6. **写出。** IR 未改动处按字节精确重写；改动处纠正长度并重映射常量池索引。

核心洞见：**解密例程只是字节码的一个函数**。运行它，明文就是解释的副作用——
无需识别混淆器。控制流混淆同理：**不透明谓词只是字节码上可证为常量的条件**——
对每条指令做抽象解释，谓词自然显形。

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
| `--transform <名称>` | 选择 transformer：`strings` \| `flow` \| `arith` \| `all`（默认 `all`，可逗号/竖线组合，`none` 关闭全部） |
| `--gui` | 启动 Compose Desktop 图形界面 |

示例：

```
# 解密 Zelix 混淆 jar 的字符串与常量，中文输出（v1.4，默认全 transformer）
run-cli.cmd --lang chinese app_obf.jar app_clean.jar

# 只做控制流反混淆（不透明谓词、不可达块、跳转串接）
run-cli.cmd --transform flow app_obf.jar app_clean.jar

# 只做算术化简与常量折叠
run-cli.cmd --transform arith app_obf.jar app_clean.jar

# 字符串 + 控制流组合
run-cli.cmd --transform strings,flow app_obf.jar app_clean.jar

# 单个类文件
run-cli.cmd Foo.class Foo_clean.class

# 一个 JNIC/Zelix 混合 .bin 载荷
run-cli.cmd payload.bin payload_clean.bin

# 同时从 SourceFile 还原类名（可选开启）
run-cli.cmd --sourcefile-classes app_obf.jar app_clean.jar

# 同时动态捕获静态值（有风险：运行目标的 <clinit>）
run-cli.cmd --dynamic app_obf.jar app_clean.jar

# 添加分析依赖（解释器应解析的父类/库辅助类，如共享 jar 或类目录，不写入输出）
run-cli.cmd --lib libs/shared.jar app_obf.jar app_clean.jar
```

### GUI

`run-cli.cmd --gui` 从**单个 jar**（CLI + GUI 合一，full-asm 仍按上文外接）打开
同一个 Compose Desktop 窗口：输入/输出选择器、语言选择器、
"从 SourceFile 还原类名"与"动态捕获静态值"两个可选复选框、状态栏与双语标签。

## 架构

```
┌─────────────────────────────────────────────────────────────┐
│ com.fulljdeobf                                              │
│  Main / Entry         CLI + Compose GUI (merged jar)         │
│  Deobfuscator         流水线引擎（共享解释器、CFG 解释器、    │
│                        每轮全类固定点，--transform 选择器）   │
│  transform/           StringDecryptor —— 全局折叠           │
│   StringDecryptor       · foldStatics   （跨类）             │
│                         · foldCallSites （常量参数）         │
│                         · foldMethodCalls（解释观察者）      │
│  ControlFlowDeobfuscator  不透明谓词/常量 switch/不可达块    │
│                          消除/跳转串接/冗余 GOTO·NOP         │
│  ArithmeticSimplifier     常量折叠/恒等/强度削减/往返转换    │
│  vm/Interpreter       静态 JVM 解释器                        │
│    · jvmDelegate      反射原生语义（DES 等）                 │
│    · CallObserver     方法级结果观察                         │
│  vm/CfgInterpreter    指令级 CFG 抽象解释（worklist + meet + │
│                       widening；逐指令可达/常量/分支/switch）│
│  vm/AbsVal            抽象值格（验证类型 + 常量合并）        │
│  vm/Cfg               基本块 CFG（标签/跳转/异常边/leader）  │
│  vm/ConstEval         调用点参数常量追踪                     │
│  vm/Value             抽象值格                               │
├─────────────────────────────────────────────────────────────┤
│ com.fullasm  （外接，Unlicense —— 运行时提供）                │
│  ClassParser / ClassWriter / ClassNode —— 字节精确 IR        │
└─────────────────────────────────────────────────────────────┘
```

`Deobfuscator` 持有 `Interpreter`（带 `callCache`）与 `CfgInterpreter`（共享同一
JVM 模拟会话），使所有 transformer 共享一次 JVM 模拟会话，并在**每类每轮**上
反复运行三套 transformer 直至固定点——因为每个 transformer 都会为其它 transformer
暴露新的常量代码。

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
- **`jsr`/`ret` 传统子例程方法跳过**：CFG 抽象解释无法可靠建模旧式子例程，含
  `JSR`/`RET` 的方法不做控制流变换（字符串折叠仍照常）。
- **帧裁剪而非全量重算**：存活块保留原 StackMapTable 帧（旧帧是汇合类型，
  剩下的入边类型只会更具体，故依然有效）；仅删除不可达块对应的帧并清理引用
  已删除标签的行号/局部变量/异常表条目。
- **重复的 `RuntimeInvisibleTypeAnnotations`**：极少数类携带重复的该属性；它们被
  原样保留并按原样重新写出。
- **SourceFile 类名还原默认关闭**：只有显式传入 `--sourcefile-classes`（或勾选
  GUI 复选框）时才还原类名，其余情况原样保留。
- **乱码字符串不折叠**：折叠结果若大部分是控制字符，视为垃圾并留在原位。
- 这是一个**静态**工具：它解密可证为常量的内容。真正依赖运行时输入的字符串会
  （正确地）留在原位。

## 深度分析

[JAR 混淆深度分析（v1.4）](docs/jar-obfuscation-analysis.md) —— 对 Zelix
KlassMaster 最新版「最高强度 + 排除字符串加密」混淆产物做逐项拆解，展示
`CfgInterpreter` 的指令级解释如何在真实混淆上发现并折叠不透明谓词、不可达块、
常量 switch 与算术壳，附可复现的命令与前后对比。

## 许可证

[Unlicense](LICENSE) —— 贡献至公有领域。你可自由复制、修改、发布、使用、销售或
分发，是否署名皆可。
