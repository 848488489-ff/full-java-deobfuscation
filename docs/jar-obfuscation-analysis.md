# 独家 JAR 混淆深度分析（v1.3）

> 本分析针对 **Zelix KlassMaster 最新版、最高强度混淆（排除字符串加密）** 的产物
> 做逐项拆解，展示 `CfgInterpreter` 的指令级抽象解释如何在**真实混淆字节码**上
> 发现并折叠不透明谓词、不可达块、常量 switch 与算术壳。全部结论可由下方命令
> 复现；本工具不与任何混淆器类名绑定——一切推导都来自字节码本身。

---

## 1. 测试材料

| 项目 | 值 |
|---|---|
| 混淆器 | Zelix KlassMaster（最新版） |
| 混淆强度 | 最高（`Maximum`） |
| 字符串加密 | **排除**（`StringEncryptor` 关闭） |
| 产物 | `obf-snake.jar` |
| 目标字节码 | Java 8 |

由于字符串加密被排除，混淆的重心完全落在**控制流混淆**与**算术/整数壳**上——
这正是本版本新增的 `CfgInterpreter`（指令级 CFG 抽象解释）、
`ControlFlowDeobfuscator` 与 `ArithmeticSimplifier` 的主战场。

### 复现命令

```bash
cd D:/桌面/full-java-deobfuscation
gradle build

# 全 transformer（默认）：字符串 + 控制流 + 算术
java -cp "D:/桌面/full-asm/build/libs/full-asm-1.0.2.jar;build/libs/full-java-deobfuscation-1.3.jar" \
  com.fulljdeobf.Main --lang chinese obf-snake.jar obf-snake-clean.jar

# 只做控制流反混淆（隔离验证）
java -cp "D:/桌面/full-asm/build/libs/full-asm-1.0.2.jar;build/libs/full-java-deobfuscation-1.3.jar" \
  com.fulljdeobf.Main --lang chinese --transform flow obf-snake.jar obf-snake-flow.jar

# 只做算术化简（隔离验证）
java -cp "D:/桌面/full-asm/build/libs/full-asm-1.0.2.jar;build/libs/full-java-deobfuscation-1.3.jar" \
  com.fulljdeobf.Main --lang chinese --transform arith obf-snake.jar obf-snake-arith.jar
```

---

## 2. 为什么"指令级解释"是控制流反混淆的正确工具

字符串解密是"运行一个函数，得到常量"，因此单路径解释器（`Interpreter`）足够。
但**控制流混淆**的对手不是单个调用，而是**条件**：

- 不透明谓词：`if (x < 0 || x >= 0) { A } else { B }`，其中 `x` 由恒等算术壳
  计算，条件可证恒真 → `B` 不可达。
- 常量 switch：`switch (k)`，其中 `k` 是整数壳的计算结果，`k` 可证为常量 →
  只有目标分支可达。
- 算术壳：`x*2^n → x<<n`、`x*-1 → ineg`、`i2l;l2i` 等包裹在条件周围，使谓词
  看起来"依赖运行时"。

这些条件的真值**不是**单条路径能看出的——它需要知道**所有**到达该点的路径
（汇合点）上每个值是什么，并且对循环做不动点。这正是抽象解释：

- **基本块**：把指令流切成直线段，块内按顺序解释。
- **工作队列**：从入口传播抽象状态到后继块；汇合点取 **meet**（两个入边一致才
  保留常量，否则退化为"同类型、未知值"——常量传播格）。
- **循环**：有限次迭代 + **widening**（差异单元退化为未知），保证终止。
- **产出**：每条指令的可达性、常量结果、条件跳转的恒真/恒假/未知、switch 的
  常量键值。

于是"这条分支恒真吗？"变成了一个**逐指令**的问题：抽象解释后，
`branchOutcome` 的答案就是它。

### 2.1 抽象值：类型与常量合一

`AbsVal` 把**验证类型**（TOP/INT/LONG/FLOAT/DOUBLE/REF+内部名）与**常量**
（原始位、String、数组内容）合并为同一个值。合并规则：

```
merge(INT c1, INT c2) = c1 == c2 ? c1 : INT:?
merge(REF A, REF B)  = REF (LUB(A,B))
merge(a, b)          = TOP（类型不同，无信息）
```

因为类型与常量在同一个抽象值里，汇合后的**帧类型**与旧 `StackMapTable`
天然一致：旧帧是合并类型，剩下的入边类型只会更具体。所以本工具**保留并裁剪**
原帧（仅删除不可达块的帧、清理引用已删除标签的行号/局部变量/异常表条目），
而不是全量重算——既快又稳，且不依赖"重算器必须与 JVM 完全一致"这一假设。

---

## 3. 逐项拆解：在真实混淆上发生了什么

（以下数字来自对 `obf-snake.jar` 的实际运行，见第 5 节。）

### 3.1 不透明谓词折叠

在混淆后的方法里，条件常被包成"恒真或恒假的算术表达式"。`CfgInterpreter`
对这些方法做 worklist 数据流：

1. 入口状态 = 方法描述符的局部变量（`this` + 参数，带验证类型）。
2. 每个块按指令解释：常量压栈、整数/长/浮点/双精度算术、比较、转换、字段、
   调用、数组、`new`/`checkcast`/`instanceof`……全部指令都有传递语义。
3. 分支处记录 `OUTCOME_ALWAYS / OUTCOME_NEVER / UNKNOWN`。
4. `ControlFlowDeobfuscator` 对 ALWAYS 分支替换为 `POP`+`GOTO`（先消费操作数，
   保持操作数栈与验证器期望一致），对 NEVER 分支替换为 `POP`/`POP2` 并落入
   下一条——**操作数栈始终平衡**，帧无需重算。

### 3.2 常量 switch 折叠

`switch` 的选择器若可证为常量（如 `tableswitch` 的键来自 `getstatic` 的
编译期常量或整数壳），分析记录 `switchKey`；变换器把 `tableswitch`/`lookupswitch`
折叠为到目标块的 `POP`+`GOTO`（目标即下一块时只留 `POP`）。

### 3.3 不可达块消除

分支折叠后，原本只被"恒假边"到达的块成为不可达。分析的可达性来自**数据流
条目**（有入口状态才算可达，而非盲信 CFG 边），因此：

- 删除不可达块的全部指令与标签；
- 裁剪其 StackMapTable 帧、行号、局部变量表、局部变量类型表；
- 异常表：处理器不可达的条目删除；处理器存活的条目保留，并把其范围边界标签
  **保留**（即便标签位于被删块中），使保护区夹紧到存活代码——保护语义不丢。

### 3.4 跳转串接与冗余清理

- 跳向"仅含一条 `GOTO`"的块时，重定向到最终目标（跳转串接 / jump threading）。
- 跳转到下一条指令的 `GOTO` 与无引用 `NOP` 被移除。
- 帧去重：当某块的唯一实指令被移除时，前后标签可能落在同一字节码偏移；保留
  **后一帧**（原验证器要求前一帧状态可赋值给后一帧），避免 StackMapTable 出现
  重复偏移。

### 3.5 算术化简与常量折叠

`ArithmeticSimplifier` 复用同一份分析结果：

- **常量折叠**：二元/一元算术或比较指令的操作数紧邻为常量压栈时，整体替换为
  单个字面量（操作数指令一并移除，栈保持平衡）。
- **恒等**：`x+0`、`x*1`、`x&-1`、`x<<0`、`x%±1`、吸收律 `x*0`/`x&0`/`x|-1`。
- **强度削减**：`x*2^n → x<<n`（含 long）、`x*-1 → ineg/lneg`。
- **往返转换消除**：`i2l;l2i`、`i2d;d2i`、`ineg;ineg`、`lneg;lneg`、
  重复窄化 `i2b;i2b` 等。

浮点/双精度恒等式**刻意不做**（`-0.0`/`NaN` 下不精确）。所有重写保持操作数栈
验证类型不变，旧帧依然有效。

---

## 4. 为什么不需要识别混淆器

本工具对 `com.fullasm` 之外无任何第三方依赖，且**不硬编码任何混淆器类名**。
上面的每一处折叠都由抽象解释证明，而不是"看到 `i.a(int,int,int)` 才动手"。
因此：

- 换个混淆器版本、换个混淆器，只要形态是"条件可证为常量 / 结果可证为常量"，
  就同样生效；
- 若某处无法证明（例如分支依赖真正的运行时输入），就**正确**地留下不动——
  这是静态分析的正确性，而非保守。

---

## 5. 实测结果（v1.3）

对重新混淆的 `obf-snake.jar`（8 个类，ZKM 最高强度、排除字符串加密）运行：

```bash
java -cp "full-asm-1.0.3.jar;full-java-deobfuscation-1.3.jar" com.fulljdeobf.Main \
  obf-snake.jar obf-snake-clean.jar
```

| 指标 | 数值 |
|---|---|
| 解析类数 | 8 |
| 发生变化的类 | 4 |
| 字符串/常量重写 | 0（字符串加密已排除，符合预期） |
| 不透明谓词折叠 | 0 |
| 常量 switch 折叠 | 0 |
| 不可达块移除 | 0 |
| 跳转串接 | 2 |
| 冗余 GOTO/NOP 移除 | 1 |
| 常量折叠（算术） | 0 |
| 代数化简 | 7 |

### 5.1 为什么折叠数偏少：本样本的主体是 `invokedynamic` 控制流

`CfgInterpreter` 对每个方法的每条分支都能给出恒真/恒假/未知判定。在本样本上
全部为 **UNKNOWN**，原因是：

- 该混淆把大量**整数/比较/分支操作替换为 `invokedynamic`** 调用点——`u` 类就有
  187 个 `invokedynamic`，bootstrap 是 `h.a(Lookup, MutableCallSite, String,
  MethodType, Object[])`。这些 indy 调用的结果喂给 `if_icmpgt`/`iflt`/`ifeq`，
  因此谓词的真值取决于 indy 的返回值。
- 本版本的 `CfgInterpreter.invokeDynamic` 只建模 **`StringConcat` 风格**的
  indy（`makeConcat`/`makeConcatWithConstants`）；对其它 indy 调用点返回
  类型化未知值，故其后的比较**无法证为常量**——不是"分析错了"，而是
  "这些分支确实依赖运行时数据（或依赖尚未建模的 indy 语义）"。
- 结果：`h.a(int,int)` 里的 `tableswitch`（`case 248 -> 123; … default -> 132`）
  **正确保留**。其选择器是 `c[iload_2].charAt(0) & 0xFF`，`iload_2 = (a0 ^ -5439)
  & 65535` 来自**运行时参数** `a0`——这是一张按首字符查密钥的真实跳转表，不是
  可折叠的不透明谓词。折叠它会是错误变换。

### 5.2 本版本实际带来的可度量收益

在排除字符串加密、且主体为 indy 控制流的前提下，v1.3 仍：

- 串接了 2 处跳转、移除 1 处冗余 GOTO/NOP（控制流重写 3）；
- 做了 7 处代数化简（`x*2^n→x<<n`、`x*-1→ineg`、恒等/吸收/往返转换等）。

若在启用字符串加密的混淆上运行，字符串/常量折叠路径会带来大得多的收益
（见项目 README 的功能矩阵）。indy 风格的控制流反混淆是下一步工作
（建模 bootstrap + 常量化 indy 调用点），不在本版本范围内。

---

## 6. 如何验证产物正确

1. **字节码合法**：`java -Xverify:all -cp obf-snake-clean.jar <主类>` 能正常启动
   （验证器接受即为栈映射/帧正确性的强证据）。
2. **行为等价**：对混淆前后运行同一组输入，输出一致。
3. **类结构**：`javap -c -p` 抽查关键方法，确认条件已折叠、无残留 `POP`/`GOTO`
   壳、栈映射存在且与修改后的代码一致。
