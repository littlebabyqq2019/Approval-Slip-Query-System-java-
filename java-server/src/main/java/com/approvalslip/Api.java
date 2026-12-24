package com.approvalslip;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.net.URLEncoder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**

 * All REST endpoints of the web UI (user pages + admin console).
 */
public final class Api {
    private final AppConfig config;
    private final AuthManager auth;
    private final DbManager db;
    private final WatermarkConfig watermark;
    private final WatermarkService watermarkService;
    private final AuditLogger audit;
    private final Path dataDir;
    private final Path webDir;
    private final ServerControl serverControl;
    private final ExecutorService async = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "api-async");
        t.setDaemon(true);
        return t;
    });

    /** Server-side watermark session -> generated images or zip (admin-independent, expires after 10 min idle). */
    private static final class WmSession {
        final List<WatermarkService.Generated> files = new ArrayList<>();
        byte[] zipData;
        String zipName;
        long createdAt = System.currentTimeMillis();
        long lastAccess = createdAt;
    }

    private final Map<String, WmSession> wmSessions = new ConcurrentHashMap<>();

    public interface ServerControl {
        void requestRestart();
    }

    public Api(AppConfig config, AuthManager auth, DbManager db, WatermarkConfig watermark,
               WatermarkService watermarkService, Path dataDir, Path webDir, ServerControl serverControl) {
        this.config = config;
        this.auth = auth;
        this.db = db;
        this.watermark = watermark;
        this.watermarkService = watermarkService;
        this.audit = AuditLogger.get();
        this.dataDir = dataDir;
        this.webDir = webDir;
        this.serverControl = serverControl;
        cleanupLoop();
    }

    private void cleanupLoop() {
        Thread t = new Thread(() -> {
            while (true) {
                try { Thread.sleep(60000); } catch (InterruptedException e) { return; }
                long now = System.currentTimeMillis();
                wmSessions.entrySet().removeIf(e -> now - e.getValue().lastAccess > 10 * 60 * 1000);
            }
        }, "wm-session-cleanup");
        t.setDaemon(true);
        t.start();
    }

    // ==================== dispatch ====================

    public void handle(HttpExchange ex, String path) throws IOException {
        try {
            dispatch(ex, path);
        } catch (Exception e) {
            Log.error("API error " + path, e);
            try { HttpUtil.error(ex, 500, "服务器内部错误: " + e.getMessage()); } catch (Exception ignored) { }
        }
    }

    private void dispatch(HttpExchange ex, String path) throws Exception {
        String method = ex.getRequestMethod().toUpperCase();
        switch (path) {
            case "/api/login": login(ex); return;
            case "/api/logout": logout(ex); return;
            case "/api/user": userInfo(ex); return;
            case "/api/databases": databaseList(ex); return;
            case "/api/databases/select": databaseSelect(ex); return;
            case "/api/files": fileList(ex); return;
            case "/api/search": fileSearch(ex); return;
            case "/api/content-search": contentSearch(ex); return;
            case "/api/download": fileDownload(ex); return;
            case "/api/batch-download": batchDownload(ex); return;
            case "/api/preview": filePreview(ex); return;
            case "/api/watermark/generate": watermarkGenerate(ex); return;
            case "/api/watermark/download": watermarkDownload(ex); return;
            case "/api/print": printLog(ex); return;
            case "/api/admin/config": adminConfig(ex); return;
            case "/api/admin/users": adminUsers(ex); return;
            case "/api/admin/users/save": adminUserSave(ex); return;
            case "/api/admin/users/delete": adminUserDelete(ex); return;
            case "/api/admin/users/password": adminUserPassword(ex); return;
            case "/api/admin/watermark": adminWatermark(ex); return;
            case "/api/admin/audit": adminAudit(ex); return;
            case "/api/admin/audit/export": adminAuditExport(ex); return;
            case "/api/admin/audit/clear": adminAuditClear(ex); return;
            case "/api/admin/restart": adminRestart(ex); return;
            case "/api/admin/database/add": adminDatabaseAdd(ex); return;
            case "/api/admin/database/remove": adminDatabaseRemove(ex); return;
            case "/api/admin/database/refresh": adminDatabaseRefresh(ex); return;
            case "/api/admin/database/browse": adminDatabaseBrowse(ex); return;
            case "/api/admin/sync/settings": adminSyncSettings(ex); return;
            case "/api/admin/sync/now": adminSyncNow(ex); return;
            case "/api/admin/sync/status": adminSyncStatus(ex); return;
            case "/api/admin/server/log": adminServerLog(ex); return;
            default: HttpUtil.error(ex, 404, "接口不存在: " + path);
        }
    }

    private String token(HttpExchange ex) {
        return HttpUtil.cookies(ex).get("CNS_SESSION");
    }

    private String currentUser(HttpExchange ex) {
        return auth.validate(token(ex));
    }

    private boolean requireUser(HttpExchange ex) throws IOException {
        if (currentUser(ex) != null) return true;
        HttpUtil.error(ex, 401, "未登录");
        return false;
    }

    private UserManager.User requireAdmin(HttpExchange ex) throws IOException {
        String username = currentUser(ex);
        if (username == null) { HttpUtil.error(ex, 401, "未登录"); return null; }
        UserManager.User u = UserManager.get().get(username);
        if (u == null || !u.isAdmin) {
            HttpUtil.error(ex, 403, "仅管理员可执行此操作");
            return null;
        }
        return u;
    }

    private boolean hasPerm(String username, int perm) {
        return UserManager.get().hasPermission(username, perm);
    }

    private JsonNode jsonBody(HttpExchange ex) throws IOException {
        try {
            byte[] b = HttpUtil.body(ex);
            if (b.length == 0) return Json.obj();
            return Json.readTree(new String(b, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return null;
        }
    }

    // ==================== auth ====================

    private void login(HttpExchange ex) throws IOException {
        JsonNode body = jsonBody(ex);
        if (body == null) { HttpUtil.error(ex, 400, "Invalid JSON"); return; }
        String username = Json.text(body, "username");
        String password = Json.text(body, "password");
        String ip = HttpUtil.clientIp(ex);
        String tok = auth.authenticate(username, password);
        if (tok == null) {
            audit.log(username, AuditLogger.LOGIN, "", ip, false);
            HttpUtil.error(ex, 403, "Invalid username or password");
            return;
        }
        audit.log(username, AuditLogger.LOGIN, "", ip, true);
        Map<String, String> headers = new HashMap<>();
        headers.put("Set-Cookie", "CNS_SESSION=" + tok + "; Path=/; HttpOnly; SameSite=Strict");
        ObjectNode o = Json.obj();
        o.put("success", true);
        o.put("redirect", "/browse");
        HttpUtil.send(ex, 200, "application/json; charset=utf-8", Json.M.writeValueAsBytes(o), headers);
    }

    private void logout(HttpExchange ex) throws IOException {
        String tok = token(ex);
        String username = auth.validate(tok);
        if (username != null) {
            audit.log(username, AuditLogger.LOGOUT, "", HttpUtil.clientIp(ex), true);
            auth.logout(tok);
        }
        Map<String, String> headers = new HashMap<>();
        headers.put("Location", "/login");
        headers.put("Set-Cookie", "CNS_SESSION=deleted; Path=/; Max-Age=0");
        HttpUtil.send(ex, 302, "text/plain; charset=utf-8", new byte[0], headers);
    }

    private ObjectNode permissionFlags(int perms) {
        ObjectNode p = Json.obj();
        p.put("viewFileList", (perms & UserManager.VIEW_FILE_LIST) != 0);
        p.put("previewFile", (perms & UserManager.PREVIEW_FILE) != 0);
        p.put("printFile", (perms & UserManager.PRINT_FILE) != 0);
        p.put("downloadDoc", (perms & UserManager.DOWNLOAD_DOC) != 0);
        p.put("downloadPdf", (perms & UserManager.DOWNLOAD_PDF) != 0);
        p.put("batchDownload", (perms & UserManager.BATCH_DOC) != 0);
        p.put("batchDownloadPdf", (perms & UserManager.BATCH_PDF) != 0);
        p.put("downloadFile", (perms & (UserManager.DOWNLOAD_DOC | UserManager.DOWNLOAD_PDF)) != 0);
        p.put("batchDownloadAny", (perms & (UserManager.BATCH_DOC | UserManager.BATCH_PDF)) != 0);
        p.put("watermarkExport", (perms & UserManager.WATERMARK_EXPORT) != 0);
        p.put("dateFilter", (perms & UserManager.FILTER_BY_DATE) != 0);
        return p;
    }

    private void userInfo(HttpExchange ex) throws IOException {
        String username = currentUser(ex);
        if (username == null) { HttpUtil.error(ex, 401, "未登录"); return; }
        UserManager.User u = UserManager.get().get(username);
        if (u == null) { HttpUtil.error(ex, 401, "未登录"); return; }
        ObjectNode root = Json.obj();
        root.put("success", true);
        ObjectNode user = root.putObject("user");
        user.put("username", username);
        user.put("isAdmin", u.isAdmin);
        user.put("permissions", u.permissions);
        user.put("permissionsText", UserManager.permissionsToString(u.permissions));
        user.set("permissionFlags", permissionFlags(u.permissions));
        root.put("watermarkEnabled", watermark.enabled);
        HttpUtil.ok(ex, Json.M.writeValueAsString(root));
    }

    // ==================== user pages API ====================

    private void databaseList(HttpExchange ex) throws IOException {
        if (!requireUser(ex)) return;
        ObjectNode root = Json.obj();
        root.put("success", true);
        ArrayNode arr = root.putArray("databases");
        String active = db.active();
        synchronized (config) {
            for (String d : config.databases) {
                ObjectNode o = arr.addObject();
                o.put("path", d);
                o.put("name", ApprovalDb.displayName(d));
                o.put("remote", ApprovalDb.isRemote(d));
                o.put("active", d.equals(active));
            }
        }
        HttpUtil.ok(ex, Json.M.writeValueAsString(root));
    }

    private void databaseSelect(HttpExchange ex) throws IOException {
        if (!requireUser(ex)) return;
        String path = HttpUtil.query(ex).get("path");
        if (path == null || path.isEmpty()) { HttpUtil.error(ex, 400, "缺少path参数"); return; }
        boolean ok = db.select(path);
        ObjectNode o = Json.obj();
        o.put("success", ok);
        if (!ok) o.put("error", "加载数据库失败");
        HttpUtil.ok(ex, Json.M.writeValueAsString(o));
    }

    private ObjectNode recordFileJson(ApprovalDb.Record r, int perms) {
        ObjectNode item = Json.obj();
        item.put("id", r.id);
        item.put("mode", "approval");
        item.put("filename", r.receiveNumber);
        item.put("receiveNumber", r.receiveNumber);
        item.put("wordCode", r.wordCode);
        item.put("summary", r.summary);
        item.put("department", r.department);
        item.put("fileCategory", r.fileCategory);
        item.put("receiveChannel", r.receiveChannel);
        item.put("fileReceiveDate", r.fileReceiveDate);
        item.put("emergencyLevel", r.emergencyLevel);
        item.put("secretLevel", r.secretLevel);
        item.put("leaderInstruction", r.leaderInstruction);
        item.put("suggestion", r.suggestion);
        item.put("processResult", r.processResult);
        item.put("ownerClient", "server");
        item.put("relativePath", r.receiveNumber);
        // createTime from DB (used for sorting). Fallback to receive date when the schema has no timestamp (SQLite).
        item.put("createTime", r.createTime.isEmpty() ? r.fileReceiveDate : r.createTime);
        item.put("modifyTime", r.modifyTime.isEmpty() ? r.fileReceiveDate : r.modifyTime);
        item.put("size", 0);
        item.put("humanSize", "");
        item.put("previewSupported", true);
        return item;
    }

    private void fileList(HttpExchange ex) throws IOException {
        String username = currentUser(ex);
        if (username == null) { HttpUtil.error(ex, 401, "未登录"); return; }
        if (!hasPerm(username, UserManager.VIEW_FILE_LIST)) { HttpUtil.error(ex, 403, "无权限浏览文件列表"); return; }
        if (db.isRemoteActive()) db.refreshIfStale(5000);

        int perms = UserManager.get().permissionsOf(username);
        ObjectNode root = Json.obj();
        root.put("success", true);
        root.put("mode", "approval");
        ArrayNode arr = root.putArray("files");
        List<ApprovalDb.Record> list = new ArrayList<>(db.records());
        for (ApprovalDb.Record r : list) arr.add(recordFileJson(r, perms));
        HttpUtil.ok(ex, Json.M.writeValueAsString(root));
    }

    private void fileSearch(HttpExchange ex) throws IOException {
        String username = currentUser(ex);
        if (username == null) { HttpUtil.error(ex, 401, "未登录"); return; }
        if (!hasPerm(username, UserManager.VIEW_FILE_LIST)) { HttpUtil.error(ex, 403, "无权限浏览文件列表"); return; }
        String q = HttpUtil.query(ex).getOrDefault("q", "").trim();
        int perms = UserManager.get().permissionsOf(username);
        ObjectNode root = Json.obj();
        root.put("success", true);
        root.put("mode", "approval");
        ArrayNode arr = root.putArray("files");
        for (ApprovalDb.Record r : ApprovalDb.search(db.records(), q)) arr.add(recordFileJson(r, perms));
        HttpUtil.ok(ex, Json.M.writeValueAsString(root));
    }

    /** Web全文搜索: searches all record fields of the active database (approval mode). */
    private void contentSearch(HttpExchange ex) throws IOException {
        String username = currentUser(ex);
        if (username == null) { HttpUtil.error(ex, 401, "未登录"); return; }
        if (!hasPerm(username, UserManager.VIEW_FILE_LIST)) { HttpUtil.error(ex, 403, "无权限浏览文件列表"); return; }
        JsonNode body = jsonBody(ex);
        if (body == null) { HttpUtil.error(ex, 400, "Invalid JSON"); return; }
        String query = Json.text(body, "query").trim();
        if (query.isEmpty()) { HttpUtil.error(ex, 400, "Query parameter is required"); return; }
        int perms = UserManager.get().permissionsOf(username);
        List<ApprovalDb.Record> hits = ApprovalDb.search(db.records(), query);
        ObjectNode root = Json.obj();
        root.put("success", true);
        root.put("query", query);
        root.put("mode", "approval");
        root.put("totalResults", hits.size());
        ArrayNode arr = root.putArray("results");
        for (ApprovalDb.Record r : hits) arr.add(recordFileJson(r, perms));
        audit.log(username, AuditLogger.SEARCH_FILES, query, HttpUtil.clientIp(ex), true);
        HttpUtil.ok(ex, Json.M.writeValueAsString(root));
    }

    private ApprovalDb.Record findRecord(String id) {
        return ApprovalDb.byId(db.records(), id == null ? "" : id.trim());
    }

    private void fileDownload(HttpExchange ex) throws IOException {
        String username = currentUser(ex);
        if (username == null) { HttpUtil.error(ex, 401, "未登录"); return; }
        String id = HttpUtil.query(ex).getOrDefault("id", "").trim();
        String format = HttpUtil.query(ex).getOrDefault("format", "").trim().toLowerCase();
        boolean wantPdf = "pdf".equals(format);
        if (!hasPerm(username, wantPdf ? UserManager.DOWNLOAD_PDF : UserManager.DOWNLOAD_DOC)) {
            HttpUtil.error(ex, 403, wantPdf ? "无权限下载 PDF" : "无权限下载 Word"); return;
        }
        ApprovalDb.Record r = findRecord(id);
        if (r == null) { HttpUtil.error(ex, 404, "找不到该批办单记录"); return; }
        try {
            byte[] docx = watermarkService.fillDocx(r);
            String base = ApprovalDb.safeFileName(r.receiveNumber);
            if ("pdf".equals(format)) {
                byte[] pdf = watermarkService.toPdf(docx);
                audit.log(username, AuditLogger.DOWNLOAD_FILE, r.receiveNumber, HttpUtil.clientIp(ex), true);
                HttpUtil.attachment(ex, base + ".pdf", "application/pdf", pdf);
            } else {
                audit.log(username, AuditLogger.DOWNLOAD_FILE, r.receiveNumber, HttpUtil.clientIp(ex), true);
                HttpUtil.attachment(ex, base + ".docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document", docx);
            }
        } catch (Exception e) {
            Log.error("生成下载文档失败 " + id, e);
            HttpUtil.error(ex, 500, "生成文档失败: " + e.getMessage());
        }
    }

    private void batchDownload(HttpExchange ex) throws IOException {
        String username = currentUser(ex);
        if (username == null) { HttpUtil.error(ex, 401, "未登录"); return; }
        String idsParam = HttpUtil.query(ex).getOrDefault("ids", "");
        if (idsParam.isEmpty()) { HttpUtil.error(ex, 400, "Missing ids parameter"); return; }
        String format = HttpUtil.query(ex).getOrDefault("format", "").trim().toLowerCase();
        boolean wantPdf = "pdf".equals(format);
        if (!hasPerm(username, wantPdf ? UserManager.BATCH_PDF : UserManager.BATCH_DOC)) {
            HttpUtil.error(ex, 403, wantPdf ? "无权限批量下载 PDF" : "无权限批量下载 Word"); return;
        }
        List<String> ids = new ArrayList<>();
        for (String s : idsParam.split(",")) if (!s.trim().isEmpty()) ids.add(s.trim());
        if (ids.isEmpty()) { HttpUtil.error(ex, 400, "No file IDs provided"); return; }

        List<ApprovalDb.Record> found = new ArrayList<>();
        for (String id : ids) {
            ApprovalDb.Record r = findRecord(id);
            if (r != null) found.add(r);
        }
        if (found.isEmpty()) { HttpUtil.error(ex, 404, "No documents could be generated"); return; }

        // Synchronous generation is simpler and matches the old single-file shortcut:
        // 1 record -> direct download; several -> ZIP.
        try {
            List<String[]> entries = new ArrayList<>(); // name, contentType, bytes
            List<byte[]> data = new ArrayList<>();
            for (ApprovalDb.Record r : found) {
                byte[] docx = watermarkService.fillDocx(r);
                String base = ApprovalDb.safeFileName(r.receiveNumber);
                if ("pdf".equals(format)) {
                    entries.add(new String[]{base + ".pdf", "application/pdf"});
                    data.add(watermarkService.toPdf(docx));
                } else {
                    entries.add(new String[]{base + ".docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"});
                    data.add(docx);
                }
                audit.log(username, AuditLogger.DOWNLOAD_FILE, r.receiveNumber, HttpUtil.clientIp(ex), true);
            }
            if (entries.size() == 1) {
                HttpUtil.attachment(ex, entries.get(0)[0], entries.get(0)[1], data.get(0));
                return;
            }
            java.io.ByteArrayOutputStream zb = new java.io.ByteArrayOutputStream();
            try (java.util.zip.ZipOutputStream zout = new java.util.zip.ZipOutputStream(zb, StandardCharsets.UTF_8)) {
                for (int i = 0; i < entries.size(); i++) {
                    zout.putNextEntry(new java.util.zip.ZipEntry(entries.get(i)[0]));
                    zout.write(data.get(i));
                    zout.closeEntry();
                }
            }
            HttpUtil.attachment(ex, "批办单_" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss")) + ".zip",
                    "application/zip", zb.toByteArray());
        } catch (Exception e) {
            Log.error("批量下载失败", e);
            HttpUtil.error(ex, 500, "批量下载失败: " + e.getMessage());
        }
    }

    private void filePreview(HttpExchange ex) throws IOException {
        String username = currentUser(ex);
        if (username == null) { HttpUtil.error(ex, 401, "未登录"); return; }
        if (!hasPerm(username, UserManager.PREVIEW_FILE)) { HttpUtil.error(ex, 403, "无权限预览文件"); return; }
        String id = HttpUtil.query(ex).getOrDefault("id", "").trim();
        ApprovalDb.Record r = findRecord(id);
        if (r == null) { HttpUtil.html(ex, 404, "<div class=\"empty\">找不到该批办单记录</div>"); return; }
        audit.log(username, AuditLogger.PREVIEW_FILE, r.receiveNumber, HttpUtil.clientIp(ex), true);
        String html = HttpUtil.readResource("/web/预览批办单.html");
        if (html == null) { HttpUtil.html(ex, 500, "<div style='padding:24px;color:#991b1b'>找不到HTML模板文件</div>"); return; }
        StringBuilder data = new StringBuilder("{");
        field(data, "laiwenDanwei", r.department);
        field(data, "laiwenZihao", r.wordCode);
        field(data, "shouwenRiqi", ApprovalDb.formatDate(r.fileReceiveDate));
        field(data, "laiwenLeixing", r.fileCategory);
        field(data, "shouwenTujing", r.receiveChannel);
        field(data, "jinjiChengdu", r.emergencyLevel);
        field(data, "miJi", r.secretLevel);
        field(data, "shouwenBianhao", r.receiveNumber);
        field(data, "wenjianBiaoti", r.summary);
        field(data, "lingdaoPishi", r.leaderInstruction);
        field(data, "niBanYijian", r.suggestion);
        rawField(data, "chuanYueNames", "[]");
        rawField(data, "chuanYueDates", "[]");
        field(data, "banliJieguo", r.processResult);
        data.append('}');
        String inject = "<script>\nif(document.fonts && document.fonts.ready){\n  document.fonts.ready.then(function(){ fillForm(" + data + "); });\n}else{\n  setTimeout(function(){ fillForm(" + data + "); }, 200);\n}\n</script>\n</body>";
        int idx = html.toLowerCase().lastIndexOf("</body>");
        String out = idx >= 0 ? html.substring(0, idx) + inject + html.substring(idx + 7) : html + inject;
        HttpUtil.html(ex, 200, out);
    }

    private static void field(StringBuilder sb, String key, String value) {
        if (sb.charAt(sb.length() - 1) != '{') sb.append(',');
        sb.append('"').append(key).append("\":\"").append(jsEscape(value)).append('"');
    }

    private static void rawField(StringBuilder sb, String key, String rawJson) {
        if (sb.charAt(sb.length() - 1) != '{') sb.append(',');
        sb.append('"').append(key).append("\":").append(rawJson);
    }

    private static String jsEscape(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder();
        for (char c : s.toCharArray()) {
            switch (c) {
                case '\\': sb.append("\\\\"); break;
                case '"': sb.append("\\\""); break;
                case '\n': sb.append("\\n"); break;
                case '\r': break;
                case '\t': sb.append("\\t"); break;
                case '<': sb.append("\\u003c"); break;
                case '>': sb.append("\\u003e"); break;
                case '\u2028': sb.append("\\u2028"); break;
                case '\u2029': sb.append("\\u2029"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.toString();
    }

    private void printLog(HttpExchange ex) throws IOException {
        String username = currentUser(ex);
        if (username == null) { HttpUtil.error(ex, 401, "未登录"); return; }
        if (!hasPerm(username, UserManager.PRINT_FILE)) { HttpUtil.error(ex, 403, "无权限打印文件"); return; }
        JsonNode body = jsonBody(ex);
        String target = body == null ? "" : Json.text(body, "target");
        audit.log(username, AuditLogger.PRINT_FILE, target, HttpUtil.clientIp(ex), true);
        HttpUtil.ok(ex, "{\"success\":true}");
    }

    // ==================== watermark (user page) ====================

    private void watermarkGenerate(HttpExchange ex) throws IOException {
        String username = currentUser(ex);
        if (username == null) { HttpUtil.error(ex, 401, "未登录"); return; }
        if (!hasPerm(username, UserManager.WATERMARK_EXPORT)) { HttpUtil.error(ex, 403, "无权限导出水印文档"); return; }
        JsonNode body = jsonBody(ex);
        if (body == null) { HttpUtil.error(ex, 400, "无效的请求参数"); return; }
        String id = Json.text(body, "id");
        ApprovalDb.Record r = findRecord(id);
        if (r == null) { HttpUtil.error(ex, 404, "找不到该批办单记录"); return; }

        try {
            WatermarkService.Result result = watermarkService.generate(r);
            if (!result.success) {
                HttpUtil.error(ex, 500, result.error.isEmpty() ? "生成水印失败" : result.error);
                return;
            }
            audit.log(username, AuditLogger.DOWNLOAD_FILE, r.receiveNumber + " (水印导出)", HttpUtil.clientIp(ex), true);
            if (result.zip) {
                HttpUtil.attachment(ex, result.zipFileName, "application/zip", result.zipData);
            } else {
                WmSession session = new WmSession();
                session.files.addAll(result.files);
                String sid = UUID.randomUUID().toString().replace("-", "");
                wmSessions.put(sid, session);
                ObjectNode o = Json.obj();
                o.put("success", true);
                o.put("mode", "individual");
                o.put("sessionId", sid);
                ArrayNode arr = o.putArray("files");
                for (WatermarkService.Generated g : result.files) arr.add(g.filename);
                HttpUtil.ok(ex, Json.M.writeValueAsString(o));
            }
        } catch (Exception e) {
            Log.error("水印生成异常", e);
            HttpUtil.error(ex, 500, "生成水印失败: " + e.getMessage());
        }
    }

    private void watermarkDownload(HttpExchange ex) throws IOException {
        String username = currentUser(ex);
        if (username == null) { HttpUtil.error(ex, 401, "未登录"); return; }
        if (!hasPerm(username, UserManager.WATERMARK_EXPORT)) { HttpUtil.error(ex, 403, "无权限导出水印文档"); return; }
        Map<String, String> q = HttpUtil.query(ex);
        String sid = q.getOrDefault("sessionId", "");
        String fileName = q.getOrDefault("fileName", "");
        if (sid.isEmpty() || fileName.isEmpty()) { HttpUtil.error(ex, 400, "缺少sessionId或fileName参数"); return; }
        WmSession session = wmSessions.get(sid);
        if (session == null) { HttpUtil.error(ex, 404, "会话不存在或已过期"); return; }
        synchronized (session) {
            WatermarkService.Generated found = null;
            for (WatermarkService.Generated g : session.files) if (g.filename.equals(fileName)) { found = g; break; }
            if (found == null) { HttpUtil.error(ex, 404, "文件不存在"); return; }
            session.lastAccess = System.currentTimeMillis();
            HttpUtil.attachment(ex, found.filename, found.contentType, found.data);
        }
    }

    // ==================== admin console API ====================

    private void adminConfig(HttpExchange ex) throws IOException {
        UserManager.User admin = requireAdmin(ex);
        if (admin == null) return;
        if ("GET".equalsIgnoreCase(ex.getRequestMethod())) {
            ObjectNode root = Json.obj();
            root.put("success", true);
            ObjectNode cfg = root.putObject("config");
            cfg.put("port", config.port);
            root.put("dataDir", dataDir.toString());
            root.put("version", Main.VERSION);
            root.set("watermark", watermark.toJson());
            HttpUtil.ok(ex, Json.M.writeValueAsString(root));
            return;
        }
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) { HttpUtil.error(ex, 405, "Method Not Allowed"); return; }
        JsonNode body = jsonBody(ex);
        if (body == null) { HttpUtil.error(ex, 400, "无效的请求参数"); return; }
        boolean needRestart = false;
        synchronized (config) {
            if (body.has("port")) {
                int p = body.get("port").asInt(config.port);
                if (p < 1024 || p > 65535) { HttpUtil.error(ex, 400, "端口范围需为 1024-65535"); return; }
                if (p != config.port) needRestart = true;
                config.port = p;
            }
            config.save();
        }
        ObjectNode o = Json.obj();
        o.put("success", true);
        o.put("msg", needRestart ? "配置已保存，端口变更将在重启服务后生效" : "配置已保存");
        o.put("restartRequired", needRestart);
        HttpUtil.ok(ex, Json.M.writeValueAsString(o));
    }

    private void adminUsers(HttpExchange ex) throws IOException {
        UserManager.User admin = requireAdmin(ex);
        if (admin == null) return;
        ObjectNode root = Json.obj();
        root.put("success", true);
        ArrayNode arr = root.putArray("users");
        for (UserManager.User u : UserManager.get().all()) {
            ObjectNode o = arr.addObject();
            o.put("username", u.username);
            o.put("isAdmin", u.isAdmin);
            o.put("isActive", u.isActive);
            o.put("permissions", u.permissions);
            o.put("permissionsText", UserManager.permissionsToString(u.permissions));
            o.set("permissionFlags", permissionFlags(u.permissions));
            o.put("createdAt", u.createdAt);
        }
        HttpUtil.ok(ex, Json.M.writeValueAsString(root));
    }

    private void adminUserSave(HttpExchange ex) throws IOException {
        UserManager.User admin = requireAdmin(ex);
        if (admin == null) return;
        JsonNode body = jsonBody(ex);
        if (body == null) { HttpUtil.error(ex, 400, "无效的请求参数"); return; }
        String username = Json.text(body, "username").trim();
        if (username.isEmpty()) { HttpUtil.error(ex, 400, "用户名不能为空"); return; }
        boolean creating = !body.has("editing") || !body.get("editing").asBoolean();
        boolean isAdmin = Json.bool(body, "isAdmin", false);
        boolean isActive = Json.bool(body, "isActive", true);
        int permissions = body.has("permissions") ? body.get("permissions").asInt(UserManager.PRESET_DOWNLOAD) : UserManager.PRESET_DOWNLOAD;
        String password = Json.text(body, "password", "");
        if (creating) {
            if (password.isEmpty()) { HttpUtil.error(ex, 400, "密码不能为空"); return; }
            if (!UserManager.get().add(username, password, isAdmin, permissions)) {
                HttpUtil.error(ex, 409, "用户添加失败，用户名可能已存在");
                return;
            }
        } else {
            UserManager.User existing = UserManager.get().get(username);
            if (existing == null) { HttpUtil.error(ex, 404, "用户不存在"); return; }
            if (!"admin".equals(username)) {
                UserManager.get().setAdmin(username, isAdmin);
                UserManager.get().setActive(username, isActive);
            }
            UserManager.get().setPermissions(username, permissions);
            if (!password.isEmpty()) {
                UserManager.get().updatePassword(username, password);
                auth.logoutUser(username);
            }
            if (!isActive && !"admin".equals(username)) auth.logoutUser(username);
        }
        UserManager.get().save();
        audit.log(admin.username, AuditLogger.ADMIN, (creating ? "添加用户 " : "编辑用户 ") + username, HttpUtil.clientIp(ex), true);
        HttpUtil.ok(ex, "{\"success\":true,\"msg\":\"保存成功\"}");
    }

    private void adminUserDelete(HttpExchange ex) throws IOException {
        UserManager.User admin = requireAdmin(ex);
        if (admin == null) return;
        JsonNode body = jsonBody(ex);
        if (body == null) { HttpUtil.error(ex, 400, "无效的请求参数"); return; }
        String username = Json.text(body, "username");
        if ("admin".equals(username)) { HttpUtil.error(ex, 400, "不能删除默认管理员账户"); return; }
        if (username.equals(admin.username)) { HttpUtil.error(ex, 400, "不能删除当前登录账户"); return; }
        if (!UserManager.get().remove(username)) { HttpUtil.error(ex, 404, "用户不存在"); return; }
        UserManager.get().save();
        auth.logoutUser(username);
        audit.log(admin.username, AuditLogger.ADMIN, "删除用户 " + username, HttpUtil.clientIp(ex), true);
        HttpUtil.ok(ex, "{\"success\":true,\"msg\":\"用户已删除\"}");
    }

    private void adminUserPassword(HttpExchange ex) throws IOException {
        UserManager.User admin = requireAdmin(ex);
        if (admin == null) return;
        JsonNode body = jsonBody(ex);
        if (body == null) { HttpUtil.error(ex, 400, "无效的请求参数"); return; }
        String username = Json.text(body, "username");
        String password = Json.text(body, "password");
        if (password.isEmpty()) { HttpUtil.error(ex, 400, "新密码不能为空"); return; }
        if (UserManager.get().get(username) == null) { HttpUtil.error(ex, 404, "用户不存在"); return; }
        UserManager.get().updatePassword(username, password);
        UserManager.get().save();
        auth.logoutUser(username);
        audit.log(admin.username, AuditLogger.ADMIN, "修改密码 " + username, HttpUtil.clientIp(ex), true);
        HttpUtil.ok(ex, "{\"success\":true,\"msg\":\"密码已修改\"}");
    }

    private void adminWatermark(HttpExchange ex) throws IOException {
        UserManager.User admin = requireAdmin(ex);
        if (admin == null) return;
        if ("GET".equalsIgnoreCase(ex.getRequestMethod())) {
            ObjectNode root = Json.obj();
            root.put("success", true);
            root.set("config", watermark.toJson());
            HttpUtil.ok(ex, Json.M.writeValueAsString(root));
            return;
        }
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) { HttpUtil.error(ex, 405, "Method Not Allowed"); return; }
        JsonNode body = jsonBody(ex);
        if (body == null) { HttpUtil.error(ex, 400, "无效的请求参数"); return; }
        synchronized (watermark) {
            watermark.updateFromJson(body.has("config") ? body.get("config") : body);
            watermark.save();
        }
        HttpUtil.ok(ex, "{\"success\":true,\"msg\":\"水印设置已保存\"}");
    }

    private void adminAudit(HttpExchange ex) throws IOException {
        UserManager.User admin = requireAdmin(ex);
        if (admin == null) return;
        Map<String, String> q = HttpUtil.query(ex);
        String username = q.getOrDefault("username", "");
        String action = q.getOrDefault("action", "");
        Long start = parseLong(q.get("start"));
        Long end = parseLong(q.get("end"));
        List<AuditLogger.Entry> list = audit.filtered(username, action, start, end);
        ObjectNode root = Json.obj();
        root.put("success", true);
        ArrayNode arr = root.putArray("logs");
        for (AuditLogger.Entry e : list) {
            ObjectNode o = arr.addObject();
            o.put("timestamp", AuditLogger.fmt(e.timestamp));
            o.put("username", e.username);
            o.put("action", e.action);
            o.put("actionText", AuditLogger.actionOf(e.action));
            o.put("target", e.target);
            o.put("ipAddress", e.ipAddress);
            o.put("success", e.success);
        }
        root.put("actions", Json.M.valueToTree(AuditLogger.ACTION_NAMES));
        HttpUtil.ok(ex, Json.M.writeValueAsString(root));
    }

    private static Long parseLong(String s) {
        if (s == null || s.isEmpty()) return null;
        try { return Long.parseLong(s); } catch (Exception e) { return null; }
    }

    private void adminAuditExport(HttpExchange ex) throws IOException {
        UserManager.User admin = requireAdmin(ex);
        if (admin == null) return;
        if ("GET".equalsIgnoreCase(ex.getRequestMethod()) && !HttpUtil.query(ex).containsKey("download")) {
            HttpUtil.ok(ex, audit.exportJson());
            return;
        }
        HttpUtil.attachment(ex, "audit_log.json", "application/json; charset=utf-8",
                audit.exportJson().getBytes(StandardCharsets.UTF_8));
    }

    private void adminAuditClear(HttpExchange ex) throws IOException {
        UserManager.User admin = requireAdmin(ex);
        if (admin == null) return;
        audit.clear();
        HttpUtil.ok(ex, "{\"success\":true,\"msg\":\"审计日志已清空\"}");
    }

    private void adminRestart(HttpExchange ex) throws IOException {
        UserManager.User admin = requireAdmin(ex);
        if (admin == null) return;
        HttpUtil.ok(ex, "{\"success\":true,\"msg\":\"服务器即将重启\"}");
        Thread t = new Thread(() -> {
            try { Thread.sleep(300); } catch (InterruptedException ignored) { }
            serverControl.requestRestart();
        }, "restart");
        t.setDaemon(false);
        t.start();
    }

    private void adminDatabaseAdd(HttpExchange ex) throws IOException {
        UserManager.User admin = requireAdmin(ex);
        if (admin == null) return;
        JsonNode body = jsonBody(ex);
        if (body == null) { HttpUtil.error(ex, 400, "无效的请求参数"); return; }
        String raw = Json.text(body, "path", "").trim();
        boolean remote = Json.bool(body, "remote", false) || raw.startsWith("tcp://");
        String dbPath;
        if (remote) {
            String host = Json.text(body, "host", "").trim();
            int port = Json.integer(body, "port", 9092);
            String path = Json.text(body, "remotePath", "").trim();
            String user = Json.text(body, "user", "sa");
            String password = Json.text(body, "password", "");
            if (host.isEmpty() || path.isEmpty()) { HttpUtil.error(ex, 400, "IP 和数据库路径不能为空"); return; }
            if (!path.startsWith("/")) path = "/" + path;
            if (port < 1 || port > 65535) { HttpUtil.error(ex, 400, "端口无效"); return; }
            dbPath = "tcp://" + user + (password.isEmpty() ? "" : ":" + password) + "@" + host + ":" + port + path;
        } else {
            dbPath = AppConfig.normalizeDbPath(raw);
            if (dbPath.isEmpty()) { HttpUtil.error(ex, 400, "数据库路径不能为空"); return; }
            if (!Files.exists(java.nio.file.Paths.get(dbPath + ".mv.db")) && !Files.exists(java.nio.file.Paths.get(dbPath + ".db"))) {
                HttpUtil.error(ex, 400, "找不到数据库文件: " + dbPath + ".mv.db 或 " + dbPath + ".db");
                return;
            }
        }
        String err = DbManager.testConnection(dbPath);
        if (err != null) { HttpUtil.error(ex, 400, "连接数据库失败: " + err); return; }
        if (!db.add(dbPath)) { HttpUtil.error(ex, 400, "数据库已存在或添加失败"); return; }
        if (Json.bool(body, "select", true)) db.select(dbPath);
        ObjectNode o = Json.obj();
        o.put("success", true);
        o.put("path", dbPath);
        o.put("msg", "数据库已添加");
        HttpUtil.ok(ex, Json.M.writeValueAsString(o));
    }

    private void adminDatabaseRemove(HttpExchange ex) throws IOException {
        UserManager.User admin = requireAdmin(ex);
        if (admin == null) return;
        JsonNode body = jsonBody(ex);
        if (body == null) { HttpUtil.error(ex, 400, "无效的请求参数"); return; }
        String path = Json.text(body, "path", "");
        if (!db.remove(path)) { HttpUtil.error(ex, 404, "数据库不存在"); return; }
        HttpUtil.ok(ex, "{\"success\":true,\"msg\":\"数据库已移除\"}");
    }

    private void adminDatabaseRefresh(HttpExchange ex) throws IOException {
        UserManager.User admin = requireAdmin(ex);
        if (admin == null) return;
        JsonNode body = jsonBody(ex);
        if (body == null) { HttpUtil.error(ex, 400, "无效的请求参数"); return; }
        String path = Json.text(body, "path", "");
        boolean ok = path.isEmpty() ? db.refreshNow(null) : db.refreshNow(path);
        if (!ok) { HttpUtil.error(ex, 400, "刷新数据库失败"); return; }
        ObjectNode o = Json.obj();
        o.put("success", true);
        o.put("count", db.records().size());
        o.put("msg", "数据库已刷新");
        HttpUtil.ok(ex, Json.M.writeValueAsString(o));
    }

    /** Browse server-side directories for *.mv.db H2 files / *.db SQLite files (admin database picker). */
    private void adminDatabaseBrowse(HttpExchange ex) throws IOException {
        UserManager.User admin = requireAdmin(ex);
        if (admin == null) return;
        String dirParam = HttpUtil.query(ex).getOrDefault("dir", "");
        Path dir;
        if (dirParam.isEmpty()) {
            dir = dataDir;
        } else {
            dir = java.nio.file.Paths.get(dirParam).toAbsolutePath().normalize();
        }
        if (!Files.isDirectory(dir)) { HttpUtil.error(ex, 400, "目录不存在: " + dir); return; }
        ObjectNode root = Json.obj();
        root.put("success", true);
        root.put("dir", dir.toString());
        Path parent = dir.getParent();
        root.put("parent", parent == null ? "" : parent.toString());
        ArrayNode dirs = root.putArray("dirs");
        ArrayNode files = root.putArray("files");
        try (java.util.stream.Stream<Path> s = Files.list(dir)) {
            List<Path> list = new ArrayList<>();
            s.forEach(list::add);
            list.sort((a, b) -> a.getFileName().toString().compareToIgnoreCase(b.getFileName().toString()));
            for (Path p : list) {
                String name = p.getFileName().toString();
                if (Files.isDirectory(p)) {
                    if (!name.startsWith(".")) dirs.add(p.toString());
                } else if (name.endsWith(".mv.db") || (name.endsWith(".db") && !name.endsWith(".mv.db") && !name.endsWith(".trace.db"))) {
                    String base = name.endsWith(".mv.db") ? name.substring(0, name.length() - 6) : name.substring(0, name.length() - 3);
                    ObjectNode o = files.addObject();
                    o.put("name", name);
                    o.put("path", dir.resolve(base).toString());
                    o.put("size", Files.size(p));
                    o.put("mtime", Files.getLastModifiedTime(p).toMillis());
                }
            }
        } catch (Exception e) {
            HttpUtil.error(ex, 400, "无法读取目录: " + e.getMessage());
            return;
        }
        HttpUtil.ok(ex, Json.M.writeValueAsString(root));
    }

    private void adminServerLog(HttpExchange ex) throws IOException {
        UserManager.User admin = requireAdmin(ex);
        if (admin == null) return;
        Path logFile = dataDir.resolve("logs").resolve("server.log");
        List<String> lines = new ArrayList<>();
        if (Files.isRegularFile(logFile)) {
            List<String> all = Files.readAllLines(logFile, StandardCharsets.UTF_8);
            int from = Math.max(0, all.size() - 400);
            lines = all.subList(from, all.size());
        }
        ObjectNode o = Json.obj();
        o.put("success", true);
        ArrayNode arr = o.putArray("lines");
        for (String l : lines) arr.add(l);
        HttpUtil.ok(ex, Json.M.writeValueAsString(o));
    }

    private String readTextFile(Path p) {
        try {
            return Files.isRegularFile(p) ? new String(Files.readAllBytes(p), StandardCharsets.UTF_8) : "";
        } catch (Exception e) {
            return "";
        }
    }

    private void writeTextFile(Path p, String text) throws IOException {
        Files.write(p, text.getBytes(StandardCharsets.UTF_8));
    }

    private void adminSyncSettings(HttpExchange ex) throws IOException {
        UserManager.User admin = requireAdmin(ex);
        if (admin == null) return;
        String method = ex.getRequestMethod().toUpperCase();
        if ("GET".equals(method)) {
            String text = readTextFile(dataDir.resolve("sync_settings.json"));
            if (text.trim().isEmpty()) {
                text = "{\"intervalMinutes\":15,\"yearMode\":\"auto\",\"year\":"
                        + java.time.LocalDate.now().getYear() + ",\"autoSwitch\":true}";
            }
            HttpUtil.ok(ex, "{\"success\":true,\"settings\":" + text + "}");
            return;
        }
        JsonNode body = jsonBody(ex);
        if (body == null) { HttpUtil.error(ex, 400, "无效的请求参数"); return; }
        int minutes = Json.integer(body, "intervalMinutes", 15);
        if (minutes < 1) minutes = 1;
        if (minutes > 120) minutes = 120;
        String mode = "manual".equalsIgnoreCase(Json.text(body, "yearMode", "auto")) ? "manual" : "auto";
        int currentYear = java.time.LocalDate.now().getYear();
        int year = Json.integer(body, "year", currentYear);
        if (year < 2020 || year > 2100) year = currentYear;
        boolean autoSwitch = Json.bool(body, "autoSwitch", true);
        String json = "{\"intervalMinutes\":" + minutes + ",\"yearMode\":\"" + mode
                + "\",\"year\":" + year + ",\"autoSwitch\":" + autoSwitch + "}";
        writeTextFile(dataDir.resolve("sync_settings.json"), json);
        HttpUtil.ok(ex, "{\"success\":true,\"settings\":" + json + "}");
    }

    private void adminSyncNow(HttpExchange ex) throws IOException {
        UserManager.User admin = requireAdmin(ex);
        if (admin == null) return;
        writeTextFile(dataDir.resolve("sync_trigger"), "");
        HttpUtil.ok(ex, "{\"success\":true,\"msg\":\"已触发立即同步\"}");
    }

    private void adminSyncStatus(HttpExchange ex) throws IOException {
        UserManager.User admin = requireAdmin(ex);
        if (admin == null) return;
        String text = readTextFile(dataDir.resolve("sync_status.json"));
        if (text.trim().isEmpty()) text = "{\"success\":false,\"message\":\"尚无同步记录\"}";
        HttpUtil.ok(ex, "{\"success\":true,\"status\":" + text + "}");
    }
}
