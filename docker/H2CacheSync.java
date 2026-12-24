import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.*;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 把 A 电脑的 H2 数据库通过 B 的 9092 转发，定期完整同步到 C 本地缓存。
 * A/B 关机时同步失败，C 保留上一次缓存继续读取。
 *
 * 运行方式：见 执行缓存同步.bat
 */
public class H2CacheSync {
    private static Properties cfg;
    private static PrintWriter log;

    private static final List<String> PREFERRED_ORDER = Arrays.asList(
            "hibernate_sequence",
            "dispatch_number_category",
            "file_document",
            "dispatch_document",
            "dispatch_change_log"
    );

    public static void main(String[] args) {
        cfg = new Properties();
        try (java.io.Reader r = Files.newBufferedReader(
                new File("sync-config.properties").toPath(), StandardCharsets.UTF_8)) {
            cfg.load(r);
        } catch (Exception e) {
            System.err.println("读取 sync-config.properties 失败: " + e);
            return;
        }
        try {
            log = new PrintWriter(new java.io.OutputStreamWriter(
                    new java.io.FileOutputStream("sync.log", true), StandardCharsets.UTF_8), true);
        } catch (Exception e) {
            log = new PrintWriter(System.out, true);
        }

        String host = cfg.getProperty("remote.host", "127.0.0.1").trim();
        String port = cfg.getProperty("remote.port", "9092").trim();
        String ruser = cfg.getProperty("remote.user", "sa").trim();
        String rpwd = cfg.getProperty("remote.password", "");
        String localPrefix = cfg.getProperty("local.url.prefix", "jdbc:h2:tcp://localhost:9092/./").trim();
        String luser = cfg.getProperty("local.user", "sa").trim();
        String lpwd = cfg.getProperty("local.password", "");
        List<String> years = new ArrayList<>();
        for (String y : cfg.getProperty("years", "2024,2025,2026").split(",")) {
            if (!y.trim().isEmpty()) years.add(y.trim());
        }

        Path dataDir = Files.isDirectory(Paths.get("/app/data"))
                ? Paths.get("/app/data") : Paths.get("data");
        String settingsText = readText(dataDir.resolve("sync_settings.json"));
        String yearMode = jsonString(settingsText, "yearMode", "auto");
        String manualYear = jsonString(settingsText, "year", "");
        boolean autoSwitch = jsonBool(settingsText, "autoSwitch", true);
        String targetYear;
        if ("manual".equalsIgnoreCase(yearMode) && manualYear.matches("\\d{4}")) {
            targetYear = manualYear;
        } else {
            targetYear = String.valueOf(java.time.LocalDate.now().getYear());
        }
        years = Collections.singletonList(targetYear);

        info("========== 同步开始 ==========");
        int totalRows = 0;
        String lastError = null;
        boolean allOk = true;
        for (String year : years) {
            String remoteUrl = "jdbc:h2:tcp://" + host + ":" + port + "/./doc-" + year;
            String localUrl = localPrefix + "doc-" + year;
            try {
                int rows = syncOneYear(remoteUrl, localUrl, ruser, rpwd, luser, lpwd);
                totalRows += rows;
            } catch (SQLException e) {
                allOk = false;
                lastError = e.getMessage();
                warn("年度 " + year + " 同步失败（A 或 B 可能未开机）：" + e.getMessage());
            }
        }
        String message = allOk ? "同步成功" : ("同步失败：" + lastError);
        writeStatus(dataDir, allOk, targetYear, totalRows, message);
        if (allOk && autoSwitch) {
            writeText(dataDir.resolve("sync_active_request.json"),
                    "{\"path\":\"tcp://sa@h2cache:9093/./doc-" + targetYear + "\",\"year\":" + targetYear + "}");
        }
        info("========== 同步结束 ==========");
        log.close();
    }

    private static int syncOneYear(String remoteUrl, String localUrl,
                                    String ruser, String rpwd,
                                    String luser, String lpwd) throws SQLException {
        try (Connection rc = DriverManager.getConnection(remoteUrl, ruser, rpwd);
             Connection lc = DriverManager.getConnection(localUrl, luser, lpwd)) {

            List<String> tables = baseTables(rc);
            ensureLocalSchema(rc, lc, tables);

            // 先读远端所有表（避免边读边改本地影响一致性）
            Map<String, TableData> snapshots = new LinkedHashMap<>();
            for (String t : tables) snapshots.put(t, readTable(rc, t));

            lc.setAutoCommit(false);
            try {
                // 按外键安全顺序：先删子表，再删父表；插入反向
                for (int i = tables.size() - 1; i >= 0; i--) {
                    try (Statement st = lc.createStatement()) {
                        st.execute("DELETE FROM " + tables.get(i));
                    }
                }
                for (String t : tables) {
                    replaceRows(lc, t, snapshots.get(t));
                }
                lc.commit();
                info("同步完成：" + remoteUrl + "  表数=" + tables.size());
                int rows = 0;
                for (TableData td : snapshots.values()) rows += td.rows.size();
                return rows;
            } catch (SQLException e) {
                lc.rollback();
                throw e;
            } finally {
                lc.setAutoCommit(true);
            }
        }
    }

    private static List<String> baseTables(Connection c) throws SQLException {
        List<String> list = new ArrayList<>();
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT TABLE_NAME FROM INFORMATION_SCHEMA.TABLES " +
                     "WHERE TABLE_SCHEMA='PUBLIC' AND TABLE_TYPE='TABLE'")) {
            while (rs.next()) list.add(rs.getString(1).toUpperCase(Locale.ROOT));
        }
        list.sort((a, b) -> {
            int ia = PREFERRED_ORDER.indexOf(a), ib = PREFERRED_ORDER.indexOf(b);
            if (ia < 0) ia = 999;
            if (ib < 0) ib = 999;
            if (ia != ib) return Integer.compare(ia, ib);
            return a.compareTo(b);
        });
        return list;
    }

    /** 按远端表结构在本地建表（CREATE TABLE IF NOT EXISTS），不依赖跨机临时文件。 */
    private static void ensureLocalSchema(Connection rc, Connection lc,
                                          List<String> tables) throws SQLException {
        for (String table : tables) {
            if (tableExists(lc, table)) continue;
            StringBuilder ddl = new StringBuilder("CREATE TABLE IF NOT EXISTS ")
                    .append(table).append(" (");
            try (Statement st = rc.createStatement();
                 ResultSet rs = st.executeQuery("SELECT * FROM " + table + " WHERE 1=0")) {
                ResultSetMetaData md = rs.getMetaData();
                for (int i = 1; i <= md.getColumnCount(); i++) {
                    if (i > 1) ddl.append(", ");
                    ddl.append(md.getColumnLabel(i)).append(" ").append(sqlType(md, i));
                    if (md.isNullable(i) == ResultSetMetaData.columnNoNulls) {
                        ddl.append(" NOT NULL");
                    }
                }
            }
            ddl.append(")");
            try (Statement st = lc.createStatement()) {
                st.execute(ddl.toString());
            }
            info("  本地建表: " + table);
        }
    }

    private static boolean tableExists(Connection c, String table) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES " +
                "WHERE TABLE_SCHEMA='PUBLIC' AND TABLE_TYPE='TABLE' AND TABLE_NAME=?")) {
            ps.setString(1, table.toUpperCase(Locale.ROOT));
            ResultSet rs = ps.executeQuery();
            rs.next();
            return rs.getInt(1) > 0;
        }
    }

    private static String sqlType(ResultSetMetaData md, int i) throws SQLException {
        String name = md.getColumnTypeName(i).toUpperCase(Locale.ROOT);
        int precision = md.getPrecision(i);
        int scale = md.getScale(i);
        if (name.startsWith("CHARACTER VARYING") || name.equals("VARCHAR")
                || name.startsWith("CHARACTER") || name.equals("CHAR")) {
            return name + (precision > 0 ? "(" + precision + ")" : "");
        }
        if (name.equals("DECIMAL") || name.equals("NUMERIC")) {
            return name + (precision > 0 ? "(" + precision + "," + scale + ")" : "");
        }
        return name;
    }

    private static String readText(Path p) {
        try {
            return Files.isRegularFile(p) ? new String(Files.readAllBytes(p), StandardCharsets.UTF_8) : "";
        } catch (Exception e) {
            return "";
        }
    }

    private static void writeText(Path p, String text) {
        try {
            Files.write(p, text.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            warn("写入 " + p + " 失败: " + e.getMessage());
        }
    }

    private static void writeStatus(Path dataDir, boolean ok, String year, int rows, String message) {
        String time = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new java.util.Date());
        String json = "{\"success\":" + ok + ",\"year\":" + year + ",\"rows\":" + rows
                + ",\"time\":\"" + time + "\",\"message\":\"" + escapeJson(message) + "\"}";
        writeText(dataDir.resolve("sync_status.json"), json);
    }

    private static String escapeJson(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ");
    }

    private static String jsonString(String text, String key, String def) {
        if (text == null || text.isEmpty()) return def;
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"([^\"]*)\"").matcher(text);
        return m.find() ? m.group(1) : def;
    }

    private static boolean jsonBool(String text, String key, boolean def) {
        if (text == null || text.isEmpty()) return def;
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(true|false)",
                Pattern.CASE_INSENSITIVE).matcher(text);
        return m.find() ? Boolean.parseBoolean(m.group(1)) : def;
    }

    private static TableData readTable(Connection c, String table) throws SQLException {
        TableData td = new TableData();
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT * FROM " + table)) {
            ResultSetMetaData md = rs.getMetaData();
            int n = md.getColumnCount();
            for (int i = 1; i <= n; i++) td.cols.add(md.getColumnLabel(i).toUpperCase(Locale.ROOT));
            while (rs.next()) {
                Map<String, Object> row = new LinkedHashMap<>();
                for (int i = 1; i <= n; i++) {
                    int type = md.getColumnType(i);
                    Object v;
                    if (type == Types.CLOB || type == Types.NCLOB || type == Types.LONGVARCHAR) {
                        v = rs.getString(i);
                    } else if (type == Types.BLOB || type == Types.BINARY
                            || type == Types.VARBINARY || type == Types.LONGVARBINARY) {
                        v = rs.getBytes(i);
                    } else {
                        v = rs.getObject(i);
                    }
                    row.put(td.cols.get(i - 1), v);
                }
                td.rows.add(row);
            }
        }
        return td;
    }

    private static void replaceRows(Connection lc, String table, TableData data) throws SQLException {
        if (data.cols.isEmpty()) return;
        StringBuilder sb = new StringBuilder("INSERT INTO ").append(table).append(" (");
        for (int i = 0; i < data.cols.size(); i++) {
            if (i > 0) sb.append(",");
            sb.append(data.cols.get(i));
        }
        sb.append(") VALUES (");
        for (int i = 0; i < data.cols.size(); i++) {
            if (i > 0) sb.append(",");
            sb.append("?");
        }
        sb.append(")");
        try (PreparedStatement ps = lc.prepareStatement(sb.toString())) {
            int count = 0;
            for (Map<String, Object> row : data.rows) {
                int idx = 1;
                for (String col : data.cols) ps.setObject(idx++, row.get(col));
                ps.addBatch();
                if (++count % 500 == 0) ps.executeBatch();
            }
            ps.executeBatch();
        }
        info("  表 " + table + " 写入 " + data.rows.size() + " 行");
    }

    private static void info(String msg) {
        String line = "[" + new java.util.Date() + "] " + msg;
        System.out.println(line);
        log.println(line);
    }

    private static void warn(String msg) {
        String line = "[" + new java.util.Date() + "] [警告] " + msg;
        System.out.println(line);
        log.println(line);
    }

    private static class TableData {
        final List<String> cols = new ArrayList<>();
        final List<Map<String, Object>> rows = new ArrayList<>();
    }
}
