package com.hcyexport.module;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * MCP 协议层（JSON-RPC 2.0），与传输层（HTTP）和工具实现解耦，
 * 方便在 JVM 上单测。实现 initialize / ping / tools/list / tools/call，
 * 无状态模式：不要求客户端回传 Mcp-Session-Id。
 */
public final class McpProtocol {
    public static final String SERVER_NAME = "httpcanary-mcp";
    public static final String SERVER_VERSION = "1.5.2";
    private static final Set<String> SUPPORTED_VERSIONS = new HashSet<>(Arrays.asList(
            "2024-11-05", "2025-03-26", "2025-06-18", "2025-11-25"));
    private static final String DEFAULT_VERSION = "2025-06-18";

    public interface Tools {
        JSONArray listTools() throws Exception;

        /** 返回结构化结果对象；抛异常表示工具执行失败。 */
        JSONObject call(String name, JSONObject arguments) throws Exception;
    }

    private McpProtocol() {
    }

    /**
     * 处理一条 JSON-RPC 消息。通知（无 id）返回 null，
     * HTTP 层据此回 202 Accepted。
     */
    public static JSONObject handle(JSONObject request, Tools tools) {
        Object id = request.opt("id");
        boolean isNotification = !request.has("id") || id == JSONObject.NULL;
        String method = request.optString("method", "");
        JSONObject params = request.optJSONObject("params");
        if (params == null) params = new JSONObject();
        try {
            switch (method) {
                case "initialize":
                    return result(id, initializeResult(params));
                case "ping":
                    return result(id, new JSONObject());
                case "tools/list": {
                    JSONObject r = new JSONObject();
                    r.put("tools", tools.listTools());
                    return result(id, r);
                }
                case "tools/call":
                    return result(id, callTool(params, tools));
                default:
                    if (isNotification) return null;
                    return error(id, -32601, "Method not found: " + method);
            }
        } catch (Exception e) {
            if (isNotification) return null;
            return error(id, -32603, "Internal error: " + e);
        }
    }

    private static JSONObject initializeResult(JSONObject params) throws JSONException {
        String clientVersion = params.optString("protocolVersion", "");
        JSONObject capabilities = new JSONObject();
        JSONObject toolsCap = new JSONObject();
        toolsCap.put("listChanged", false);
        capabilities.put("tools", toolsCap);
        JSONObject serverInfo = new JSONObject();
        serverInfo.put("name", SERVER_NAME);
        serverInfo.put("title", "HttpCanary 抓包历史");
        serverInfo.put("version", SERVER_VERSION);
        JSONObject r = new JSONObject();
        r.put("protocolVersion", SUPPORTED_VERSIONS.contains(clientVersion)
                ? clientVersion : DEFAULT_VERSION);
        r.put("capabilities", capabilities);
        r.put("serverInfo", serverInfo);
        r.put("instructions",
                "查询和导出本机 HttpCanary 的抓包历史。先用 list_sessions 看有哪些"
                + "抓包会话，用 search_records 按 App/URL/状态码搜索，"
                + "用 get_record 看单条完整请求响应，用 export_session/export_all 导出 HAR。"
                + "结果默认脱敏，需要真实 Token/Cookie 时传 redact=false。");
        return r;
    }

    private static JSONObject callTool(JSONObject params, Tools tools)
            throws JSONException {
        String name = params.optString("name", "");
        JSONObject arguments = params.optJSONObject("arguments");
        if (arguments == null) arguments = new JSONObject();
        JSONObject r = new JSONObject();
        JSONArray content = new JSONArray();
        try {
            JSONObject structured = tools.call(name, arguments);
            JSONObject text = new JSONObject();
            text.put("type", "text");
            text.put("text", structured.toString(2));
            content.put(text);
            r.put("content", content);
            r.put("structuredContent", structured);
            r.put("isError", false);
        } catch (Exception e) {
            JSONObject text = new JSONObject();
            text.put("type", "text");
            text.put("text", "工具 " + name + " 执行失败: " + e.getMessage());
            content.put(text);
            r.put("content", content);
            r.put("isError", true);
        }
        return r;
    }

    private static JSONObject result(Object id, JSONObject result) throws JSONException {
        JSONObject r = new JSONObject();
        r.put("jsonrpc", "2.0");
        r.put("id", id == null ? JSONObject.NULL : id);
        r.put("result", result);
        return r;
    }

    public static JSONObject error(Object id, int code, String message) {
        try {
            JSONObject err = new JSONObject();
            err.put("code", code);
            err.put("message", message);
            JSONObject r = new JSONObject();
            r.put("jsonrpc", "2.0");
            r.put("id", id == null ? JSONObject.NULL : id);
            r.put("error", err);
            return r;
        } catch (JSONException e) {
            return new JSONObject();
        }
    }
}
