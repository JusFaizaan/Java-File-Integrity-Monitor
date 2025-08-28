import java.awt.*;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.File;
import java.io.IOException;
import java.nio.file.*;
import javax.swing.*;
import javax.swing.border.EmptyBorder;

public class FileIntegrityMonitorGUI extends JFrame {

    private JTextField dirField;
    private JTextField baselineField;
    private JTextArea logArea;
    private JButton btnInit, btnVerify, btnStart, btnStop, btnClear;
    private JLabel statusLabel;

    private volatile Thread watchThread;
    private volatile FileIntegrityMonitor fim;

    public FileIntegrityMonitorGUI() {
        super("File Integrity Monitor");

        try {
            UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
        } catch (Exception ignore) {}

        setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
        setLayout(new BorderLayout(8, 8));
        ((JComponent) getContentPane()).setBorder(new EmptyBorder(8, 8, 8, 8));

        // Top: inputs
        JPanel top = new JPanel(new GridBagLayout());
        GridBagConstraints c = new GridBagConstraints();
        c.insets = new Insets(4,4,4,4);
        c.fill = GridBagConstraints.HORIZONTAL;
        c.gridy = 0;

        // Directory row
        c.gridx = 0; c.weightx = 0; top.add(new JLabel("Directory:"), c);
        dirField = new JTextField(System.getProperty("user.home"));
        c.gridx = 1; c.weightx = 1; top.add(dirField, c);
        JButton browseDir = new JButton("Browse…");
        browseDir.addActionListener(e -> chooseDirectory());
        c.gridx = 2; c.weightx = 0; top.add(browseDir, c);

        // Baseline row
        c.gridy++;
        c.gridx = 0; c.weightx = 0; top.add(new JLabel("Baseline file:"), c);
        baselineField = new JTextField(Paths.get(System.getProperty("user.home"), ".fim-baseline.tsv").toString());
        c.gridx = 1; c.weightx = 1; top.add(baselineField, c);
        JButton browseBase = new JButton("Browse…");
        browseBase.addActionListener(e -> chooseBaseline());
        c.gridx = 2; c.weightx = 0; top.add(browseBase, c);

        add(top, BorderLayout.NORTH);

        // Center: log
        logArea = new JTextArea();
        logArea.setEditable(false);
        logArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        JScrollPane scroll = new JScrollPane(logArea);
        add(scroll, BorderLayout.CENTER);

        // Buttons
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.LEFT));
        btnInit = new JButton("Init Baseline");
        btnInit.addActionListener(e -> runOneShot(() -> {
            try {
                FileIntegrityMonitor m = createMonitorFromInputs();
                m.initBaseline();
            } catch (Exception ex) {
                appendLog("[ERR] " + ex.getMessage());
            }
        }));

        btnVerify = new JButton("Verify Once");
        btnVerify.addActionListener(e -> runOneShot(() -> {
            try {
                FileIntegrityMonitor m = createMonitorFromInputs();
                m.verifyOnce();
            } catch (Exception ex) {
                appendLog("[ERR] " + ex.getMessage());
            }
        }));

        btnStart = new JButton("Start Watching");
        btnStart.addActionListener(e -> startWatching());

        btnStop = new JButton("Stop Watching");
        btnStop.setEnabled(false);
        btnStop.addActionListener(e -> stopWatching());

        btnClear = new JButton("Clear Log");
        btnClear.addActionListener(e -> logArea.setText(""));

        buttons.add(btnInit);
        buttons.add(btnVerify);
        buttons.add(btnStart);
        buttons.add(btnStop);
        buttons.add(btnClear);

        // Bottom bar: buttons (left) + status (right)
        statusLabel = new JLabel("Idle");
        JPanel bottom = new JPanel(new BorderLayout());
        bottom.add(buttons, BorderLayout.WEST);
        bottom.add(statusLabel, BorderLayout.EAST);
        add(bottom, BorderLayout.SOUTH);

        addWindowListener(new WindowAdapter() {
            @Override public void windowClosing(WindowEvent e) {
                stopWatching();
            }
        });

        setSize(900, 600);
        setLocationRelativeTo(null);
    }

    private void chooseDirectory() {
        JFileChooser fc = new JFileChooser(dirField.getText());
        fc.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        if (fc.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
            File f = fc.getSelectedFile();
            if (f != null) dirField.setText(f.getAbsolutePath());
        }
    }

    private void chooseBaseline() {
        JFileChooser fc = new JFileChooser(baselineField.getText());
        fc.setFileSelectionMode(JFileChooser.FILES_ONLY);
        if (fc.showSaveDialog(this) == JFileChooser.APPROVE_OPTION) {
            File f = fc.getSelectedFile();
            if (f != null) baselineField.setText(f.getAbsolutePath());
        }
    }

    private void runOneShot(Runnable task) {
        setControlsEnabled(false);
        new Thread(() -> {
            try {
                task.run();
            } finally {
                SwingUtilities.invokeLater(() -> setControlsEnabled(true));
            }
        }, "FIM-OneShot").start();
    }

    private FileIntegrityMonitor createMonitorFromInputs() throws IOException {
        Path dir = Paths.get(dirField.getText()).toAbsolutePath().normalize();
        if (!Files.exists(dir) || !Files.isDirectory(dir)) {
            throw new IOException("Directory does not exist or is not a folder: " + dir);
        }
        Path baseline = Paths.get(baselineField.getText()).toAbsolutePath().normalize();
        FileIntegrityMonitor m = new FileIntegrityMonitor(dir, baseline);
        m.setLoggers(this::appendLog, this::appendLog);
        return m;
    }

    private void startWatching() {
        if (watchThread != null && watchThread.isAlive()) return;
        setControlsEnabled(false);
        btnStop.setEnabled(true);
        statusLabel.setText("Watching…");

        try {
            fim = createMonitorFromInputs();
        } catch (IOException ex) {
            appendLog("[ERR] " + ex.getMessage());
            setControlsEnabled(true);
            btnStop.setEnabled(false);
            statusLabel.setText("Idle");
            return;
        }

        watchThread = new Thread(() -> {
            try {
                fim.watch();
            } catch (IOException e) {
                appendLog("[ERR] " + e.getMessage());
            } finally {
                SwingUtilities.invokeLater(() -> {
                    setControlsEnabled(true);
                    btnStop.setEnabled(false);
                    statusLabel.setText("Idle");
                });
            }
        }, "FIM-Watch");
        watchThread.start();
    }

    private void stopWatching() {
        if (fim != null) {
            fim.stopWatching();
            appendLog("Stopped watching.");
        }
    }

    private void setControlsEnabled(boolean enabled) {
        btnInit.setEnabled(enabled);
        btnVerify.setEnabled(enabled);
        btnStart.setEnabled(enabled);
    }

    private void appendLog(String line) {
        SwingUtilities.invokeLater(() -> {
            logArea.append(line + "\n");
            logArea.setCaretPosition(logArea.getDocument().getLength());
        });
    }

    public static void main(String[] args) {
        SwingUtilities.invokeLater(() -> new FileIntegrityMonitorGUI().setVisible(true));
    }
}
