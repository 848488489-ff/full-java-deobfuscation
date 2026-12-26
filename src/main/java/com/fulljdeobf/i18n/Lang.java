package com.fulljdeobf.i18n;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Minimal bilingual (English / Chinese) message catalog.
 *
 * <p>Three modes, matching the convention used by the sibling
 * {@code mcpack-deobfuscator} project: {@link Mode#AUTO} resolves from the
 * system default locale (Chinese locale → Chinese, otherwise English),
 * {@link Mode#EN} forces English, {@link Mode#ZH} forces Chinese. {@code AUTO}
 * is the default. Messages are resolved on every call so the running UI can be
 * switched at runtime.
 */
public final class Lang {

    /** Language mode. */
    public enum Mode {
        /** Follow the system default locale (Chinese → Chinese, else English). */
        AUTO,
        /** Force English. */
        EN,
        /** Force Chinese. */
        ZH;
    }

    private static final Map<String, String[]> MSG = new HashMap<String, String[]>();

    static {
        // {English, Chinese}
        MSG.put("app.title", new String[]{"Full Java Deobfuscation", "全 Java 反混淆"});
        MSG.put("usage", new String[]{
                "Usage: java -jar full-java-deobfuscation-<v>.jar [options] <input> <output>",
                "用法：java -jar full-java-deobfuscation-<v>.jar [选项] <输入> <输出>"});
        MSG.put("opt.lang", new String[]{"  --lang auto|chinese|english  select output language (default: auto)",
                "  --lang auto|chinese|english  选择输出语言（默认：auto）"});
        MSG.put("opt.gui", new String[]{"  --gui                    print how to launch the Compose GUI",
                "  --gui                    提示如何启动 Compose 图形界面"});
        MSG.put("opt.gui.jar", new String[]{
                "the GUI is a separate jar: java -jar full-java-deobfuscation-gui-<v>.jar",
                "图形界面是独立 jar：java -jar full-java-deobfuscation-gui-<v>.jar"});
        MSG.put("opt.transform", new String[]{"  --transform strings|flow|arith|all  select transformers (default: all)",
                "  --transform strings|flow|arith|all  选择 transformer（默认：全部）"});
        MSG.put("opt.sourcefile", new String[]{"  --sourcefile-classes     restore class names from SourceFile (opt-in)",
                "  --sourcefile-classes     从 SourceFile 还原类名（可选开启）"});
        MSG.put("opt.dynamic", new String[]{"  --dynamic                capture static values by running the target (risky)",
                "  --dynamic                动态捕获静态值（有风险：运行目标的 <clinit>）"});
        MSG.put("opt.asm", new String[]{"  --asm-lib <path>         use the real ASM library from <path> (external, not bundled)",
                "  --asm-lib <路径>         从 <路径> 使用真 ASM 库（外部提供，不内置）"});
        MSG.put("opt.lib", new String[]{"  --lib <path>             add an analysis dependency (jar/dir/class; repeatable, not written to output)",
                "  --lib <路径>             添加分析依赖（jar/目录/class，可重复，不写入输出）"});
        MSG.put("lib.jar", new String[]{"lib jar: ", "依赖 jar："});
        MSG.put("lib.dir", new String[]{"lib dir: ", "依赖目录："});
        MSG.put("lib.class", new String[]{"lib class: ", "依赖类："});
        MSG.put("lib.loaded", new String[]{"analysis dependency classes loaded: ", "已加载分析依赖类："});
        MSG.put("input.jar", new String[]{"input: ", "输入："});
        MSG.put("input.dir", new String[]{"input directory: ", "输入目录："});
        MSG.put("input.class", new String[]{"input class: ", "输入类："});
        MSG.put("output.jar", new String[]{"output: ", "输出："});
        MSG.put("parsed", new String[]{"parsed ", "已解析 "});
        MSG.put("classes", new String[]{" classes", " 个类"});
        MSG.put("string.rewrites", new String[]{"string/constant rewrites: ", "字符串/常量重写："});
        MSG.put("flow.rewrites", new String[]{"control-flow rewrites: ", "控制流重写："});
        MSG.put("opaque.folded", new String[]{"opaque predicates folded: ", "不透明谓词折叠："});
        MSG.put("switch.folded", new String[]{"constant switches folded: ", "常量 switch 折叠："});
        MSG.put("dead.blocks", new String[]{"unreachable blocks removed: ", "不可达块移除："});
        MSG.put("jumps.threaded", new String[]{"jumps threaded: ", "跳转串接："});
        MSG.put("redundant.removed", new String[]{"redundant gotos/nops removed: ", "冗余 GOTO/NOP 移除："});
        MSG.put("arith.rewrites", new String[]{"arithmetic rewrites: ", "算术重写："});
        MSG.put("arith.folded", new String[]{"constants folded: ", "常量折叠："});
        MSG.put("arith.algebraic", new String[]{"algebraic simplifications: ", "代数化简："});
        MSG.put("classes.changed", new String[]{"classes changed: ", "发生变化的类："});
        MSG.put("sourcefile.applied", new String[]{"source-file attributes applied: ", "源文件属性已应用："});
        MSG.put("classes.renamed", new String[]{"classes renamed from SourceFile: ", "由 SourceFile 还原的类名："});
        MSG.put("dynamic.captured", new String[]{"dynamic static captures: ", "动态静态值捕获："});
        MSG.put("indy.captured", new String[]{"bootstrap captures: ", "引导捕获："});
        MSG.put("indy.folded", new String[]{"invokedynamic folded: ", "动态调用折叠："});
        MSG.put("indy.strings", new String[]{"  strings recovered: ", "  字符串恢复："});
        MSG.put("indy.ints", new String[]{"  ints recovered: ", "  整数恢复："});
        MSG.put("indy.longs", new String[]{"  longs recovered: ", "  长整数恢复："});
        MSG.put("indy.arrays", new String[]{"  arrays recovered: ", "  数组恢复："});
        MSG.put("indy.bootstrap", new String[]{"  bootstrap constants resolved: ", "  引导常量解析："});
        MSG.put("done", new String[]{"done", "完成"});
        MSG.put("no.input", new String[]{"no input given", "未提供输入"});
        MSG.put("bad.input", new String[]{"input not found: ", "输入不存在："});
        MSG.put("unsupported.input", new String[]{"unsupported input (expected .jar or directory): ",
                "不支持的输入（应为 .jar 或目录）："});
        MSG.put("gui.title", new String[]{"Full Java Deobfuscation", "全 Java 反混淆"});
        MSG.put("gui.input", new String[]{"Input (jar/dir/class):", "输入（jar/目录/类）："});
        MSG.put("gui.output", new String[]{"Output:", "输出："});
        MSG.put("gui.lang", new String[]{"Language:", "语言："});
        MSG.put("gui.go", new String[]{"Deobfuscate", "反混淆"});
        MSG.put("gui.sourcefile", new String[]{"Restore class names from SourceFile",
                "从 SourceFile 还原类名"});
        MSG.put("gui.choose", new String[]{"Browse…", "浏览…"});
        MSG.put("gui.progress", new String[]{"working…", "处理中…"});
    }

    private final Mode mode;

    private Lang(Mode mode) {
        this.mode = mode;
    }

    /** Build a Lang from a CLI/GUI flag. {@code null}, "auto", or unknown → AUTO. */
    public static Lang detect(String langFlag) {
        if (langFlag == null) {
            // Default is English. `--lang chinese` / `--lang auto` opt out.
            return new Lang(Mode.EN);
        }
        if (langFlag.equalsIgnoreCase("chinese")
                || langFlag.equalsIgnoreCase("zh")
                || langFlag.equalsIgnoreCase("zh-cn")) {
            return new Lang(Mode.ZH);
        }
        if (langFlag.equalsIgnoreCase("english")
                || langFlag.equalsIgnoreCase("en")) {
            return new Lang(Mode.EN);
        }
        return new Lang(Mode.AUTO);
    }

    /** The raw mode (may be AUTO). */
    public Mode mode() {
        return mode;
    }

    /** Resolve AUTO against the system default locale into a concrete mode. */
    public Mode resolved() {
        if (mode == Mode.AUTO) {
            String l = Locale.getDefault().getLanguage();
            return (l != null && l.toLowerCase(Locale.ROOT).startsWith("zh"))
                    ? Mode.ZH : Mode.EN;
        }
        return mode;
    }

    public boolean zh() {
        return resolved() == Mode.ZH;
    }

    public String t(String key) {
        String[] p = MSG.get(key);
        if (p == null) {
            return key;
        }
        return zh() ? p[1] : p[0];
    }
}
