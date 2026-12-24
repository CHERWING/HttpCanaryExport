package com.hcyexport.module;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Set;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * 在 HttpCanary 进程内读取它自己的历史记录并导出。
 *
 * 数据两处：databases/app 的 HTTP_CAPTURE_RECORD 表（SESSION_ID/TIME/APP/URL 等索引）
 * + 外部 cache 里的 http_req_<uuid>.hcy / http_rsp_<uuid>.hcy（原始报文），按 UUID 合并。
 * 因为代码运行在 HttpCanary 进程里，读私有数据库不需要 root 权限。
 */
public final class Exporter {
    private static final String TAG = "HcyExport";
    private static final Pattern UUID_RE = Pattern.compile(
            "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private static final Pattern REQ_RE = Pattern.compile(
            "^(GET|POST|PUT|DELETE|HEAD|OPTIONS|PATCH|TRACE|CONNECT)\\s+(\\S+)\\s+HTTP/([\\d.]+)");
    private static final Pattern RSP_RE = Pattern.compile(
            "^HTTP/([\\d.]+)\\s+(\\d{3})(?:\\s+(.*))?$");
    private static final Charset LATIN1 = Charset.forName("ISO-8859-1");
    private static final Charset UTF8 = Charset.forName("UTF-8");

    private Exporter() {
    }

    public static final class Result {
        public int count;
        public int withBody;
        public String harPath;
        public String jsonPath;
        public Uri harUri;
        /** 单次会话导出时的匹配方式说明，如「按会话 ID 精确匹配」。 */
        public String matchedBy;
        /** 本次导出是否已清洗 Cookie/Token 等敏感信息。 */
        public boolean redacted;
    }

    static final class SessionInfo {
        String id;
        long timeMs;
    }

    static final class Collected {
        final List<Record> records = new ArrayList<>();
        final List<SessionInfo> sessions = new ArrayList<>();
    }

    static final class Message {
        String startLine = "";
        String method;
        String target;
        String version;
        String reason = "";
        int status;
        final List<String[]> headers = new ArrayList<>();
        byte[] body = new byte[0];

        String header(String name) {
            for (String[] h : headers) {
                if (h[0].equalsIgnoreCase(name)) return h[1];
            }
            return null;
        }
    }

    static final class Record {
        String sessionId;
        String app;
        String url;
        String method;
        Integer status;
        long timeMs;
        Message request;
        Message response;
        JSONObject rawDb;
        /** 所属抓包会话（CAPTURE_SESSION 的 ID），靠外键值匹配自动发现。 */
        String captureSessionId;
        /** 是否收藏，靠收藏标志列/收藏表自动发现。 */
        boolean favorite;
    }

    // ---------------------------------------------------------------- 入口

    /** limit <= 0 表示全部；否则只导最近 limit 条。 */
    public static Result export(Context context, int limit) throws Exception {
        return export(context, limit, null);
    }

    public static Result export(Context context, int limit,
                                Boolean redactOverride) throws Exception {
        List<Record> records = collect(context);
        if (records.isEmpty()) {
            throw new IOException("没读到任何历史记录：数据库和 cache 都是空的，"
                    + "确认 HttpCanary 里确实有历史抓包。");
        }
        if (limit > 0 && records.size() > limit) {
            records = new ArrayList<>(records.subList(records.size() - limit, records.size()));
        }
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        return writeRecords(context, records, "httpcanary_" + stamp,
                resolveRedact(context, redactOverride));
    }

    /**
     * 导出历史列表里某一次抓包会话（滑动某一行时调用）。
     * dateText 形如列表里显示的 "12-18 11:33:05"，durationText 形如 "13s 887ms"。
     *
     * 匹配策略（从精确到兜底）：
     * 1. 在 CAPTURE_SESSION 里按开始时间找到该会话，再按记录表里指向它的
     *    外键列（自动发现哪一列的值等于会话 ID）精确筛记录；
     * 2. 找不到外键时，按 [会话开始, 开始+持续时间] 的时间窗口筛记录。
     */
    public static Result exportSession(Context context, String dateText,
                                       int expectedCount, String durationText)
            throws Exception {
        return exportSession(context, dateText, expectedCount, durationText, null);
    }

    public static Result exportSession(Context context, String dateText,
                                       int expectedCount, String durationText,
                                       Boolean redactOverride)
            throws Exception {
        return exportSessionWithRules(context, dateText, expectedCount,
                durationText, resolveRedact(context, redactOverride));
    }

    /** rules 为 null 表示原样导出；非 null 按这套规则清洗。 */
    public static Result exportSessionWithRules(Context context,
                                                String dateText,
                                                int expectedCount,
                                                String durationText,
                                                Redactor.Rules rules)
            throws Exception {
        long targetMs = parseListDateMs(dateText);
        Collected collected = collectInternal(context);
        SessionMatch match = findSessionRecords(
                collected, dateText, durationText);
        List<Record> filtered = match.records;
        String matchedBy = match.matchedBy;
        SessionInfo session = match.session;
        Log.i(TAG, "exportSession " + dateText + " expected=" + expectedCount
                + " matched=" + filtered.size() + " via " + matchedBy
                + " session=" + (session == null ? "null" : session.id));
        if (filtered.isEmpty()) {
            throw new IOException("没匹配到 " + dateText + " 这次抓包的记录"
                    + "（会话表 " + collected.sessions.size() + " 条，"
                    + "记录表 " + collected.records.size() + " 条）。"
                    + "把 LSPosed 日志里 HcyExport 的输出发给开发者看看。");
        }
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                .format(new Date(targetMs));
        Result result = writeRecords(context, filtered,
                "httpcanary_" + stamp + "_session", rules);
        result.matchedBy = matchedBy
                + (expectedCount > 0 && expectedCount != filtered.size()
                        ? "（列表显示 " + expectedCount + " 条，实际导出 "
                                + filtered.size() + " 条）" : "");
        return result;
    }

    /** 按 CAPTURE_SESSION 的 ID 直接导出该会话（MCP 用）。 */
    public static Result exportSessionById(Context context, String sessionId)
            throws Exception {
        return exportSessionById(context, sessionId, null);
    }

    public static Result exportSessionById(Context context, String sessionId,
                                           Boolean redactOverride)
            throws Exception {
        Collected collected = collectInternal(context);
        List<Record> filtered = new ArrayList<>();
        for (Record r : collected.records) {
            if (sessionId != null && sessionId.equals(r.captureSessionId)) {
                filtered.add(r);
            }
        }
        if (filtered.isEmpty()) {
            throw new IOException("会话 " + sessionId + " 下没有记录"
                    + "（可能外键列没发现，或该会话已被删除）");
        }
        long startMs = filtered.get(0).timeMs;
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                .format(new Date(startMs == 0 ? System.currentTimeMillis() : startMs));
        Result result = writeRecords(context, filtered,
                "httpcanary_" + stamp + "_session",
                resolveRedact(context, redactOverride));
        result.matchedBy = "按会话 ID 精确匹配";
        return result;
    }

    static final class SessionMatch {
        final List<Record> records = new ArrayList<>();
        String matchedBy;
        SessionInfo session;
    }

    /** 按列表日期定位某次会话的记录，匹配策略见 exportSession 注释。 */
    static SessionMatch findSessionRecords(Collected collected, String dateText,
                                           String durationText) {
        long targetMs = parseListDateMs(dateText);
        long durationMs = parseDurationMs(durationText);

        SessionInfo session = null;
        long bestDiff = Long.MAX_VALUE;
        for (SessionInfo si : collected.sessions) {
            if (si.timeMs == 0) continue;
            long diff = Math.abs(si.timeMs - targetMs);
            if (diff < bestDiff) {
                bestDiff = diff;
                session = si;
            }
        }
        if (session != null && bestDiff > 10000) session = null; // 差太远不可信

        List<Record> filtered = new ArrayList<>();
        String matchedBy;
        if (session != null && session.id != null) {
            for (Record r : collected.records) {
                if (session.id.equals(r.captureSessionId)) filtered.add(r);
            }
        }
        if (!filtered.isEmpty()) {
            matchedBy = "按会话 ID 精确匹配";
        } else {
            long start = (session != null ? session.timeMs : targetMs) - 2000;
            long end = (session != null ? session.timeMs : targetMs)
                    + Math.max(durationMs, 0) + 10000;
            for (Record r : collected.records) {
                if (r.timeMs >= start && r.timeMs <= end) filtered.add(r);
            }
            matchedBy = "按时间窗口匹配";
        }
        SessionMatch match = new SessionMatch();
        match.records.addAll(filtered);
        match.matchedBy = matchedBy;
        match.session = session;
        return match;
    }

    /** 列表日期 "MM-dd HH:mm:ss" -> 毫秒；跨年时自动往前推一年。 */
    static long parseListDateMs(String dateText) {
        Matcher m = Pattern.compile(
                "(\\d{1,2})-(\\d{1,2})\\s+(\\d{1,2}):(\\d{2}):(\\d{2})")
                .matcher(dateText == null ? "" : dateText);
        if (!m.find()) return System.currentTimeMillis();
        Calendar cal = Calendar.getInstance();
        cal.set(Calendar.MONTH, Integer.parseInt(m.group(1)) - 1);
        cal.set(Calendar.DAY_OF_MONTH, Integer.parseInt(m.group(2)));
        cal.set(Calendar.HOUR_OF_DAY, Integer.parseInt(m.group(3)));
        cal.set(Calendar.MINUTE, Integer.parseInt(m.group(4)));
        cal.set(Calendar.SECOND, Integer.parseInt(m.group(5)));
        cal.set(Calendar.MILLISECOND, 0);
        long ms = cal.getTimeInMillis();
        if (ms > System.currentTimeMillis() + 86400000L) {
            cal.add(Calendar.YEAR, -1);
            ms = cal.getTimeInMillis();
        }
        return ms;
    }

    /** 持续时间文本 "1hours 22m" / "13s 887ms" / "8m 15s" -> 毫秒。 */
    static long parseDurationMs(String text) {
        if (text == null) return 0;
        long total = 0;
        Matcher h = Pattern.compile("(\\d+)\\s*(?:hours?|h)\\b").matcher(text);
        if (h.find()) total += Long.parseLong(h.group(1)) * 3600000L;
        Matcher min = Pattern.compile("(\\d+)\\s*m(?!s)").matcher(text);
        if (min.find()) total += Long.parseLong(min.group(1)) * 60000L;
        Matcher sec = Pattern.compile("(\\d+)\\s*s\\b").matcher(text);
        if (sec.find()) total += Long.parseLong(sec.group(1)) * 1000L;
        Matcher ms = Pattern.compile("(\\d+)\\s*ms").matcher(text);
        if (ms.find()) total += Long.parseLong(ms.group(1));
        return total;
    }

    /** 清洗规则：开关关或单次覆盖为 false 时返回 null（不清洗）。 */
    private static Redactor.Rules resolveRedact(Context context,
                                                 Boolean override) {
        McpSettings settings = new McpSettings(context);
        boolean enabled = override != null ? override
                : settings.isExportRedact();
        return enabled ? settings.redactRules() : null;
    }

    /** 扫描候选清洗参数：抓包历史里出现过的头名/URL 参数/body 字段及次数。 */
    public static final class RedactCandidate {
        public String name;
        public int count;
        public boolean sensitiveDefault;
        public String sources;
    }

    private static final java.util.Set<String> BENIGN_HEADERS =
            new java.util.HashSet<>(java.util.Arrays.asList(
                    "host", "user-agent", "accept", "accept-encoding",
                    "accept-language", "accept-charset", "connection",
                    "content-type", "content-length", "content-encoding",
                    "cache-control", "pragma", "date", "server", "vary",
                    "transfer-encoding", "keep-alive", "referer", "origin",
                    "sec-fetch-mode", "sec-fetch-site", "sec-fetch-dest",
                    "upgrade-insecure-requests", "if-modified-since",
                    "if-none-match", "etag", "last-modified", "expires",
                    "x-requested-with", "dnt", "te", "trailer", "via"));

    public static final class SessionScan {
        public java.util.List<RedactCandidate> candidates;
        public int recordCount;
        public String matchedBy;
    }

    /** 只扫描某一次抓包会话（滑动导出时用），不是全部历史。 */
    public static SessionScan scanSessionRedactCandidates(
            Context context, String dateText, String durationText) {
        Collected collected = collectInternal(context);
        SessionMatch match = findSessionRecords(
                collected, dateText, durationText);
        SessionScan scan = new SessionScan();
        scan.candidates = scanRecords(match.records);
        scan.recordCount = match.records.size();
        scan.matchedBy = match.matchedBy;
        return scan;
    }

    /**
     * 收藏标记自动发现：记录表里名字带 favor/collect/star/bookmark 的列
     * 为真，或存在收藏表且行里含记录的 UUID/URL。
     */
    private static void markFavorites(Context context, List<Record> records) {
        for (Record r : records) {
            if (r.rawDb == null) continue;
            Iterator<String> keys = r.rawDb.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                String norm = key.toLowerCase(Locale.US)
                        .replace("_", "").replace("-", "");
                if (norm.contains("favor") || norm.contains("collect")
                        || norm.contains("star")
                        || norm.contains("bookmark")) {
                    Object v = r.rawDb.opt(key);
                    if (v != null && v != JSONObject.NULL
                            && isTruthy(String.valueOf(v))) {
                        r.favorite = true;
                    }
                }
            }
        }
        for (String table : readTableNames(context)) {
            String norm = table.toLowerCase(Locale.US);
            if (!norm.contains("favor") && !norm.contains("collect")
                    && !norm.contains("star") && !norm.contains("bookmark")) {
                continue;
            }
            Set<String> values = new HashSet<>();
            for (Map<String, Object> row : readTableRows(context, table)) {
                for (Object v : row.values()) {
                    if (v != null && v != JSONObject.NULL) {
                        values.add(String.valueOf(v).toLowerCase(Locale.US));
                    }
                }
            }
            for (Record r : records) {
                if (r.sessionId != null && values.contains(r.sessionId)) {
                    r.favorite = true;
                } else if (r.url != null
                        && values.contains(r.url.toLowerCase(Locale.US))) {
                    r.favorite = true;
                }
            }
            Log.i(TAG, "favorite table " + table + " values=" + values.size());
        }
        int count = 0;
        for (Record r : records) if (r.favorite) count++;
        Log.i(TAG, "favorites marked: " + count + "/" + records.size());
    }

    private static boolean isTruthy(String v) {
        v = v.trim().toLowerCase(Locale.US);
        return v.equals("1") || v.equals("true") || v.equals("yes")
                || v.equals("y");
    }

    private static List<String> readTableNames(Context context) {
        List<String> names = new ArrayList<>();
        File dbFile = context.getDatabasePath("app");
        if (!dbFile.exists()) return names;
        SQLiteDatabase db = SQLiteDatabase.openDatabase(
                dbFile.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY);
        try {
            Cursor cur = db.rawQuery(
                    "SELECT name FROM sqlite_master WHERE type='table'", null);
            while (cur.moveToNext()) names.add(cur.getString(0));
            cur.close();
        } catch (Exception e) {
            Log.w(TAG, "read table names failed", e);
        } finally {
            db.close();
        }
        Log.i(TAG, "db tables: " + names);
        return names;
    }

    /** 全部收藏记录的行标识（方法 + URL），收藏页全选时用。 */
    public static List<String> favoriteRowKeys(Context context) {
        List<String> keys = new ArrayList<>();
        for (Record r : collectInternal(context).records) {
            if (r.favorite) keys.add(rowKeyOf(r));
        }
        return keys;
    }

    private static String rowKeyOf(Record r) {
        return (r.method == null ? "" : r.method.toUpperCase(Locale.US))
                + " " + (r.url == null ? "" : r.url);
    }

    /**
     * 按收藏页选中的行标识匹配记录：行上 URL 可能被截断显示，
     * 用方法相等 + URL 前缀匹配；优先在收藏记录里找，找不到再全表找。
     */
    private static List<Record> matchSelectedFavorites(
            Collected collected, List<String> rowKeys) {
        List<Record> favorites = new ArrayList<>();
        for (Record r : collected.records) {
            if (r.favorite) favorites.add(r);
        }
        List<Record> pool = favorites.isEmpty()
                ? collected.records : favorites;
        List<Record> selected = new ArrayList<>();
        Set<Record> used = new HashSet<>();
        for (String key : rowKeys) {
            Record found = findByRowKey(pool, key, used);
            if (found == null && pool != collected.records) {
                found = findByRowKey(collected.records, key, used);
            }
            if (found != null) {
                used.add(found);
                selected.add(found);
            } else {
                Log.w(TAG, "favorite row not matched: " + key);
            }
        }
        return selected;
    }

    private static Record findByRowKey(List<Record> pool, String key,
                                       Set<Record> used) {
        int sp = key.indexOf(' ');
        String method = sp > 0 ? key.substring(0, sp) : "";
        String urlPrefix = sp > 0 ? key.substring(sp + 1) : key;
        urlPrefix = urlPrefix.replace("…", "").replace("...", "").trim();
        for (Record r : pool) {
            if (used.contains(r) || r.url == null) continue;
            if (!method.isEmpty() && r.method != null
                    && !method.equalsIgnoreCase(r.method)) continue;
            if (r.url.startsWith(urlPrefix)) return r;
        }
        return null;
    }

    /** 扫描选中的收藏记录（导出清洗弹窗用）。 */
    public static SessionScan scanSelectedFavorites(
            Context context, List<String> rowKeys) {
        Collected collected = collectInternal(context);
        List<Record> selected = matchSelectedFavorites(collected, rowKeys);
        SessionScan scan = new SessionScan();
        scan.candidates = scanRecords(selected);
        scan.recordCount = selected.size();
        scan.matchedBy = "收藏选中 " + selected.size() + " 条";
        return scan;
    }

    /** 导出选中的收藏记录；rules 为 null 表示原样导出。 */
    public static Result exportSelectedFavoritesWithRules(
            Context context, List<String> rowKeys, Redactor.Rules rules)
            throws Exception {
        Collected collected = collectInternal(context);
        List<Record> selected = matchSelectedFavorites(collected, rowKeys);
        Log.i(TAG, "exportFavorites selected=" + rowKeys.size()
                + " matched=" + selected.size());
        if (selected.isEmpty()) {
            throw new IOException("没匹配到选中的收藏记录"
                    + "（收藏标记没发现、行 URL 也没对上）。"
                    + "把 LSPosed 日志里 HcyExport 的输出发给开发者看看。");
        }
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                .format(new Date());
        Result result = writeRecords(context, selected,
                "httpcanary_" + stamp + "_favorites", rules);
        result.matchedBy = "收藏选中导出 " + selected.size() + " 条";
        return result;
    }

    private static java.util.List<RedactCandidate> scanRecords(
            java.util.List<Record> records) {
        Map<String, Integer> counts = new HashMap<>();
        Map<String, java.util.Set<String>> sources = new HashMap<>();
        Map<String, String> display = new HashMap<>();
        for (Record r : records) {
            scanMessage(r.request, counts, sources, display);
            scanMessage(r.response, counts, sources, display);
            if (r.url != null) {
                int q = r.url.indexOf('?');
                if (q >= 0) {
                    for (String kv : r.url.substring(q + 1).split("&")) {
                        int eq = kv.indexOf('=');
                        String name = urlDecode(eq >= 0
                                ? kv.substring(0, eq) : kv);
                        if (!name.isEmpty()) {
                            addCandidate(counts, sources, display,
                                    name, "URL参数");
                        }
                    }
                }
            }
        }
        java.util.List<RedactCandidate> out = new ArrayList<>();
        for (Map.Entry<String, Integer> e : counts.entrySet()) {
            RedactCandidate c = new RedactCandidate();
            c.name = display.get(e.getKey());
            c.count = e.getValue();
            c.sensitiveDefault = Redactor.isSensitiveKey(c.name);
            StringBuilder sb = new StringBuilder();
            for (String src : sources.get(e.getKey())) {
                if (sb.length() > 0) sb.append('/');
                sb.append(src);
            }
            c.sources = sb.toString();
            out.add(c);
        }
        Collections.sort(out, new Comparator<RedactCandidate>() {
            @Override
            public int compare(RedactCandidate a, RedactCandidate b) {
                if (a.sensitiveDefault != b.sensitiveDefault) {
                    return a.sensitiveDefault ? -1 : 1;
                }
                if (a.count != b.count) {
                    return Integer.compare(b.count, a.count);
                }
                return a.name.compareToIgnoreCase(b.name);
            }
        });
        return out;
    }

    private static void scanMessage(Message m, Map<String, Integer> counts,
                                    Map<String, java.util.Set<String>> sources,
                                    Map<String, String> display) {
        if (m == null) return;
        for (String[] h : m.headers) {
            if (BENIGN_HEADERS.contains(h[0].toLowerCase(Locale.US))
                    && !Redactor.isSensitiveKey(h[0])) {
                continue;
            }
            addCandidate(counts, sources, display, h[0], "头");
        }
        String text = utf8OrNull(m.body);
        if (text != null) {
            Map<String, Integer> bodyKeys = new HashMap<>();
            Redactor.extractBodyKeys(text, bodyKeys);
            for (Map.Entry<String, Integer> e : bodyKeys.entrySet()) {
                for (int i = 0; i < e.getValue(); i++) {
                    addCandidate(counts, sources, display, e.getKey(), "Body");
                }
            }
        }
    }

    private static void addCandidate(Map<String, Integer> counts,
                                     Map<String, java.util.Set<String>> sources,
                                     Map<String, String> display,
                                     String name, String source) {
        String norm = Redactor.normalize(name);
        if (norm.isEmpty()) return;
        Integer n = counts.get(norm);
        counts.put(norm, n == null ? 1 : n + 1);
        java.util.Set<String> src = sources.get(norm);
        if (src == null) {
            src = new java.util.LinkedHashSet<>();
            sources.put(norm, src);
            display.put(norm, name);
        }
        src.add(source);
    }

    private static Result writeRecords(Context context, List<Record> records,
                                       String baseName, Redactor.Rules redact)
            throws Exception {
        if (redact != null) baseName = baseName + "_redacted";
        String harName = baseName + ".har";
        String jsonName = baseName + ".json";
        byte[] harBytes = toHar(records, redact).toString(2).getBytes(UTF8);
        byte[] jsonBytes = toJsonRecords(records, redact).toString(2)
                .getBytes(UTF8);

        Result result = new Result();
        result.redacted = redact != null;
        result.count = records.size();
        for (Record r : records) {
            if (r.request != null || r.response != null) result.withBody++;
        }
        Written har = writeExportFile(context, harName, harBytes);
        Written json = writeExportFile(context, jsonName, jsonBytes);
        result.harPath = har.path;
        result.harUri = har.uri;
        result.jsonPath = json.path;
        Log.i(TAG, "exported " + result.count + " records -> " + har.path);
        return result;
    }

    // ---------------------------------------------------------------- 收集

    static List<Record> collect(Context context) {
        return collectInternal(context).records;
    }

    static Collected collectInternal(Context context) {
        Collected collected = new Collected();
        Map<String, Record> cacheGroups = readCacheGroups(context);
        List<Record> records = collected.records;

        for (Map<String, Object> row : readTableRows(context, "HTTP_CAPTURE_RECORD")) {
            Record r = new Record();
            Object sid = pick(row, "sessionid", "uuid", "captureid");
            r.sessionId = sid == null ? null : String.valueOf(sid).toLowerCase(Locale.US);
            r.timeMs = toTimeMs(pick(row, "time", "timestamp", "createdat", "starttime"));
            Object app = pick(row, "app", "package", "packagename");
            r.app = app == null ? null : String.valueOf(app);
            Object url = pick(row, "url", "requesturl", "uri");
            r.url = url == null ? null : String.valueOf(url);
            Object method = pick(row, "method", "requestmethod");
            r.method = method == null ? null : String.valueOf(method);
            r.status = toInt(pick(row, "status", "statuscode", "code", "responsecode"));
            r.rawDb = new JSONObject(row);
            if (r.sessionId != null && cacheGroups.containsKey(r.sessionId)) {
                Record g = cacheGroups.remove(r.sessionId);
                r.request = g.request;
                r.response = g.response;
                if (r.timeMs == 0) r.timeMs = g.timeMs;
            }
            records.add(r);
        }
        // 读抓包会话表，并自动发现记录表里指向会话的外键列
        for (Map<String, Object> row : readTableRows(context, "CAPTURE_SESSION")) {
            SessionInfo si = new SessionInfo();
            Object id = pick(row, "id", "sessionid", "uuid", "captureid", "session");
            si.id = id == null ? null : String.valueOf(id);
            si.timeMs = toTimeMs(pick(row, "time", "timestamp", "starttime",
                    "createdat", "date", "begintime"));
            collected.sessions.add(si);
        }
        discoverCaptureSessionFk(records, collected.sessions);
        markFavorites(context, records);
        records.addAll(cacheGroups.values());

        for (Record r : records) {
            if (r.request != null && r.method == null) r.method = r.request.method;
            if (r.response != null && r.status == null && r.response.status != 0) {
                r.status = r.response.status;
            }
            r.url = inferUrl(r.request, r.url);
        }
        Collections.sort(records, new Comparator<Record>() {
            @Override
            public int compare(Record a, Record b) {
                long ta = a.timeMs == 0 ? Long.MAX_VALUE : a.timeMs;
                long tb = b.timeMs == 0 ? Long.MAX_VALUE : b.timeMs;
                return Long.compare(ta, tb);
            }
        });
        return collected;
    }

    /**
     * 记录表里哪一列是「所属会话」外键，表结构未知时靠值匹配发现：
     * 统计每一列的值有多少个能在 CAPTURE_SESSION 的 ID 集合里找到，
     * 命中最多的那列就是外键。
     */
    private static void discoverCaptureSessionFk(List<Record> records,
                                                 List<SessionInfo> sessions) {
        Set<String> sessionIds = new HashSet<>();
        for (SessionInfo si : sessions) {
            if (si.id != null) sessionIds.add(si.id);
        }
        if (sessionIds.isEmpty() || records.isEmpty()) return;

        Map<String, Integer> hits = new HashMap<>();
        for (Record r : records) {
            if (r.rawDb == null) continue;
            Iterator<String> keys = r.rawDb.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                Object v = r.rawDb.opt(key);
                if (v != null && v != JSONObject.NULL
                        && sessionIds.contains(String.valueOf(v))) {
                    Integer n = hits.get(key);
                    hits.put(key, n == null ? 1 : n + 1);
                }
            }
        }
        String bestCol = null;
        int bestHits = 0;
        for (Map.Entry<String, Integer> e : hits.entrySet()) {
            if (e.getValue() > bestHits) {
                bestHits = e.getValue();
                bestCol = e.getKey();
            }
        }
        Log.i(TAG, "capture session fk column: " + bestCol
                + " hits=" + bestHits + "/" + records.size()
                + " sessions=" + sessions.size());
        if (bestCol == null) return;
        for (Record r : records) {
            if (r.rawDb == null) continue;
            Object v = r.rawDb.opt(bestCol);
            if (v != null && v != JSONObject.NULL) {
                r.captureSessionId = String.valueOf(v);
            }
        }
    }

    private static List<Map<String, Object>> readTableRows(Context context,
                                                           String wantedTable) {
        List<Map<String, Object>> rows = new ArrayList<>();
        File dbFile = context.getDatabasePath("app");
        if (!dbFile.exists()) {
            Log.w(TAG, "database not found: " + dbFile.getAbsolutePath());
            return rows;
        }
        SQLiteDatabase db = SQLiteDatabase.openDatabase(
                dbFile.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY);
        try {
            String table = null;
            Cursor cur = db.rawQuery(
                    "SELECT name FROM sqlite_master WHERE type='table'", null);
            while (cur.moveToNext()) {
                if (wantedTable.equalsIgnoreCase(cur.getString(0))) {
                    table = cur.getString(0);
                }
            }
            cur.close();
            if (table == null) {
                Log.w(TAG, wantedTable + " table not found");
                return rows;
            }
            cur = db.rawQuery("SELECT * FROM \"" + table + "\"", null);
            String[] cols = cur.getColumnNames();
            StringBuilder colLog = new StringBuilder();
            for (String c : cols) colLog.append(c).append(' ');
            Log.i(TAG, "table " + table + " columns: " + colLog);
            while (cur.moveToNext()) {
                Map<String, Object> row = new HashMap<>();
                for (int i = 0; i < cols.length; i++) {
                    switch (cur.getType(i)) {
                        case Cursor.FIELD_TYPE_NULL:
                            row.put(cols[i], JSONObject.NULL);
                            break;
                        case Cursor.FIELD_TYPE_INTEGER:
                            row.put(cols[i], cur.getLong(i));
                            break;
                        case Cursor.FIELD_TYPE_FLOAT:
                            row.put(cols[i], cur.getDouble(i));
                            break;
                        case Cursor.FIELD_TYPE_BLOB:
                            row.put(cols[i], "[blob " + cur.getBlob(i).length + "B]");
                            break;
                        default:
                            row.put(cols[i], cur.getString(i));
                    }
                }
                rows.add(row);
            }
            cur.close();
        } finally {
            db.close();
        }
        Log.i(TAG, "db rows: " + rows.size());
        return rows;
    }

    private static Map<String, Record> readCacheGroups(Context context) {
        Map<String, Record> groups = new HashMap<>();
        List<File> files = new ArrayList<>();
        listHcy(context.getExternalCacheDir(), files);
        listHcy(context.getCacheDir(), files);
        for (File f : files) {
            String name = f.getName().toLowerCase(Locale.US);
            Matcher m = UUID_RE.matcher(name);
            if (!m.find()) continue;
            boolean isReq = name.contains("req");
            boolean isRsp = name.contains("rsp") || name.contains("resp");
            if (!isReq && !isRsp) continue;
            try {
                Record g = groups.get(m.group());
                if (g == null) {
                    g = new Record();
                    g.sessionId = m.group();
                    groups.put(m.group(), g);
                }
                Message msg = parseMessage(readAll(new FileInputStream(f)), isReq);
                if (isReq) g.request = msg; else g.response = msg;
                if (g.timeMs == 0) g.timeMs = f.lastModified();
            } catch (Exception e) {
                Log.w(TAG, "read cache failed " + f.getName(), e);
            }
        }
        Log.i(TAG, "cache groups: " + groups.size());
        return groups;
    }

    private static void listHcy(File dir, List<File> out) {
        if (dir == null || !dir.exists()) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.isDirectory()) listHcy(f, out);
            else if (f.getName().toLowerCase(Locale.US).endsWith(".hcy")) out.add(f);
        }
    }

    // ---------------------------------------------------------------- 报文解析

    static Message parseMessage(byte[] raw, boolean isRequest) {
        Message msg = new Message();
        if (raw == null || raw.length == 0) return msg;

        int sep = indexOf(raw, new byte[]{'\r', '\n', '\r', '\n'});
        int sepLen = 4;
        if (sep < 0) {
            sep = indexOf(raw, new byte[]{'\n', '\n'});
            sepLen = 2;
        }
        byte[] headBytes = sep >= 0 ? slice(raw, 0, sep) : raw;
        byte[] body = sep >= 0 ? slice(raw, sep + sepLen, raw.length) : new byte[0];
        String head = new String(headBytes, LATIN1);
        String[] lines = head.split("\r\n|\n");
        msg.startLine = lines.length > 0 ? lines[0].trim() : "";
        for (int i = 1; i < lines.length; i++) {
            int c = lines[i].indexOf(':');
            if (c > 0) {
                msg.headers.add(new String[]{
                        lines[i].substring(0, c).trim(),
                        lines[i].substring(c + 1).trim()});
            }
        }

        String te = msg.header("transfer-encoding");
        if (te != null && te.toLowerCase(Locale.US).contains("chunked")) {
            body = dechunk(body);
        }
        String ce = msg.header("content-encoding");
        if (ce != null && ce.toLowerCase(Locale.US).contains("gzip")) {
            try {
                body = readAll(new GZIPInputStream(new ByteArrayInputStream(body)));
            } catch (IOException ignored) {
                // 解不开保留原始字节，导出走 base64
            }
        }
        msg.body = body;

        Matcher rm = REQ_RE.matcher(msg.startLine);
        Matcher sm = RSP_RE.matcher(msg.startLine);
        if (isRequest && rm.find()) {
            msg.method = rm.group(1);
            msg.target = rm.group(2);
            msg.version = "HTTP/" + rm.group(3);
        } else if (!isRequest && sm.find()) {
            msg.version = "HTTP/" + sm.group(1);
            msg.status = Integer.parseInt(sm.group(2));
            msg.reason = sm.group(3) == null ? "" : sm.group(3);
        }
        return msg;
    }

    private static byte[] dechunk(byte[] data) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int pos = 0;
        while (pos < data.length) {
            int nl = indexOf(data, new byte[]{'\r', '\n'}, pos);
            int sep = 2;
            if (nl < 0) {
                nl = indexOf(data, new byte[]{'\n'}, pos);
                sep = 1;
            }
            if (nl < 0) break;
            String sizeStr = new String(slice(data, pos, nl), LATIN1)
                    .split(";")[0].trim();
            int size;
            try {
                size = Integer.parseInt(sizeStr, 16);
            } catch (NumberFormatException e) {
                return data;
            }
            if (size == 0) break;
            int start = nl + sep;
            int end = Math.min(start + size, data.length);
            out.write(data, start, end - start);
            pos = end + sep;
        }
        return out.toByteArray();
    }

    private static String inferUrl(Message req, String dbUrl) {
        if (dbUrl != null && !dbUrl.isEmpty()) return dbUrl;
        if (req == null || req.target == null) return "";
        if (req.target.toLowerCase(Locale.US).startsWith("http://")
                || req.target.toLowerCase(Locale.US).startsWith("https://")) {
            return req.target;
        }
        String host = req.header("host");
        if (host == null || host.isEmpty()) return req.target;
        String scheme = host.endsWith(":443") ? "https" : "http";
        return scheme + "://" + host
                + (req.target.startsWith("/") ? req.target : "/" + req.target);
    }

    // ---------------------------------------------------------------- 导出格式

    private static JSONObject toHar(List<Record> records,
                                    Redactor.Rules redact)
            throws JSONException {
        JSONArray entries = new JSONArray();
        for (Record r : records) {
            Message req = r.request;
            Message rsp = r.response;
            String url = r.url == null ? "" : r.url;
            if (redact != null) url = Redactor.redactUrl(url, redact);

            JSONObject request = new JSONObject();
            request.put("method", req != null && req.method != null
                    ? req.method : (r.method == null ? "GET" : r.method));
            request.put("url", url);
            request.put("httpVersion",
                    req != null && req.version != null ? req.version : "HTTP/1.1");
            request.put("cookies", new JSONArray());
            request.put("headers", harHeaders(req, redact));
            request.put("queryString", harQuery(url, redact));
            request.put("headersSize", -1);
            request.put("bodySize", req == null ? 0 : req.body.length);
            if (req != null && req.body.length > 0) {
                JSONObject post = new JSONObject();
                post.put("mimeType", mimeOf(req, "application/octet-stream"));
                String text = utf8OrNull(req.body);
                if (text != null) {
                    post.put("text", redact != null
                            ? Redactor.redactBody(text, redact) : text);
                } else {
                    post.put("text", Base64.encodeToString(req.body, Base64.NO_WRAP));
                    post.put("encoding", "base64");
                }
                request.put("postData", post);
            }

            JSONObject content = new JSONObject();
            if (rsp != null) {
                content.put("size", rsp.body.length);
                content.put("mimeType", mimeOf(rsp, "text/plain"));
                String text = utf8OrNull(rsp.body);
                if (text != null) {
                    content.put("text", redact != null
                            ? Redactor.redactBody(text, redact) : text);
                } else {
                    content.put("text", Base64.encodeToString(rsp.body, Base64.NO_WRAP));
                    content.put("encoding", "base64");
                }
            } else {
                content.put("size", 0);
                content.put("mimeType", "text/plain");
                content.put("text", "");
            }
            JSONObject response = new JSONObject();
            response.put("status", rsp != null && rsp.status != 0
                    ? rsp.status : (r.status == null ? 0 : r.status));
            response.put("statusText", rsp == null ? "" : rsp.reason);
            response.put("httpVersion",
                    rsp != null && rsp.version != null ? rsp.version : "HTTP/1.1");
            response.put("cookies", new JSONArray());
            response.put("headers", harHeaders(rsp, redact));
            response.put("content", content);
            String location = rsp == null ? null : rsp.header("location");
            response.put("redirectURL", location == null ? ""
                    : (redact != null
                            ? Redactor.redactUrl(location, redact)
                            : location));
            response.put("headersSize", -1);
            response.put("bodySize", rsp == null ? 0 : rsp.body.length);

            JSONObject entry = new JSONObject();
            entry.put("startedDateTime", isoTime(r.timeMs));
            entry.put("time", 0);
            entry.put("request", request);
            entry.put("response", response);
            entry.put("cache", new JSONObject());
            JSONObject timings = new JSONObject();
            timings.put("send", 0);
            timings.put("wait", 0);
            timings.put("receive", 0);
            entry.put("timings", timings);
            entry.put("_sessionId", r.sessionId == null ? JSONObject.NULL : r.sessionId);
            entry.put("_app", r.app == null ? JSONObject.NULL : r.app);
            entries.put(entry);
        }
        JSONObject creator = new JSONObject();
        creator.put("name", "httpcanary-export-lsposed");
        creator.put("version", "1.0");
        JSONObject log = new JSONObject();
        log.put("version", "1.2");
        log.put("creator", creator);
        log.put("entries", entries);
        JSONObject har = new JSONObject();
        har.put("log", log);
        return har;
    }

    private static JSONArray toJsonRecords(List<Record> records,
                                           Redactor.Rules redact)
            throws JSONException {
        JSONArray arr = new JSONArray();
        for (Record r : records) {
            JSONObject o = new JSONObject();
            o.put("sessionId", r.sessionId == null ? JSONObject.NULL : r.sessionId);
            o.put("time", r.timeMs == 0 ? JSONObject.NULL : isoTime(r.timeMs));
            o.put("app", r.app == null ? JSONObject.NULL : r.app);
            o.put("method", r.method == null ? JSONObject.NULL : r.method);
            o.put("url", r.url == null ? ""
                    : (redact != null
                            ? Redactor.redactUrl(r.url, redact) : r.url));
            o.put("status", r.status == null ? JSONObject.NULL : r.status);
            o.put("request", msgJson(r.request, redact));
            o.put("response", msgJson(r.response, redact));
            if (r.rawDb != null && redact == null) o.put("rawDb", r.rawDb);
            arr.put(o);
        }
        return arr;
    }

    private static JSONObject msgJson(Message m, Redactor.Rules redact)
            throws JSONException {
        if (m == null) return null;
        JSONObject o = new JSONObject();
        o.put("startLine", redact != null
                ? Redactor.redactStartLine(m.startLine, redact) : m.startLine);
        o.put("headers", harHeaders(m, redact));
        o.put("bodySize", m.body.length);
        String text = utf8OrNull(m.body);
        if (text != null) {
            o.put("body", redact != null
                    ? Redactor.redactBody(text, redact) : text);
        }
        else o.put("bodyBase64", Base64.encodeToString(m.body, Base64.NO_WRAP));
        return o;
    }

    private static JSONArray harHeaders(Message m,
                                        Redactor.Rules redact)
            throws JSONException {
        JSONArray arr = new JSONArray();
        if (m != null) {
            for (String[] h : m.headers) {
                JSONObject o = new JSONObject();
                o.put("name", h[0]);
                o.put("value", redact != null
                        ? Redactor.redactHeader(h[0], h[1], redact) : h[1]);
                arr.put(o);
            }
        }
        return arr;
    }

    private static JSONArray harQuery(String url,
                                      Redactor.Rules redact)
            throws JSONException {
        JSONArray arr = new JSONArray();
        int q = url.indexOf('?');
        if (q < 0 || q == url.length() - 1) return arr;
        for (String kv : url.substring(q + 1).split("&")) {
            int eq = kv.indexOf('=');
            JSONObject o = new JSONObject();
            String name = urlDecode(eq >= 0 ? kv.substring(0, eq) : kv);
            o.put("name", name);
            o.put("value", redact != null && redact.isSensitive(name)
                    ? Redactor.MASK
                    : (eq >= 0 ? urlDecode(kv.substring(eq + 1)) : ""));
            arr.put(o);
        }
        return arr;
    }

    // ---------------------------------------------------------------- 写文件

    private static final class Written {
        String path;
        Uri uri;
    }

    /**
     * 优先 MediaStore 写 Download/HttpCanaryExport（Android 10+ 无需存储权限，
     * 以 HttpCanary 身份插入自己的文件）；失败则退到直接写 Download 目录，
     * 再失败退到 Android/data/<包名>/files/HttpCanaryExport。
     */
    private static Written writeExportFile(Context context, String name, byte[] data)
            throws IOException {
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                return writeViaMediaStore(context, name, data);
            } catch (Exception e) {
                Log.w(TAG, "MediaStore write failed, fallback to file", e);
            }
        }
        File download = new File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "HttpCanaryExport");
        try {
            return writeToDir(download, name, data);
        } catch (IOException e) {
            Log.w(TAG, "Download write failed, fallback to externalFilesDir", e);
            File fallback = new File(context.getExternalFilesDir(null), "HttpCanaryExport");
            return writeToDir(fallback, name, data);
        }
    }

    private static Written writeViaMediaStore(Context context, String name, byte[] data)
            throws IOException {
        ContentResolver resolver = context.getContentResolver();
        ContentValues values = new ContentValues();
        values.put(MediaStore.Downloads.DISPLAY_NAME, name);
        values.put(MediaStore.Downloads.MIME_TYPE, "application/json");
        values.put(MediaStore.Downloads.RELATIVE_PATH, "Download/HttpCanaryExport");
        values.put(MediaStore.Downloads.IS_PENDING, 1);
        Uri uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new IOException("MediaStore insert returned null");
        OutputStream out = resolver.openOutputStream(uri);
        if (out == null) throw new IOException("MediaStore openOutputStream returned null");
        try {
            out.write(data);
        } finally {
            out.close();
        }
        values.clear();
        values.put(MediaStore.Downloads.IS_PENDING, 0);
        resolver.update(uri, values, null, null);
        Written w = new Written();
        w.path = "/storage/emulated/0/Download/HttpCanaryExport/" + name;
        w.uri = uri;
        return w;
    }

    private static Written writeToDir(File dir, String name, byte[] data) throws IOException {
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IOException("mkdirs failed: " + dir.getAbsolutePath());
        }
        File file = new File(dir, name);
        FileOutputStream out = new FileOutputStream(file);
        try {
            out.write(data);
        } finally {
            out.close();
        }
        Written w = new Written();
        w.path = file.getAbsolutePath();
        w.uri = Uri.fromFile(file);
        return w;
    }

    // ---------------------------------------------------------------- 小工具

    private static Object pick(Map<String, Object> row, String... names) {
        for (String name : names) {
            for (Map.Entry<String, Object> e : row.entrySet()) {
                String norm = e.getKey().replaceAll("[^a-zA-Z0-9]", "")
                        .toLowerCase(Locale.US);
                if (norm.equals(name) && e.getValue() != JSONObject.NULL) {
                    return e.getValue();
                }
            }
        }
        return null;
    }

    private static long toTimeMs(Object v) {
        if (v == null) return 0;
        double ts;
        if (v instanceof Number) {
            ts = ((Number) v).doubleValue();
        } else {
            try {
                ts = Double.parseDouble(String.valueOf(v).trim());
            } catch (NumberFormatException e) {
                return 0;
            }
        }
        while (ts > 1e11) ts /= 1000.0; // 毫秒/微秒/纳秒统一到秒
        return ts <= 0 ? 0 : (long) (ts * 1000);
    }

    private static Integer toInt(Object v) {
        if (v instanceof Number) return ((Number) v).intValue();
        if (v != null) {
            try {
                return Integer.parseInt(String.valueOf(v).trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return null;
    }

    static String isoTime(long timeMs) {
        SimpleDateFormat fmt = new SimpleDateFormat(
                "yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US);
        fmt.setTimeZone(TimeZone.getDefault());
        return fmt.format(new Date(timeMs == 0 ? System.currentTimeMillis() : timeMs));
    }

    private static String mimeOf(Message m, String fallback) {
        String ct = m.header("content-type");
        if (ct == null || ct.isEmpty()) return fallback;
        int semi = ct.indexOf(';');
        return (semi >= 0 ? ct.substring(0, semi) : ct).trim();
    }

    static String utf8OrNull(byte[] data) {
        if (data.length == 0) return "";
        try {
            return UTF8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(data)).toString();
        } catch (CharacterCodingException e) {
            // 试一下 GB18030（部分国内接口），不行就 base64
            try {
                return Charset.forName("GB18030").newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(data)).toString();
            } catch (Exception ignored) {
                return null;
            }
        }
    }

    private static String urlDecode(String s) {
        try {
            return java.net.URLDecoder.decode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        in.close();
        return out.toByteArray();
    }

    private static byte[] slice(byte[] data, int from, int to) {
        int len = Math.max(0, Math.min(to, data.length) - from);
        byte[] out = new byte[len];
        System.arraycopy(data, from, out, 0, len);
        return out;
    }

    private static int indexOf(byte[] data, byte[] needle) {
        return indexOf(data, needle, 0);
    }

    private static int indexOf(byte[] data, byte[] needle, int from) {
        outer:
        for (int i = Math.max(0, from); i <= data.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (data[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }
}
