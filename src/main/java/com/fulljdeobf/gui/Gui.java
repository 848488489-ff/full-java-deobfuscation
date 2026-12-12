package com.fulljdeobf.gui;

import com.fullasm.classfile.ClassNode;
import com.fullasm.classfile.ClassParser;
import com.fullasm.classfile.ClassWriter;
import com.fulljdeobf.Deobfuscator;
import com.fulljdeobf.i18n.Lang;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.SwingWorker;
import javax.swing.WindowConstants;
import java.awt.BorderLayout;
import java.awt.FileDialog;
import java.awt.FlowLayout;
import java.awt.Frame;
import java.awt.GridLayout;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * A small Swing GUI front-end for the deobfuscator. Runs the pipeline on a
 * background worker so the UI stays responsive; progress is shown in a
 * text area.
 */
public final class Gui {

    private Gui() {
    }

    public static void launch(final Lang L) {
        final JFrame frame = new JFrame(L.t("gui.title"));
        JPanel main = new JPanel(new BorderLayout(8, 8));
        main.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));

        JPanel top = new JPanel(new GridLayout(2, 1, 4, 4));
        final JTextField input = new JTextField();
        final JTextField output = new JTextField();
        JPanel inRow = new JPanel(new BorderLayout(4, 0));
        inRow.add(new JLabel(L.t("gui.input")), BorderLayout.WEST);
        inRow.add(input, BorderLayout.CENTER);
        JButton inBrowse = new JButton(L.t("gui.choose"));
        inRow.add(inBrowse, BorderLayout.EAST);
        JPanel outRow = new JPanel(new BorderLayout(4, 0));
        outRow.add(new JLabel(L.t("gui.output")), BorderLayout.WEST);
        outRow.add(output, BorderLayout.CENTER);
        JButton outBrowse = new JButton(L.t("gui.choose"));
        outRow.add(outBrowse, BorderLayout.EAST);
        top.add(inRow);
        top.add(outRow);

        JPanel actions = new JPanel(new FlowLayout(FlowLayout.LEFT));
        JButton go = new JButton(L.t("gui.go"));
        final JProgressBar bar = new JProgressBar();
        bar.setIndeterminate(true);
        bar.setVisible(false);
        actions.add(go);
        actions.add(bar);

        final JTextArea log = new JTextArea();
        log.setEditable(false);
        log.setFont(new java.awt.Font(java.awt.Font.MONOSPACED, java.awt.Font.PLAIN, 12));
        JScrollPane scroll = new JScrollPane(log);

        main.add(top, BorderLayout.NORTH);
        main.add(actions, BorderLayout.CENTER);
        main.add(scroll, BorderLayout.SOUTH);

        inBrowse.addActionListener(e -> choose(input, false, L.t("gui.input")));
        outBrowse.addActionListener(e -> choose(output, true, L.t("gui.output")));
        go.addActionListener(e -> {
            String in = input.getText().trim();
            String out = output.getText().trim();
            if (in.isEmpty() || out.isEmpty()) {
                return;
            }
            go.setEnabled(false);
            bar.setVisible(true);
            log.append(L.t("gui.progress") + "\n");
            new SwingWorker<Void, Void>() {
                @Override
                protected Void doInBackground() throws Exception {
                    Map<String, ClassNode> classes = new LinkedHashMap<String, ClassNode>();
                    Map<String, byte[]> resources = new LinkedHashMap<String, byte[]>();
                    File f = new File(in);
                    if (f.isDirectory()) {
                        readDir(f, f, classes, resources);
                    } else {
                        readJar(f, classes, resources);
                    }
                    log.append(L.t("parsed") + classes.size() + L.t("classes") + "\n");
                    Deobfuscator d = new Deobfuscator(classes);
                    d.run();
                    log.append(L.t("string.rewrites") + d.stringRewrites + "\n");
                    File of = new File(out);
                    if (f.isDirectory() || out.endsWith(".class")) {
                        for (Map.Entry<String, ClassNode> e : classes.entrySet()) {
                            Path p = Paths.get(of.getAbsolutePath(), e.getKey() + ".class");
                            Files.createDirectories(p.getParent());
                            Files.write(p, ClassWriter.write(e.getValue()));
                        }
                    } else {
                        try (ZipOutputStream zos = new ZipOutputStream(
                                new java.io.FileOutputStream(of))) {
                            for (Map.Entry<String, byte[]> r : resources.entrySet()) {
                                zos.putNextEntry(new ZipEntry(r.getKey()));
                                zos.write(r.getValue());
                                zos.closeEntry();
                            }
                            for (Map.Entry<String, ClassNode> e : classes.entrySet()) {
                                zos.putNextEntry(new ZipEntry(e.getKey() + ".class"));
                                zos.write(ClassWriter.write(e.getValue()));
                                zos.closeEntry();
                            }
                        }
                    }
                    log.append(L.t("output.jar") + of.getAbsolutePath() + "\n");
                    log.append(L.t("done") + "\n");
                    return null;
                }

                @Override
                protected void done() {
                    go.setEnabled(true);
                    bar.setVisible(false);
                }
            }.execute();
        });

        frame.setContentPane(main);
        frame.setSize(680, 460);
        frame.setLocationRelativeTo(null);
        frame.setDefaultCloseOperation(WindowConstants.EXIT_ON_CLOSE);
        frame.setVisible(true);
    }

    /** Open the OS-native file dialog (AWT FileDialog, not a Swing widget). */
    private static void choose(final JTextField field, boolean save, String title) {
        FileDialog fd = new FileDialog((Frame) null, title,
                save ? FileDialog.SAVE : FileDialog.LOAD);
        fd.setVisible(true);
        String dir = fd.getDirectory();
        String file = fd.getFile();
        if (file != null) {
            field.setText(new File(dir, file).getAbsolutePath());
        }
    }

    private static void readJar(File jar, Map<String, ClassNode> classes,
                                Map<String, byte[]> resources) throws Exception {
        try (ZipFile zf = new ZipFile(jar)) {
            java.util.Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (e.isDirectory()) {
                    continue;
                }
                byte[] data = readAll(zf.getInputStream(e));
                if (e.getName().endsWith(".class")) {
                    classes.put(e.getName().substring(0, e.getName().length() - 6),
                            ClassParser.parse(data));
                } else {
                    resources.put(e.getName(), data);
                }
            }
        }
    }

    private static void readDir(File base, File f, Map<String, ClassNode> classes,
                                Map<String, byte[]> resources) throws Exception {
        File[] kids = f.listFiles();
        if (kids == null) {
            return;
        }
        for (File k : kids) {
            String rel = base.toPath().relativize(k.toPath()).toString().replace('\\', '/');
            if (k.isDirectory()) {
                readDir(base, k, classes, resources);
            } else if (rel.endsWith(".class")) {
                classes.put(rel.substring(0, rel.length() - 6),
                        ClassParser.parse(Files.readAllBytes(k.toPath())));
            } else {
                resources.put(rel, Files.readAllBytes(k.toPath()));
            }
        }
    }

    private static byte[] readAll(java.io.InputStream in) throws Exception {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }
}
