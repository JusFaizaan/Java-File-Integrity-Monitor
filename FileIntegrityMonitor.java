import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.DigestInputStream;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

import static java.nio.file.StandardWatchEventKinds.*;

public class FileIntegrityMonitor {

    private final Path root;
    private final Path baselineFile;
    private final Map<String, String> baseline = new ConcurrentHashMap<>();
    private final Map<WatchKey, Path> watchKeys = new ConcurrentHashMap<>();

    private volatile boolean running = false;
    private WatchService watchService;

    private Consumer<String> outLog = System.out::println;
    private Consumer<String> errLog = s -> System.err.println(s);

    public FileIntegrityMonitor(Path root, Path baselineFile) {
        this.root = root.toAbsolutePath().normalize();
        this.baselineFile = baselineFile.toAbsolutePath().normalize();
    }

    public void setLoggers(Consumer<String> out, Consumer<String> err) {
        if (out != null) this.outLog = out;
        if (err != null) this.errLog = err;
    }

    private void info(String msg)  { outLog.accept(msg); }
    private void error(String msg) { errLog.accept(msg); }

    // Public API
    public void initBaseline() throws IOException {
        baseline.clear();
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (attrs.isRegularFile() && !isBaselineFile(file)) {
                    try {
                        String rel = root.relativize(file).toString();
                        baseline.put(rel, sha256Hex(file));
                    } catch (Exception e) {
                        error("Hash error: " + file + " -> " + e.getMessage());
                    }
                }
                return FileVisitResult.CONTINUE;
            }
        });
        saveBaseline();
        info("Baseline created for " + baseline.size() + " files.");
    }

    public void verifyOnce() throws IOException {
        loadBaselineIfPresent();
        final Set<String> seen = new HashSet<>();

        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (attrs.isRegularFile() && !isBaselineFile(file)) {
                    try {
                        String rel = root.relativize(file).toString();
                        String current = sha256Hex(file);
                        seen.add(rel);
                        String expected = baseline.get(rel);
                        if (expected == null) {
                            info("[NEW]      " + rel);
                        } else if (!expected.equals(current)) {
                            info("[MODIFIED] " + rel);
                        }
                    } catch (Exception e) {
                        error("Hash error: " + file + " -> " + e.getMessage());
                    }
                }
                return FileVisitResult.CONTINUE;
            }
        });

        for (String rel : baseline.keySet()) {
            if (!seen.contains(rel)) {
                info("[DELETED]  " + rel);
            }
        }
    }

    public void watch() throws IOException {
        loadBaselineIfPresent();
        running = true;
        watchService = FileSystems.getDefault().newWatchService();
        try {
            int dirs = registerAll(root, watchService);
            info("Watching for changes under: " + root.toAbsolutePath() + " (registered " + dirs + " directories)");
            while (running) {
                WatchKey key;
                try {
                    key = watchService.take(); 
                } catch (ClosedWatchServiceException cwse) {
                    break; 
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }

                Path dir = watchKeys.get(key);
                if (dir == null) {
                    key.reset();
                    continue;
                }
                for (WatchEvent<?> event : key.pollEvents()) {
                    WatchEvent.Kind<?> kind = event.kind();
                    if (kind == OVERFLOW) continue;

                    @SuppressWarnings("unchecked")
                    WatchEvent<Path> ev = (WatchEvent<Path>) event;
                    Path name = ev.context();
                    Path child = dir.resolve(name);

                    try {
                        String relShown = root.relativize(child).toString();
                        info("EVENT " + kind.name() + " -> " + relShown);
                    } catch (IllegalArgumentException ignored) {
                        info("EVENT " + kind.name() + " -> " + child);
                    }

                    if (isBaselineFile(child)) continue;

                    if (kind == ENTRY_CREATE) {
                        try {
                            if (Files.isDirectory(child)) {
                                int newDirs = registerAll(child, watchService);
                                info("Registered " + newDirs + " new director" + (newDirs==1?"y":"ies") + " under " + root.relativize(child));
                            } else if (Files.isRegularFile(child)) {
                                handleCreate(child);
                            }
                        } catch (IOException x) {
                            error("Create error: " + x.getMessage());
                        }
                    } else if (kind == ENTRY_MODIFY) {
                        if (Files.isRegularFile(child)) {
                            handleModify(child);
                        }
                    } else if (kind == ENTRY_DELETE) {
                        handleDelete(child);
                    }
                }
                boolean valid = key.reset();
                if (!valid) {
                    watchKeys.remove(key);
                    if (watchKeys.isEmpty()) break;
                }
            }
        } finally {
            running = false;
            if (watchService != null) {
                try { watchService.close(); } catch (IOException ignore) {}
                watchService = null;
            }
        }
    }

    /** Request the running watcher (if any) to stop. */
    public void stopWatching() {
        running = false;
        if (watchService != null) {
            try { watchService.close(); } catch (IOException ignore) {}
        }
    }

    // Handlers
    private void handleCreate(Path file) {
        String rel = root.relativize(file).toString();
        String hash = safeHash(file);
        if (hash != null) {
            String prev = baseline.putIfAbsent(rel, hash);
            info("[NEW]      " + rel + (prev == null ? "" : " (replaced baseline)"));
            safeSave();
        }
    }

    private void handleModify(Path file) {
        String rel = root.relativize(file).toString();
        String hash = safeHash(file);
        if (hash != null) {
            String expected = baseline.get(rel);
            if (expected == null) {
                info("[NEW]      " + rel);
                baseline.put(rel, hash);
            } else if (!expected.equals(hash)) {
                info("[MODIFIED] " + rel);
            }
            safeSave();
        }
    }

    private void handleDelete(Path file) {
        String rel = root.relativize(file).toString();
        if (baseline.containsKey(rel)) {
            info("[DELETED]  " + rel);
            baseline.remove(rel);
            safeSave();
        } else {
            info("[IGNORED]  Deleted non-baseline file: " + rel);
        }
    }

    // Baseline persistence (simple TSV)
    private void saveBaseline() throws IOException {
        List<String> keys = new ArrayList<>(baseline.keySet());
        Collections.sort(keys);
        try (BufferedWriter w = Files.newBufferedWriter(baselineFile)) {
            for (String k : keys) {
                w.write(k + "\t" + baseline.get(k));
                w.newLine();
            }
        }
    }

    private void loadBaselineIfPresent() throws IOException {
        baseline.clear();
        if (!Files.exists(baselineFile)) return;
        try (BufferedReader r = Files.newBufferedReader(baselineFile)) {
            String line;
            while ((line = r.readLine()) != null) {
                int tab = line.indexOf('\t');
                if (tab > 0) {
                    String path = line.substring(0, tab);
                    String hash = line.substring(tab + 1);
                    baseline.put(path, hash);
                }
            }
        }
    }

    private void safeSave() {
        try { saveBaseline(); } catch (IOException e) {
            error("Failed to save baseline: " + e.getMessage());
        }
    }

    // Utilities
    private int registerAll(Path start, WatchService watcher) throws IOException {
        final int[] count = {0};
        Files.walkFileTree(start, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                WatchKey key = dir.register(watcher, ENTRY_CREATE, ENTRY_DELETE, ENTRY_MODIFY);
                watchKeys.put(key, dir);
                count[0]++;
                return FileVisitResult.CONTINUE;
            }
        });
        return count[0];
    }

    private static String sha256Hex(Path file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream is = Files.newInputStream(file);
             DigestInputStream dis = new DigestInputStream(is, md)) {
            byte[] buffer = new byte[8192];
            while (dis.read(buffer) != -1) { /* consume */ }
        }
        byte[] digest = md.digest();
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private String safeHash(Path file) {
        try { return sha256Hex(file); }
        catch (Exception e) {
            error("Hash error: " + file + " -> " + e.getMessage());
            return null;
        }
    }

    private boolean isBaselineFile(Path file) {
        return file.toAbsolutePath().normalize().equals(baselineFile);
    }

    // CLI 
    private static void usage() {
        System.out.println("Usage:");
        System.out.println("  java FileIntegrityMonitor init   <directory> [baseline.tsv]");
        System.out.println("  java FileIntegrityMonitor verify <directory> [baseline.tsv]");
        System.out.println("  java FileIntegrityMonitor watch  <directory> [baseline.tsv]");
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 2) { usage(); return; }
        String cmd = args[0];
        Path dir = Paths.get(args[1]).toAbsolutePath().normalize();
        Path baseline = Paths.get(args.length >= 3 ? args[2] : ".fim-baseline.tsv").toAbsolutePath().normalize();

        if (!Files.exists(dir) || !Files.isDirectory(dir)) {
            System.err.println("Directory does not exist: " + dir);
            return;
        }

        FileIntegrityMonitor fim = new FileIntegrityMonitor(dir, baseline);

        switch (cmd) {
            case "init":
                fim.initBaseline();
                break;
            case "verify":
                fim.verifyOnce();
                break;
            case "watch":
                fim.watch();
                break;
            default:
                usage();
        }
    }
}
