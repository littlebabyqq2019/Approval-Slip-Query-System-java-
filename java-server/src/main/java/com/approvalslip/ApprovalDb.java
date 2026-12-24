package com.approvalslip;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Approval (batch-slip) database access via JDBC.
 * Local H2 files (doc-YYYY.mv.db), remote H2 TCP URLs (tcp://user:pass@host:port/path)
 * and legacy SQLite files (path.db, table complaints) are supported.
 */
public final class ApprovalDb {
    public static final class Record {
        public String id = "", archive = "", attachment = "", categoryId = "", createTime = "";
        public String dailyId = "", department = "", emergencyLevel = "", fileCategory = "";
        public String fileReceiveDate = "", leaderInstruction = "", modifyTime = "", notes = "";
        public String organizer = "", processResult = "", receiveChannel = "", secretLevel = "";
        public String suggestion = "", summary = "", wordCode = "", receiptNumber = "", receiveNumber = "";

        /** User/business table column -> record field. */
        public String[] values() {
            return new String[]{id, archive, attachment, categoryId, createTime, dailyId, department,
                    emergencyLevel, fileCategory, fileReceiveDate, leaderInstruction, modifyTime, notes,
                    organizer, processResult, receiveChannel, secretLevel, suggestion, summary, wordCode,
                    receiptNumber, receiveNumber};
        }
    }

    private static final String[] H2_COLUMNS = {
            "ID", "ARCHIVE", "ATTACHMENT", "CATEGORY_ID", "CREATE_TIME", "DAILY_ID", "DEPARTMENT",
            "EMERGENCY_LEVEL", "FILE_CATEGORY", "FILE_RECEIVE_DATE", "LEADER_INSTRUCTION", "MODIFY_TIME",
            "NOTES", "ORGANIZER", "PROCESS_RESULT", "RECEIVE_CHANNEL", "SECRET_LEVEL", "SUGGESTION",
            "SUMMARY", "WORD_CODE", "RECEIPT_NUMBER", "RECEIVE_NUMBER"
    };

    private ApprovalDb() {}

    public static boolean isRemote(String dbPath) {
        return dbPath != null && dbPath.startsWith("tcp://");
    }

    public static boolean isSqlite(String dbPath) {
        if (dbPath == null || isRemote(dbPath)) return false;
        return !java.nio.file.Files.exists(java.nio.file.Paths.get(dbPath + ".mv.db"))
                && java.nio.file.Files.exists(java.nio.file.Paths.get(dbPath + ".db"));
    }

    public static boolean existsOnDisk(String dbPath) {
        if (isRemote(dbPath)) return true;
        return java.nio.file.Files.exists(java.nio.file.Paths.get(dbPath + ".mv.db"))
                || java.nio.file.Files.exists(java.nio.file.Paths.get(dbPath + ".db"));
    }

    /** Parse tcp://[user:password@]host:port/remotePath into H2 JDBC url, user, password. */
    public static String[] parseRemoteUrl(String dbPath) {
        String rest = dbPath.substring("tcp://".length());
        for (char ch : new char[]{'\u2010', '\u2011', '\u2012', '\u2013', '\u2014', '\u2212'}) rest = rest.replace(ch, '-');
        String user = "sa", password = "";
        if (rest.contains("@")) {
            int at = rest.lastIndexOf('@');
            String creds = rest.substring(0, at);
            rest = rest.substring(at + 1);
            int c = creds.indexOf(':');
            if (c >= 0) { user = creds.substring(0, c); password = creds.substring(c + 1); }
            else user = creds;
        }
        Matcher m = Pattern.compile(":\\d+").matcher(rest);
        if (m.find()) {
            int pos = m.end();
            if (pos < rest.length() && rest.charAt(pos) != '/') rest = rest.substring(0, pos) + "/" + rest.substring(pos);
        }
        // 不附加 ACCESS_MODE_DATA=r：H2 服务端一旦先被只读连接打开，整个库会变只读，
        // 导致同步程序后续写入失败（The database is read only）。查询端本身只读不写。
        return new String[]{"jdbc:h2:tcp://" + rest, user, password};
    }

    public static String remoteUser(String dbPath) {
        return parseRemoteUrl(dbPath)[1];
    }

    public static String remotePassword(String dbPath) {
        return parseRemoteUrl(dbPath)[2];
    }

    public static String displayName(String dbPath) {
        if (isRemote(dbPath)) {
            String raw = dbPath;
            int at = raw.lastIndexOf('@');
            String tail = at >= 0 ? raw.substring(at + 1) : raw;
            int slash = tail.lastIndexOf('/');
            String name = slash >= 0 && slash + 1 < tail.length() ? tail.substring(slash + 1) : tail;
            return name.isEmpty() ? raw : name;
        }
        try {
            return java.nio.file.Paths.get(dbPath).getFileName().toString();
        } catch (Exception e) {
            return dbPath;
        }
    }

    public static List<Record> list(String dbPath) throws Exception {
        return isSqlite(dbPath) ? listSqlite(dbPath) : listH2(dbPath);
    }

    private static List<Record> listH2(String dbPath) throws Exception {
        List<Record> records = new ArrayList<>();
        Class.forName("org.h2.Driver");
        String url;
        String user = "sa", password = "";
        if (isRemote(dbPath)) {
            String[] p = parseRemoteUrl(dbPath);
            url = p[0]; user = p[1]; password = p[2];
        } else {
            url = "jdbc:h2:file:" + java.nio.file.Paths.get(dbPath).toAbsolutePath() + ";IFEXISTS=TRUE;ACCESS_MODE_DATA=r";
        }
        try (Connection c = DriverManager.getConnection(url, user, password); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT * FROM FILE_DOCUMENT ORDER BY ID")) {
            ResultSetMetaData md = rs.getMetaData();
            while (rs.next()) {
                Record r = new Record();
                for (int i = 1; i <= md.getColumnCount(); i++) {
                    String col = md.getColumnLabel(i).toUpperCase(Locale.ROOT);
                    set(r, col, rs.getString(i));
                }
                computeReceiveNumber(r);
                records.add(r);
            }
        }
        return records;
    }

    private static List<Record> listSqlite(String dbPath) throws Exception {
        List<Record> records = new ArrayList<>();
        Class.forName("org.sqlite.JDBC");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dbPath + ".db");
             Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT * FROM complaints")) {
            ResultSetMetaData md = rs.getMetaData();
            while (rs.next()) {
                Record r = new Record();
                for (int i = 1; i <= md.getColumnCount(); i++) {
                    String col = md.getColumnLabel(i);
                    String v = rs.getString(i);
                    if (v == null) v = "";
                    switch (col) {
                        case "收文编号": r.id = v; r.receiptNumber = v; break;
                        case "来文单位": r.department = v; break;
                        case "来文字号": r.wordCode = v; break;
                        case "收文日期": r.fileReceiveDate = v; break;
                        case "来文类型": r.fileCategory = v; break;
                        case "收文途径": r.receiveChannel = v; break;
                        case "文件标题": r.summary = v; break;
                        case "领导批示": r.leaderInstruction = v; break;
                        case "承办意见": r.suggestion = v; break;
                        case "办理情况": r.processResult = v; break;
                        case "文件名": r.archive = v; break;
                        case "创建时间": r.createTime = v; break;
                        case "更新时间": r.modifyTime = v; break;
                        default: break;
                    }
                }
                r.receiveNumber = r.receiptNumber.isEmpty() ? r.id : r.receiptNumber;
                records.add(r);
            }
        }
        return records;
    }

    private static void set(Record r, String col, String v) {
        String s = v == null ? "" : v;
        switch (col) {
            case "ID": r.id = s; break;
            case "ARCHIVE": r.archive = s; break;
            case "ATTACHMENT": r.attachment = s; break;
            case "CATEGORY_ID": r.categoryId = s; break;
            case "CREATE_TIME": r.createTime = s; break;
            case "DAILY_ID": r.dailyId = s; break;
            case "DEPARTMENT": r.department = s; break;
            case "EMERGENCY_LEVEL": r.emergencyLevel = s; break;
            case "FILE_CATEGORY": r.fileCategory = s; break;
            case "FILE_RECEIVE_DATE": r.fileReceiveDate = s; break;
            case "LEADER_INSTRUCTION": r.leaderInstruction = s; break;
            case "MODIFY_TIME": r.modifyTime = s; break;
            case "NOTES": r.notes = s; break;
            case "ORGANIZER": r.organizer = s; break;
            case "PROCESS_RESULT": r.processResult = s; break;
            case "RECEIVE_CHANNEL": r.receiveChannel = s; break;
            case "SECRET_LEVEL": r.secretLevel = s; break;
            case "SUGGESTION": r.suggestion = s; break;
            case "SUMMARY": r.summary = s; break;
            case "WORD_CODE": r.wordCode = s; break;
            case "RECEIPT_NUMBER": r.receiptNumber = s; break;
            default: break;
        }
    }

    /** Same rule as db_query.py: FILE_CATEGORY-YY-CATEGORY_ID, fallback 批办单#ID. */
    public static void computeReceiveNumber(Record r) {
        String cat = trim(r.fileCategory), catId = trim(r.categoryId), date = trim(r.fileReceiveDate);
        if (date.isEmpty() || "null".equals(date)) date = trim(r.createTime);
        String year = (date.length() >= 4 && date.substring(0, 4).matches("\\d{4}")) ? date.substring(0, 4) : "";
        if (!cat.isEmpty() && !year.isEmpty() && !catId.isEmpty() && !"0".equals(catId)) {
            r.receiveNumber = cat + "-" + year.substring(2) + "-" + catId;
        } else {
            r.receiveNumber = "批办单#" + r.id;
        }
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }

    public static Record byId(List<Record> records, String id) {
        for (Record r : records) if (r.id.equals(id)) return r;
        return null;
    }

    public static List<Record> search(List<Record> records, String keyword) {
        List<Record> out = new ArrayList<>();
        String kw = keyword == null ? "" : keyword.toLowerCase(Locale.ROOT);
        for (Record r : records) {
            if (kw.isEmpty()) { out.add(r); continue; }
            String[] v = r.values();
            boolean hit = false;
            for (String s : v) if (s != null && s.toLowerCase(Locale.ROOT).contains(kw)) { hit = true; break; }
            if (hit) out.add(r);
        }
        return out;
    }

    /** 2026-09-15 -> 2026-9-15 (leading zeros removed), same as web preview. */
    public static String formatDate(String s) {
        if (s == null) return "";
        Matcher m = Pattern.compile("(\\d{4})-(\\d{1,2})-(\\d{1,2})").matcher(s);
        if (m.find()) return Integer.parseInt(m.group(1)) + "-" + Integer.parseInt(m.group(2)) + "-" + Integer.parseInt(m.group(3));
        return s;
    }

    public static String safeFileName(String s) {
        if (s == null || s.isEmpty()) return "unknown";
        return s.replaceAll("[\\u0000-\\u001f\\\\/:*?\"<>|]", "-");
    }

    /** Today's date in yyyy-MM-dd, kept only for callers that need it. */
    public static String today() {
        return LocalDate.now().toString();
    }
}
