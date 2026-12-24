package com.hcyexport.module;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/**
 * MCP 模块设置，存在 HttpCanary 自己的 SharedPreferences 里
 * （代码运行在 HttpCanary 进程内，设置面板也在它的设置页里）。
 */
public final class McpSettings {
    private static final String PREFS = "hcy_export_mcp";
    public static final int DEFAULT_PORT = 8765;

    private final SharedPreferences prefs;

    public McpSettings(Context context) {
        prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public boolean isEnabled() {
        return prefs.getBoolean("enabled", true);
    }

    public void setEnabled(boolean enabled) {
        prefs.edit().putBoolean("enabled", enabled).apply();
    }

    public int getPort() {
        int port = prefs.getInt("port", DEFAULT_PORT);
        return (port >= 1024 && port <= 65535) ? port : DEFAULT_PORT;
    }

    public void setPort(int port) {
        if (port >= 1024 && port <= 65535) {
            prefs.edit().putInt("port", port).apply();
        }
    }

    /** Bearer token，首次访问时生成并持久化。 */
    public String getToken() {
        String token = prefs.getString("token", null);
        if (token == null || token.isEmpty()) {
            token = UUID.randomUUID().toString().replace("-", "");
            prefs.edit().putString("token", token).apply();
        }
        return token;
    }

    public String resetToken() {
        String token = UUID.randomUUID().toString().replace("-", "");
        prefs.edit().putString("token", token).apply();
        return token;
    }

    /** 查询结果默认脱敏 Authorization / Cookie / token 等。 */
    public boolean isRedactDefault() {
        return prefs.getBoolean("redact_default", true);
    }

    public void setRedactDefault(boolean redact) {
        prefs.edit().putBoolean("redact_default", redact).apply();
    }

    /** 导出 HAR/JSON 时是否自动清洗 Cookie/Token 等敏感信息。默认关，保持原样导出。 */
    public boolean isExportRedact() {
        return prefs.getBoolean("export_redact", false);
    }

    public void setExportRedact(boolean redact) {
        prefs.edit().putBoolean("export_redact", redact).apply();
    }

    /** 是否监听 0.0.0.0（局域网可达）；默认只绑 127.0.0.1。 */
    public boolean isLanEnabled() {
        return prefs.getBoolean("lan", false);
    }

    public void setLanEnabled(boolean lan) {
        prefs.edit().putBoolean("lan", lan).apply();
    }

    /** 是否监听 IPv6（[::] / [::1]）；关掉后只绑 IPv4，地址列表也不显示 IPv6。 */
    public boolean isIpv6Enabled() {
        return prefs.getBoolean("ipv6", true);
    }

    public void setIpv6Enabled(boolean ipv6) {
        prefs.edit().putBoolean("ipv6", ipv6).apply();
    }

    /** 用户扫描后勾选的清洗参数名（归一化）；未自定义时返回 null 用默认规则。 */
    public Set<String> getRedactKeys() {
        if (!prefs.getBoolean("redact_customized", false)) return null;
        return new HashSet<>(prefs.getStringSet("redact_keys",
                new HashSet<String>()));
    }

    public void setRedactKeys(Set<String> keys) {
        prefs.edit().putBoolean("redact_customized", true)
                .putStringSet("redact_keys", new HashSet<>(keys)).apply();
    }

    public void clearRedactKeys() {
        prefs.edit().putBoolean("redact_customized", false)
                .remove("redact_keys").apply();
    }

    public Redactor.Rules redactRules() {
        return new Redactor.Rules(getRedactKeys());
    }

    public String endpointUrl() {
        return "http://127.0.0.1:" + getPort() + "/mcp";
    }

    /** 给 MCP 客户端粘贴的配置片段（Streamable HTTP + Bearer 鉴权）。 */
    public String clientConfigJson() {
        return clientConfigJson(endpointUrl());
    }

    public String clientConfigJson(String url) {
        return "{\n"
                + "  \"mcpServers\": {\n"
                + "    \"httpcanary\": {\n"
                + "      \"url\": \"" + url + "\",\n"
                + "      \"headers\": {\n"
                + "        \"Authorization\": \"Bearer " + getToken() + "\"\n"
                + "      }\n"
                + "    }\n"
                + "  }\n"
                + "}";
    }
}
