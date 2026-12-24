package com.approvalslip;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Holds the approval records of the active database with background refresh for remote H2. */
public final class DbManager {
    private final AppConfig config;
    private volatile String activeDb = "";
    private volatile List<ApprovalDb.Record> records = Collections.emptyList();
    private volatile long lastRefreshMs = 0;
    private final AtomicBoolean refreshing = new AtomicBoolean(false);
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2, r -> {
        Thread t = new Thread(r, "db-refresh");
        t.setDaemon(true);
        return t;
    });

    public DbManager(AppConfig config) {
        this.config = config;
        this.activeDb = config.activeDatabase == null ? "" : config.activeDatabase;
        startScheduler();
    }

    private void startScheduler() {
        scheduler.scheduleWithFixedDelay(() -> {
            if (ApprovalDb.isRemote(activeDb) && !refreshing.get()) refreshActive();
        }, 30, 30, TimeUnit.SECONDS);
        scheduler.scheduleWithFixedDelay(this::cleanupOldCache, 1, 6, TimeUnit.HOURS);
        scheduler.scheduleWithFixedDelay(this::applySyncActiveRequest, 5, 10, TimeUnit.SECONDS);
    }

    /** 应用 h2cache 同步成功后写入的当年库切换请求（共享 data 目录）。 */
    private void applySyncActiveRequest() {
        try {
            Path req = config.dataDir.resolve("sync_active_request.json");
            if (!Files.isRegularFile(req)) return;
            String text = new String(Files.readAllBytes(req), java.nio.charset.StandardCharsets.UTF_8);
            Files.deleteIfExists(req);
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("\"path\"\\s*:\\s*\"([^\"]+)\"").matcher(text);
            if (!m.find()) return;
            String path = m.group(1);
            if (path.isEmpty() || path.equals(activeDb)) return;
            java.util.regex.Matcher ym0 = java.util.regex.Pattern
                    .compile("doc-(\\d{4})").matcher(path);
            if (!ym0.find()) return;
            int year = Integer.parseInt(ym0.group(1));

            // 只在出现“新年度”时自动切换，避免每轮同步把用户手动选择的往年库强行切回当年
            Path lastYearFile = config.dataDir.resolve("sync_last_year.txt");
            int lastYear = 0;
            if (Files.isRegularFile(lastYearFile)) {
                try { lastYear = Integer.parseInt(
                        new String(Files.readAllBytes(lastYearFile), java.nio.charset.StandardCharsets.UTF_8).trim()); }
                catch (Exception ignored) { }
            }
            if (year <= lastYear && lastYear > 0) return;

            synchronized (config) {
                if (!config.databases.contains(path)) config.databases.add(path);
                String prev = config.dataDir.resolve("doc-" + (year - 1)).toString();
                if (Files.exists(java.nio.file.Paths.get(prev + ".mv.db"))
                        && !config.databases.contains(prev)) {
                    config.databases.add(prev);
                }
                final String keep = path;
                config.databases.removeIf(d -> d.startsWith("tcp://sa@h2cache:9093/./doc-")
                        && !d.equals(keep));
                config.save();
            }
            if (select(path)) {
                Files.write(lastYearFile, String.valueOf(year).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                Log.info("当年同步库自动切换: " + path);
            }
        } catch (Exception e) {
            Log.warn("应用同步切换请求失败: " + e.getMessage());
        }
    }

    public synchronized List<String> databases() {
        return new ArrayList<>(config.databases);
    }

    public String active() {
        return activeDb;
    }

    public boolean isRemoteActive() {
        return ApprovalDb.isRemote(activeDb);
    }

    public List<ApprovalDb.Record> records() {
        return records;
    }

    public long lastRefreshMs() {
        return lastRefreshMs;
    }

    public boolean isRefreshing() {
        return refreshing.get();
    }

    /** Activate a registered database and load it synchronously (called from HTTP handler). */
    public synchronized boolean select(String dbPath) {
        if (dbPath == null) return false;
        if (!config.databases.contains(dbPath)) {
            if (dbPath.startsWith("tcp://sa@h2cache:9093/./doc-")) {
                synchronized (config) {
                    config.databases.add(dbPath);
                    config.save();
                }
                Log.info("自动补注册当年缓存库: " + dbPath);
            } else {
                Log.warn("切换失败：数据库未注册 " + dbPath);
                return false;
            }
        }
        String previous = activeDb;
        activeDb = dbPath;
        Exception last = null;
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                List<ApprovalDb.Record> loaded = ApprovalDb.list(dbPath);
                records = loaded;
                lastRefreshMs = System.currentTimeMillis();
                config.activeDatabase = dbPath;
                config.save();
                Log.info("切换数据库: " + dbPath + " (" + loaded.size() + " 条记录)");
                return true;
            } catch (Exception e) {
                last = e;
                if (attempt == 1) {
                    try { Thread.sleep(800); } catch (InterruptedException ignored) { }
                }
            }
        }
        Log.error("加载数据库失败 " + dbPath + ": " + (last == null ? "" : last.getMessage()));
        activeDb = previous;
        return false;
    }

    /** Load the active database from config at startup (does not fail startup on error). */
    public synchronized void loadActive() {
        String db = config.activeDatabase;
        if (db == null || db.isEmpty()) return;
        activeDb = db;
        try {
            records = ApprovalDb.list(db);
            lastRefreshMs = System.currentTimeMillis();
            Log.info("已加载数据库: " + db + " (" + records.size() + " 条记录)");
        } catch (Exception e) {
            Log.error("启动加载数据库失败 " + db + ": " + e.getMessage());
        }
    }

    public synchronized boolean add(String dbPath) {
        String p = AppConfig.normalizeDbPath(dbPath);
        if (p.isEmpty()) return false;
        if (!ApprovalDb.existsOnDisk(p)) return false;
        if (!config.databases.contains(p)) {
            config.databases.add(p);
            config.save();
        }
        if (activeDb.isEmpty()) return select(p);
        return true;
    }

    public synchronized boolean remove(String dbPath) {
        if (!config.databases.remove(dbPath)) return false;
        if (dbPath.equals(activeDb)) {
            if (!config.databases.isEmpty()) {
                select(config.databases.get(0));
            } else {
                activeDb = "";
                records = Collections.emptyList();
                config.activeDatabase = "";
                config.save();
            }
        } else {
            config.save();
        }
        return true;
    }

    /** Reload a local database file (refresh button). */
    public synchronized boolean refreshNow(String dbPath) {
        if (dbPath != null && !dbPath.isEmpty()) {
            if (!config.databases.contains(dbPath)) {
                if (!ApprovalDb.existsOnDisk(dbPath)) return false;
                config.databases.add(dbPath);
                config.save();
            }
            activeDb = dbPath;
            config.activeDatabase = dbPath;
            config.save();
        }
        if (activeDb.isEmpty()) return false;
        try {
            records = ApprovalDb.list(activeDb);
            lastRefreshMs = System.currentTimeMillis();
            return true;
        } catch (Exception e) {
            Log.error("刷新数据库失败 " + activeDb + ": " + e.getMessage());
            return false;
        }
    }

    /** Non-blocking refresh if remote data is older than maxAgeMs. */
    public void refreshIfStale(long maxAgeMs) {
        if (!ApprovalDb.isRemote(activeDb)) return;
        if (System.currentTimeMillis() - lastRefreshMs < maxAgeMs) return;
        if (!refreshing.compareAndSet(false, true)) return;
        scheduler.execute(() -> {
            try {
                refreshActive();
            } finally {
                refreshing.set(false);
            }
        });
    }

    private void refreshActive() {
        String db = activeDb;
        if (db == null || db.isEmpty()) return;
        try {
            List<ApprovalDb.Record> loaded = ApprovalDb.list(db);
            if (db.equals(activeDb)) {
                records = loaded;
                lastRefreshMs = System.currentTimeMillis();
            }
        } catch (Exception e) {
            Log.warn("后台刷新远程数据库失败: " + e.getMessage());
        }
    }

    /** Test connectivity for a database path (used by admin "add database" dialog). */
    public static String testConnection(String dbPath) {
        try {
            List<ApprovalDb.Record> list = ApprovalDb.list(dbPath);
            return null;
        } catch (Exception e) {
            return e.getMessage() == null ? e.toString() : e.getMessage();
        }
    }

    private void cleanupOldCache() {
        try {
            Path cache = config.dataDir.resolve("preview_cache");
            if (!Files.isDirectory(cache)) return;
            long cutoff = System.currentTimeMillis() - 7L * 24 * 3600 * 1000;
            try (java.util.stream.Stream<Path> s = Files.list(cache)) {
                s.filter(p -> {
                    try { return Files.getLastModifiedTime(p).toMillis() < cutoff; } catch (Exception e) { return false; }
                }).forEach(Fs::deleteTree);
            }
        } catch (Exception ignored) {
        }
    }

    /** Start a local H2 TCP server for LAN read access (optional, controlled by h2.server.enabled). */
    public static org.h2.tools.Server startH2TcpServer(String[] args) {
        try {
            return org.h2.tools.Server.createTcpServer(args).start();
        } catch (Exception e) {
            Log.warn("启动 H2 TCP 服务失败: " + e.getMessage());
            return null;
        }
    }

    /** Test helper: ensure the configured remote DB is reachable. */
    public static boolean ping(String dbPath) {
        return testConnection(dbPath) == null;
    }
}
