package com.hcyexport.module;

import android.content.Context;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.net.URI;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * MCP 工具实现：查询（会话/搜索/单条/统计）+ 导出（单会话/全部）。
 * 数据来自 Exporter.collectInternal，短时缓存避免每次调用都重读 cache 文件。
 */
public final class McpTools implements McpProtocol.Tools {
    private static final long CACHE_TTL_MS = 3000;
    private final Context context;
    private final McpSettings settings;
    private Exporter.Collected cache;
    private long cacheAt;

    public McpTools(Context context, McpSettings settings) {
        this.context = context.getApplicationContext();
        this.settings = settings;
    }

    private synchronized Exporter.Collected collected() {
        long now = System.currentTimeMillis();
        if (cache == null || now - cacheAt > CACHE_TTL_MS) {
            cache = Exporter.collectInternal(context);
            cacheAt = now;
        }
        return cache;
    }

    // ---------------------------------------------------------------- 工具清单

    @Override
    public JSONArray listTools() throws JSONException {
        JSONArray tools = new JSONArray();
        tools.put(tool("list_sessions", "列出抓包会话",
                "列出 HttpCanary 历史抓包会话（每次开始抓包为一个会话），"
                        + "含开始时间、记录数、估算持续时间。按时间倒序。",
                props(prop("limit", "integer", "最多返回几个会话，默认 20")),
                true));
        tools.put(tool("search_records", "搜索抓包记录",
                "按关键词/App 包名/域名/方法/状态码/时间范围搜索抓包记录，"
                        + "返回摘要列表（不含 body）。关键词匹配 URL、请求头、请求体、响应体。",
                props(prop("query", "string", "全文关键词"),
                        prop("app", "string", "来源 App 包名包含匹配"),
                        prop("host", "string", "域名包含匹配"),
                        prop("method", "string", "请求方法，如 POST"),
                        prop("status", "integer", "响应状态码，如 500"),
                        prop("since", "string", "起始时间，yyyy-MM-dd HH:mm:ss 或毫秒时间戳"),
                        prop("until", "string", "结束时间，同 since 格式"),
                        prop("limit", "integer", "最多返回几条，默认 50，上限 500"),
                        prop("offset", "integer", "分页偏移，默认 0"),
                        prop("redact", "boolean",
                                "脱敏 URL 里的敏感参数，默认跟随模块设置")),
                true));
        tools.put(tool("get_record", "查看单条记录详情",
                "按记录 id（search_records 返回的 id）查看完整请求和响应，含头与 body。"
                        + "脱敏时清洗 URL 参数、起始行、敏感头和 body 字段，"
                        + "二进制 body 不返回（无法扫描清洗）。",
                props(prop("id", "string", "记录 id（UUID，可只给前缀）"),
                        prop("include_body", "boolean", "是否包含 body，默认 true"),
                        prop("max_body_chars", "integer", "body 最多返回字符数，默认 20000"),
                        prop("redact", "boolean", "脱敏 Token/Cookie，默认跟随模块设置")),
                true, "id"));
        tools.put(tool("get_session_records", "查看某次会话的记录",
                "列出某一次抓包会话里的全部记录摘要。用 session_id（list_sessions 返回）"
                        + "或 date_text（列表里显示的 MM-dd HH:mm:ss）定位会话。",
                props(prop("session_id", "string", "会话 ID"),
                        prop("date_text", "string", "会话开始时间 MM-dd HH:mm:ss"),
                        prop("duration_text", "string", "持续时间文本，如 13s 887ms（可选）"),
                        prop("limit", "integer", "最多返回几条，默认 200"),
                        prop("offset", "integer", "分页偏移，默认 0"),
                        prop("redact", "boolean",
                                "脱敏 URL 里的敏感参数，默认跟随模块设置")),
                true));
        tools.put(tool("export_session", "导出某次会话",
                "把某一次抓包会话导出为 HAR + JSON 到 Download/HttpCanaryExport/，"
                        + "返回文件路径。用 session_id 或 date_text 定位。",
                props(prop("session_id", "string", "会话 ID"),
                        prop("date_text", "string", "会话开始时间 MM-dd HH:mm:ss"),
                        prop("duration_text", "string", "持续时间文本（可选）"),
                        prop("expected_count", "integer", "预期记录数（可选，用于校验）"),
                        prop("redact", "boolean",
                                "导出时清洗 Cookie/Token 等敏感信息，默认跟随模块设置")),
                false));
        tools.put(tool("export_all", "导出全部历史",
                "把全部（或最近 limit 条）抓包历史导出为 HAR + JSON 到 "
                        + "Download/HttpCanaryExport/，返回文件路径。",
                props(prop("limit", "integer", "只导最近几条，0 或不传表示全部"),
                        prop("redact", "boolean",
                                "导出时清洗 Cookie/Token 等敏感信息，默认跟随模块设置")),
                false));
        tools.put(tool("stats", "抓包统计",
                "按 App / 域名 / 状态码 / 方法统计记录数。",
                props(prop("group_by", "string", "app | host | status | method，默认 host"),
                        prop("limit", "integer", "最多返回几组，默认 20")),
                true));
        return tools;
    }

    private JSONObject tool(String name, String title, String description,
                            JSONObject properties, boolean readOnly,
                            String... required) throws JSONException {
        JSONObject schema = new JSONObject();
        schema.put("type", "object");
        schema.put("properties", properties);
        if (required.length > 0) {
            JSONArray req = new JSONArray();
            for (String r : required) req.put(r);
            schema.put("required", req);
        }
        JSONObject annotations = new JSONObject();
        annotations.put("readOnlyHint", readOnly);
        annotations.put("destructiveHint", false);
        annotations.put("openWorldHint", false);
        JSONObject t = new JSONObject();
        t.put("name", name);
        t.put("title", title);
        t.put("description", description);
        t.put("inputSchema", schema);
        t.put("annotations", annotations);
        return t;
    }

    private JSONObject props(JSONObject... entries) throws JSONException {
        JSONObject p = new JSONObject();
        for (JSONObject e : entries) {
            p.put(e.getString("_name"), e.getJSONObject("_schema"));
        }
        return p;
    }

    private JSONObject prop(String name, String type, String description)
            throws JSONException {
        JSONObject schema = new JSONObject();
        schema.put("type", type);
        schema.put("description", description);
        JSONObject e = new JSONObject();
        e.put("_name", name);
        e.put("_schema", schema);
        return e;
    }

    // ---------------------------------------------------------------- 工具调用

    @Override
    public JSONObject call(String name, JSONObject args) throws Exception {
        switch (name) {
            case "list_sessions":
                return listSessions(args);
            case "search_records":
                return searchRecords(args);
            case "get_record":
                return getRecord(args);
            case "get_session_records":
                return getSessionRecords(args);
            case "export_session":
                return exportSession(args);
            case "export_all":
                return exportAll(args);
            case "stats":
                return stats(args);
            default:
                throw new IllegalArgumentException("未知工具: " + name);
        }
    }

    /** 查询脱敏：单次 redact 参数优先，否则跟随面板「查询结果默认脱敏」。 */
    private Redactor.Rules queryRules(JSONObject args) {
        boolean redact = args.has("redact")
                ? args.optBoolean("redact") : settings.isRedactDefault();
        return redact ? settings.redactRules() : null;
    }

    private JSONObject listSessions(JSONObject args) throws Exception {
        int limit = clamp(args.optInt("limit", 20), 1, 200);
        Exporter.Collected c = collected();
        Map<String, Integer> counts = new HashMap<>();
        Map<String, long[]> ranges = new HashMap<>();
        for (Exporter.Record r : c.records) {
            if (r.captureSessionId == null) continue;
            Integer n = counts.get(r.captureSessionId);
            counts.put(r.captureSessionId, n == null ? 1 : n + 1);
            long[] range = ranges.get(r.captureSessionId);
            if (range == null) {
                range = new long[]{r.timeMs, r.timeMs};
                ranges.put(r.captureSessionId, range);
            } else if (r.timeMs != 0) {
                range[0] = Math.min(range[0] == 0 ? r.timeMs : range[0], r.timeMs);
                range[1] = Math.max(range[1], r.timeMs);
            }
        }
        List<Exporter.SessionInfo> sessions =
                new ArrayList<>(c.sessions);
        Collections.sort(sessions, new Comparator<Exporter.SessionInfo>() {
            @Override
            public int compare(Exporter.SessionInfo a, Exporter.SessionInfo b) {
                return Long.compare(b.timeMs, a.timeMs);
            }
        });
        JSONArray arr = new JSONArray();
        SimpleDateFormat listFmt = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US);
        for (Exporter.SessionInfo si : sessions) {
            if (arr.length() >= limit) break;
            JSONObject o = new JSONObject();
            o.put("session_id", si.id == null ? JSONObject.NULL : si.id);
            o.put("start_time", si.timeMs == 0 ? JSONObject.NULL
                    : Exporter.isoTime(si.timeMs));
            o.put("date_text", si.timeMs == 0 ? JSONObject.NULL
                    : listFmt.format(new java.util.Date(si.timeMs)));
            Integer count = si.id == null ? null : counts.get(si.id);
            o.put("record_count", count == null ? JSONObject.NULL : count);
            long[] range = si.id == null ? null : ranges.get(si.id);
            o.put("duration_ms", range == null ? JSONObject.NULL
                    : Math.max(0, range[1] - range[0]));
            arr.put(o);
        }
        JSONObject r = new JSONObject();
        r.put("total_sessions", c.sessions.size());
        r.put("total_records", c.records.size());
        r.put("sessions", arr);
        return r;
    }

    private JSONObject searchRecords(JSONObject args) throws Exception {
        String query = lower(args.optString("query", ""));
        String app = lower(args.optString("app", ""));
        String host = lower(args.optString("host", ""));
        String method = args.optString("method", "").toUpperCase(Locale.US);
        int status = args.optInt("status", 0);
        long since = parseTimeArg(args.optString("since", ""));
        long until = parseTimeArg(args.optString("until", ""));
        int limit = clamp(args.optInt("limit", 50), 1, 500);
        int offset = Math.max(0, args.optInt("offset", 0));

        List<Exporter.Record> matched = new ArrayList<>();
        for (Exporter.Record rec : collected().records) {
            if (!app.isEmpty() && !lower(rec.app).contains(app)) continue;
            if (!host.isEmpty() && !lower(hostOf(rec.url)).contains(host)) continue;
            if (!method.isEmpty() && !method.equalsIgnoreCase(
                    rec.method == null ? "" : rec.method)) continue;
            if (status != 0 && (rec.status == null || rec.status != status)) continue;
            if (since > 0 && rec.timeMs < since) continue;
            if (until > 0 && rec.timeMs > until) continue;
            if (!query.isEmpty() && !matchesQuery(rec, query)) continue;
            matched.add(rec);
        }
        // 最近的在前
        Collections.reverse(matched);
        Redactor.Rules rules = queryRules(args);
        JSONArray arr = new JSONArray();
        for (int i = offset; i < matched.size() && arr.length() < limit; i++) {
            arr.put(summary(matched.get(i), rules));
        }
        JSONObject r = new JSONObject();
        r.put("redacted", rules != null);
        r.put("total_matched", matched.size());
        r.put("offset", offset);
        r.put("records", arr);
        return r;
    }

    private JSONObject getRecord(JSONObject args) throws Exception {
        String id = args.optString("id", "").toLowerCase(Locale.US);
        if (id.isEmpty()) throw new IllegalArgumentException("缺少参数 id");
        boolean includeBody = args.optBoolean("include_body", true);
        int maxBody = clamp(args.optInt("max_body_chars", 20000), 0, 200000);
        Redactor.Rules rules = queryRules(args);
        Exporter.Record found = null;
        for (Exporter.Record rec : collected().records) {
            if (rec.sessionId != null && rec.sessionId.startsWith(id)) {
                if (found != null) {
                    throw new IllegalArgumentException(
                            "id 前缀匹配到多条记录，请给更完整的 id");
                }
                found = rec;
            }
        }
        if (found == null) throw new IllegalArgumentException("没找到记录: " + id);
        JSONObject r = summary(found, rules);
        r.put("redacted", rules != null);
        r.put("request", messageJson(found.request, includeBody, maxBody, rules));
        r.put("response", messageJson(found.response, includeBody, maxBody, rules));
        return r;
    }

    private JSONObject getSessionRecords(JSONObject args) throws Exception {
        int limit = clamp(args.optInt("limit", 200), 1, 1000);
        int offset = Math.max(0, args.optInt("offset", 0));
        SessionRecords sr = resolveSessionRecords(args);
        Redactor.Rules rules = queryRules(args);
        JSONArray arr = new JSONArray();
        for (int i = offset; i < sr.records.size() && arr.length() < limit; i++) {
            arr.put(summary(sr.records.get(i), rules));
        }
        JSONObject r = new JSONObject();
        r.put("redacted", rules != null);
        r.put("matched_by", sr.matchedBy);
        r.put("total_records", sr.records.size());
        r.put("offset", offset);
        r.put("records", arr);
        return r;
    }

    private JSONObject exportSession(JSONObject args) throws Exception {
        Exporter.Result result;
        Boolean redact = args.has("redact")
                ? args.optBoolean("redact") : null;
        String sessionId = args.optString("session_id", "");
        if (!sessionId.isEmpty()) {
            result = Exporter.exportSessionById(context, sessionId, redact);
        } else {
            String dateText = args.optString("date_text", "");
            if (dateText.isEmpty()) {
                throw new IllegalArgumentException(
                        "需要 session_id 或 date_text 之一");
            }
            result = Exporter.exportSession(context, dateText,
                    args.optInt("expected_count", 0),
                    args.optString("duration_text", null), redact);
        }
        return exportResultJson(result);
    }

    private JSONObject exportAll(JSONObject args) throws Exception {
        int limit = Math.max(0, args.optInt("limit", 0));
        Boolean redact = args.has("redact")
                ? args.optBoolean("redact") : null;
        return exportResultJson(Exporter.export(context, limit, redact));
    }

    private JSONObject stats(JSONObject args) throws Exception {
        String groupBy = args.optString("group_by", "host");
        int limit = clamp(args.optInt("limit", 20), 1, 200);
        Map<String, Integer> counts = new HashMap<>();
        for (Exporter.Record rec : collected().records) {
            String key;
            switch (groupBy) {
                case "app":
                    key = rec.app == null ? "(unknown)" : rec.app;
                    break;
                case "status":
                    key = rec.status == null ? "(none)" : String.valueOf(rec.status);
                    break;
                case "method":
                    key = rec.method == null ? "(none)" : rec.method;
                    break;
                default:
                    groupBy = "host";
                    key = hostOf(rec.url);
                    if (key.isEmpty()) key = "(unknown)";
            }
            Integer n = counts.get(key);
            counts.put(key, n == null ? 1 : n + 1);
        }
        List<Map.Entry<String, Integer>> entries =
                new ArrayList<>(counts.entrySet());
        Collections.sort(entries, new Comparator<Map.Entry<String, Integer>>() {
            @Override
            public int compare(Map.Entry<String, Integer> a,
                               Map.Entry<String, Integer> b) {
                return Integer.compare(b.getValue(), a.getValue());
            }
        });
        JSONArray arr = new JSONArray();
        for (Map.Entry<String, Integer> e : entries) {
            if (arr.length() >= limit) break;
            JSONObject o = new JSONObject();
            o.put("key", e.getKey());
            o.put("count", e.getValue());
            arr.put(o);
        }
        JSONObject r = new JSONObject();
        r.put("group_by", groupBy);
        r.put("total_records", collected().records.size());
        r.put("groups", arr);
        return r;
    }

    // ---------------------------------------------------------------- 辅助

    private static final class SessionRecords {
        List<Exporter.Record> records;
        String matchedBy;
    }

    private SessionRecords resolveSessionRecords(JSONObject args) throws Exception {
        String sessionId = args.optString("session_id", "");
        SessionRecords sr = new SessionRecords();
        if (!sessionId.isEmpty()) {
            sr.records = new ArrayList<>();
            for (Exporter.Record rec : collected().records) {
                if (sessionId.equals(rec.captureSessionId)) sr.records.add(rec);
            }
            sr.matchedBy = "按会话 ID 精确匹配";
            if (sr.records.isEmpty()) {
                throw new IllegalArgumentException(
                        "会话 " + sessionId + " 下没有记录");
            }
            return sr;
        }
        String dateText = args.optString("date_text", "");
        if (dateText.isEmpty()) {
            throw new IllegalArgumentException("需要 session_id 或 date_text 之一");
        }
        Exporter.SessionMatch match = Exporter.findSessionRecords(
                collected(), dateText, args.optString("duration_text", null));
        sr.records = match.records;
        sr.matchedBy = match.matchedBy;
        if (sr.records.isEmpty()) {
            throw new IllegalArgumentException("没匹配到 " + dateText + " 这次抓包");
        }
        return sr;
    }

    private JSONObject exportResultJson(Exporter.Result result) throws JSONException {
        JSONObject r = new JSONObject();
        r.put("count", result.count);
        r.put("with_body", result.withBody);
        r.put("redacted", result.redacted);
        r.put("har_path", result.harPath);
        r.put("json_path", result.jsonPath);
        if (result.matchedBy != null) r.put("matched_by", result.matchedBy);
        return r;
    }

    private JSONObject summary(Exporter.Record rec, Redactor.Rules rules)
            throws JSONException {
        JSONObject o = new JSONObject();
        o.put("id", rec.sessionId == null ? JSONObject.NULL : rec.sessionId);
        o.put("capture_session_id",
                rec.captureSessionId == null ? JSONObject.NULL : rec.captureSessionId);
        o.put("time", rec.timeMs == 0 ? JSONObject.NULL : Exporter.isoTime(rec.timeMs));
        o.put("app", rec.app == null ? JSONObject.NULL : rec.app);
        o.put("method", rec.method == null ? JSONObject.NULL : rec.method);
        o.put("url", rec.url == null ? ""
                : (rules != null ? Redactor.redactUrl(rec.url, rules)
                        : rec.url));
        o.put("host", hostOf(rec.url));
        o.put("status", rec.status == null ? JSONObject.NULL : rec.status);
        o.put("request_body_size",
                rec.request == null ? 0 : rec.request.body.length);
        o.put("response_body_size",
                rec.response == null ? 0 : rec.response.body.length);
        return o;
    }

    private JSONObject messageJson(Exporter.Message msg, boolean includeBody,
                                   int maxBody, Redactor.Rules rules)
            throws JSONException {
        if (msg == null) return null;
        JSONObject o = new JSONObject();
        o.put("start_line", rules != null
                ? Redactor.redactStartLine(msg.startLine, rules)
                : msg.startLine);
        JSONArray headers = new JSONArray();
        for (String[] h : msg.headers) {
            JSONObject ho = new JSONObject();
            ho.put("name", h[0]);
            ho.put("value", rules != null
                    ? Redactor.redactHeader(h[0], h[1], rules) : h[1]);
            headers.put(ho);
        }
        o.put("headers", headers);
        o.put("body_size", msg.body.length);
        if (includeBody && msg.body.length > 0) {
            String text = Exporter.utf8OrNull(msg.body);
            if (text != null) {
                if (rules != null) text = Redactor.redactBody(text, rules);
                boolean truncated = text.length() > maxBody;
                o.put("body", truncated ? text.substring(0, maxBody) : text);
                o.put("body_truncated", truncated);
            } else if (rules != null) {
                // 二进制 body 没法扫描清洗，脱敏时不返回原文
                o.put("body_omitted", "二进制 body，脱敏模式下不返回"
                        + "（redact=false 可查看）");
            } else {
                String b64 = Base64.encodeToString(msg.body, Base64.NO_WRAP);
                boolean truncated = b64.length() > maxBody;
                o.put("body_base64", truncated ? b64.substring(0, maxBody) : b64);
                o.put("body_truncated", truncated);
            }
        }
        return o;
    }

    private boolean matchesQuery(Exporter.Record rec, String queryLower) {
        if (lower(rec.url).contains(queryLower)) return true;
        if (lower(rec.app).contains(queryLower)) return true;
        return messageContains(rec.request, queryLower)
                || messageContains(rec.response, queryLower);
    }

    private boolean messageContains(Exporter.Message msg, String queryLower) {
        if (msg == null) return false;
        if (lower(msg.startLine).contains(queryLower)) return true;
        for (String[] h : msg.headers) {
            if (lower(h[0] + ": " + h[1]).contains(queryLower)) return true;
        }
        String text = Exporter.utf8OrNull(msg.body);
        return text != null && lower(text).contains(queryLower);
    }

    private static String hostOf(String url) {
        if (url == null || url.isEmpty()) return "";
        try {
            String host = new URI(url).getHost();
            return host == null ? "" : host;
        } catch (Exception e) {
            return "";
        }
    }

    private static long parseTimeArg(String text) {
        if (text == null || text.trim().isEmpty()) return 0;
        text = text.trim();
        try {
            long v = Long.parseLong(text);
            while (v > 100000000000L) v /= 1000;
            return v * 1000;
        } catch (NumberFormatException ignored) {
        }
        for (String fmt : new String[]{"yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd"}) {
            try {
                return new SimpleDateFormat(fmt, Locale.US).parse(text).getTime();
            } catch (Exception ignored) {
            }
        }
        return 0;
    }

    private static String lower(String s) {
        return s == null ? "" : s.toLowerCase(Locale.US);
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }
}
