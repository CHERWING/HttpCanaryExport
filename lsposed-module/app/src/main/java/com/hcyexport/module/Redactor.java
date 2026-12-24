package com.hcyexport.module;

import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 导出清洗：把 Cookie / Authorization / Token 等敏感信息替换成 ***。
 * 纯 Java 实现，可在 JVM 上单测。清洗范围：
 * - 敏感请求/响应头（Cookie、Authorization、各类 token/key 头）
 * - URL query 里的敏感参数
 * - body 里 JSON / 表单的敏感字段、Bearer/Basic 凭证、JWT
 */
public final class Redactor {
    public static final String MASK = "***";

    private static final String[] SENSITIVE_KEY_PARTS = {
            "token", "cookie", "authorization", "auth", "password", "passwd",
            "secret", "apikey", "api_key", "api-key", "session", "credential",
            "ticket", "privatekey", "private_key", "sign", "signature"
    };

    private static final Pattern BEARER_RE = Pattern.compile(
            "(?i)\\b(Bearer|Basic)\\s+[A-Za-z0-9._~+/=-]{8,}");
    private static final Pattern JWT_RE = Pattern.compile(
            "\\beyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{4,}\\b");
    // JSON: "key": "value" / "key": 12345
    private static final Pattern JSON_KV_RE = Pattern.compile(
            "\"([A-Za-z0-9_\\-.]+)\"(\\s*:\\s*)(\"(?:\\\\.|[^\"\\\\])*\"|-?\\d[\\d.]*)");
    // 表单/query: key=value（& 或开头分隔）
    private static final Pattern FORM_KV_RE = Pattern.compile(
            "(^|[&;?\\s])([A-Za-z0-9_\\-.]+)=([^&;\\s]*)");

    private Redactor() {
    }

    /**
     * 一套清洗规则：keys 为 null 表示用内置敏感词启发式；
     * 非 null 表示只清洗用户扫描后勾选的这些参数名（归一化后精确匹配）。
     * Bearer/JWT 这类值形态清洗不受勾选影响，始终执行。
     */
    public static final class Rules {
        public static final Rules DEFAULT = new Rules(null);
        private final Set<String> keys;

        public Rules(Set<String> keys) {
            if (keys == null) {
                this.keys = null;
            } else {
                this.keys = new HashSet<>();
                for (String k : keys) this.keys.add(normalize(k));
            }
        }

        public boolean isSensitive(String key) {
            if (key == null) return false;
            return keys == null ? isSensitiveKey(key)
                    : keys.contains(normalize(key));
        }

        public boolean isCustom() {
            return keys != null;
        }
    }

    public static String normalize(String key) {
        return key == null ? "" : key.toLowerCase(Locale.US)
                .replace("-", "").replace("_", "").replace(".", "");
    }

    /** 字段名/参数名是否敏感（归一化后包含敏感词根）。 */
    public static boolean isSensitiveKey(String key) {
        if (key == null) return false;
        String norm = key.toLowerCase(Locale.US)
                .replace("-", "").replace("_", "").replace(".", "");
        if (norm.equals("pwd") || norm.equals("sid") || norm.equals("otp")) {
            return true;
        }
        for (String part : SENSITIVE_KEY_PARTS) {
            String p = part.replace("-", "").replace("_", "");
            if (norm.contains(p)) return true;
        }
        return false;
    }

    public static String redactHeader(String name, String value) {
        return redactHeader(name, value, Rules.DEFAULT);
    }

    public static String redactHeader(String name, String value, Rules rules) {
        if (value == null) return null;
        if (rules.isSensitive(name)) return MASK;
        // Location 等头里可能带敏感 query 参数
        return redactUrl(value, rules);
    }

    public static String redactUrl(String url) {
        return redactUrl(url, Rules.DEFAULT);
    }

    public static String redactUrl(String url, Rules rules) {
        if (url == null) return null;
        int q = url.indexOf('?');
        if (q < 0) return redactCredentials(url);
        StringBuilder sb = new StringBuilder(url.substring(0, q + 1));
        String query = url.substring(q + 1);
        int hash = query.indexOf('#');
        String fragment = "";
        if (hash >= 0) {
            fragment = query.substring(hash);
            query = query.substring(0, hash);
        }
        String[] pairs = query.split("&", -1);
        for (int i = 0; i < pairs.length; i++) {
            if (i > 0) sb.append('&');
            int eq = pairs[i].indexOf('=');
            if (eq > 0 && rules.isSensitive(pairs[i].substring(0, eq))) {
                sb.append(pairs[i].substring(0, eq)).append('=').append(MASK);
            } else {
                sb.append(pairs[i]);
            }
        }
        return redactCredentials(sb.append(fragment).toString());
    }

    /** 请求行（METHOD /path?query HTTP/1.1）里的 URL 清洗。 */
    public static String redactStartLine(String startLine) {
        return redactStartLine(startLine, Rules.DEFAULT);
    }

    public static String redactStartLine(String startLine, Rules rules) {
        if (startLine == null) return null;
        return redactUrl(startLine, rules);
    }

    public static String redactBody(String text) {
        return redactBody(text, Rules.DEFAULT);
    }

    public static String redactBody(String text, Rules rules) {
        if (text == null || text.isEmpty()) return text;
        String out = text;
        // JSON 敏感字段
        Matcher jm = JSON_KV_RE.matcher(out);
        StringBuffer buf = new StringBuffer();
        while (jm.find()) {
            String replacement = rules.isSensitive(jm.group(1))
                    ? "\"" + jm.group(1) + "\"" + jm.group(2) + "\"" + MASK + "\""
                    : jm.group(0);
            jm.appendReplacement(buf, Matcher.quoteReplacement(replacement));
        }
        jm.appendTail(buf);
        out = buf.toString();
        // 表单敏感字段（仅当看起来像表单时，避免误伤普通文本里的 a=b）
        if (out.contains("=") && !out.trim().startsWith("{")
                && !out.trim().startsWith("[")) {
            Matcher fm = FORM_KV_RE.matcher(out);
            buf = new StringBuffer();
            while (fm.find()) {
                String replacement = rules.isSensitive(fm.group(2))
                        ? fm.group(1) + fm.group(2) + "=" + MASK
                        : fm.group(0);
                fm.appendReplacement(buf, Matcher.quoteReplacement(replacement));
            }
            fm.appendTail(buf);
            out = buf.toString();
        }
        return redactCredentials(out);
    }

    /** 扫描抓包时提取 body 字段名（JSON 键 + 表单键）并计数。 */
    public static void extractBodyKeys(String text, Map<String, Integer> counts) {
        if (text == null || text.isEmpty()) return;
        Matcher jm = JSON_KV_RE.matcher(text);
        while (jm.find()) bump(counts, jm.group(1));
        if (text.contains("=") && !text.trim().startsWith("{")
                && !text.trim().startsWith("[")) {
            Matcher fm = FORM_KV_RE.matcher(text);
            while (fm.find()) bump(counts, fm.group(2));
        }
    }

    private static void bump(Map<String, Integer> counts, String key) {
        Integer n = counts.get(key);
        counts.put(key, n == null ? 1 : n + 1);
    }

    private static String redactCredentials(String text) {
        String out = BEARER_RE.matcher(text).replaceAll("$1 " + MASK);
        out = JWT_RE.matcher(out).replaceAll(MASK);
        return out;
    }
}
