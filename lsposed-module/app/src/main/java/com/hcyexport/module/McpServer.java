package com.hcyexport.module;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 内嵌 MCP Server：极简 HTTP/1.1 + Streamable HTTP 传输（无状态模式）。
 *
 * 默认只绑 127.0.0.1，电脑端用 adb forward 转发后连接；
 * 所有 /mcp 请求都要带 Authorization: Bearer <token>。
 * 抓包数据含真实 Token/Cookie，不要在不可信网络开局域网监听。
 */
public final class McpServer {
    private static final String TAG = "HcyExport";
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static McpServer instance;

    private final Context context;
    private final McpSettings settings;
    private final McpTools tools;
    private final List<ServerSocket> serverSockets = new ArrayList<>();
    private volatile boolean running;
    private volatile String lastError;

    private McpServer(Context context) {
        this.context = context.getApplicationContext();
        this.settings = new McpSettings(this.context);
        this.tools = new McpTools(this.context, settings);
    }

    public static synchronized McpServer get(Context context) {
        if (instance == null) instance = new McpServer(context);
        return instance;
    }

    /** 设置里启用时确保服务在跑；已在跑则什么都不做。 */
    public synchronized void ensureStarted() {
        if (!settings.isEnabled()) {
            stop();
            return;
        }
        if (running) return;
        start();
    }

    public synchronized void restart() {
        stop();
        if (settings.isEnabled()) start();
    }

    public synchronized void stop() {
        running = false;
        for (ServerSocket socket : serverSockets) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
        serverSockets.clear();
    }

    public boolean isRunning() {
        return running;
    }

    public String statusText() {
        if (running) {
            String scope = settings.isLanEnabled() ? "局域网" : "本机";
            String families = settings.isIpv6Enabled()
                    ? "IPv4+IPv6" : "仅 IPv4";
            return "运行中 · " + scope + " " + families + " :"
                    + settings.getPort() + "/mcp";
        }
        if (!settings.isEnabled()) return "已关闭";
        return "未运行" + (lastError == null ? "" : "（" + lastError + "）");
    }

    private void start() {
        // IPv4 与 IPv6 各绑一个 socket：双栈系统上第二个可能因地址占用失败，
        // 那说明第一个已同时覆盖双栈，忽略即可；两个都失败才算启动失败。
        boolean ipv6 = settings.isIpv6Enabled();
        String[] binds = settings.isLanEnabled()
                ? (ipv6 ? new String[]{"0.0.0.0", "::"}
                        : new String[]{"0.0.0.0"})
                : (ipv6 ? new String[]{"127.0.0.1", "::1"}
                        : new String[]{"127.0.0.1"});
        Exception failure = null;
        for (String bind : binds) {
            try {
                ServerSocket socket = new ServerSocket(settings.getPort(), 16,
                        InetAddress.getByName(bind));
                serverSockets.add(socket);
            } catch (Exception e) {
                failure = e;
                Log.i(TAG, "MCP bind " + bind + " skipped: " + e.getMessage());
            }
        }
        if (serverSockets.isEmpty()) {
            running = false;
            lastError = failure == null ? "bind failed"
                    : String.valueOf(failure.getMessage());
            Log.e(TAG, "MCP server start failed", failure);
            return;
        }
        running = true;
        lastError = null;
        for (final ServerSocket serverSocket : serverSockets) {
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    acceptLoop(serverSocket);
                }
            }, "hcy-mcp-server");
            t.setDaemon(true);
            t.start();
        }
        Log.i(TAG, "MCP server started: " + statusText());
    }

    private void acceptLoop(ServerSocket serverSocket) {
        while (running) {
            try {
                final Socket socket = serverSocket.accept();
                Thread t = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        handleConnection(socket);
                    }
                }, "hcy-mcp-client");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                if (running) Log.w(TAG, "MCP accept failed", e);
            }
        }
    }

    // ---------------------------------------------------------------- HTTP

    private void handleConnection(Socket socket) {
        try {
            socket.setSoTimeout(30000);
            InputStream in = socket.getInputStream();
            String headerText = readHeaders(in);
            if (headerText == null) return;
            String[] lines = headerText.split("\r\n");
            String[] requestLine = lines[0].split(" ");
            if (requestLine.length < 2) {
                respond(socket, 400, "text/plain", "bad request", null);
                return;
            }
            String method = requestLine[0];
            String path = requestLine[1];
            Map<String, String> headers = new HashMap<>();
            for (int i = 1; i < lines.length; i++) {
                int c = lines[i].indexOf(':');
                if (c > 0) {
                    headers.put(lines[i].substring(0, c).trim()
                                    .toLowerCase(java.util.Locale.US),
                            lines[i].substring(c + 1).trim());
                }
            }

            if ("/health".equals(path)) {
                respond(socket, 200, "application/json",
                        "{\"ok\":true,\"server\":\"" + McpProtocol.SERVER_NAME
                                + "\",\"version\":\"" + McpProtocol.SERVER_VERSION
                                + "\"}", null);
                return;
            }
            if (!path.startsWith("/mcp")) {
                respond(socket, 404, "text/plain", "not found", null);
                return;
            }
            if (!isAuthorized(headers)) {
                respond(socket, 401, "application/json",
                        McpProtocol.error(null, -32001,
                                "Unauthorized: 需要 Authorization: Bearer <token>")
                                .toString(), null);
                return;
            }
            if ("GET".equals(method) || "DELETE".equals(method)) {
                // 无状态模式不提供服务端 SSE 流
                respond(socket, 405, "text/plain",
                        "Method Not Allowed (stateless server)", null);
                return;
            }
            if (!"POST".equals(method)) {
                respond(socket, 405, "text/plain", "Method Not Allowed", null);
                return;
            }

            int contentLength = parseInt(headers.get("content-length"), 0);
            byte[] body = readExactly(in, contentLength);
            String text = new String(body, UTF8).trim();
            if (text.isEmpty()) {
                respond(socket, 400, "application/json",
                        McpProtocol.error(null, -32700, "Parse error: empty body")
                                .toString(), null);
                return;
            }

            Map<String, String> extra = new HashMap<>();
            String responseBody;
            int status = 200;
            try {
                if (text.startsWith("[")) { // 兼容旧客户端的 batch
                    JSONArray batch = new JSONArray(text);
                    JSONArray out = new JSONArray();
                    for (int i = 0; i < batch.length(); i++) {
                        JSONObject r = McpProtocol.handle(
                                batch.getJSONObject(i), tools);
                        if (r != null) out.put(r);
                    }
                    if (out.length() == 0) {
                        status = 202;
                        responseBody = "";
                    } else {
                        responseBody = out.toString();
                    }
                } else {
                    JSONObject request = new JSONObject(text);
                    if ("initialize".equals(request.optString("method"))) {
                        extra.put("Mcp-Session-Id", UUID.randomUUID().toString());
                    }
                    JSONObject r = McpProtocol.handle(request, tools);
                    if (r == null) {
                        status = 202;
                        responseBody = "";
                    } else {
                        responseBody = r.toString();
                    }
                }
            } catch (Exception e) {
                status = 400;
                responseBody = McpProtocol.error(null, -32700,
                        "Parse error: " + e.getMessage()).toString();
            }
            respond(socket, status, "application/json", responseBody, extra);
        } catch (Exception e) {
            Log.w(TAG, "MCP connection failed", e);
        } finally {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    private boolean isAuthorized(Map<String, String> headers) {
        String token = settings.getToken();
        String auth = headers.get("authorization");
        if (auth != null && auth.equals("Bearer " + token)) return true;
        String header = headers.get("x-mcp-token");
        return token.equals(header);
    }

    private String readHeaders(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int matched = 0;
        int b;
        byte[] end = {'\r', '\n', '\r', '\n'};
        while ((b = in.read()) != -1) {
            out.write(b);
            if (out.size() > 65536) return null;
            if (b == end[matched]) {
                matched++;
                if (matched == end.length) break;
            } else {
                matched = b == '\r' ? 1 : 0;
            }
        }
        if (out.size() == 0) return null;
        return new String(out.toByteArray(), UTF8);
    }

    private byte[] readExactly(InputStream in, int length) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int remaining = length;
        while (remaining > 0) {
            int n = in.read(buf, 0, Math.min(buf.length, remaining));
            if (n == -1) break;
            out.write(buf, 0, n);
            remaining -= n;
        }
        return out.toByteArray();
    }

    private void respond(Socket socket, int status, String contentType,
                         String body, Map<String, String> extraHeaders)
            throws IOException {
        byte[] bodyBytes = body.getBytes(UTF8);
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(status).append(' ')
                .append(reason(status)).append("\r\n");
        sb.append("Content-Type: ").append(contentType).append("; charset=utf-8\r\n");
        sb.append("Content-Length: ").append(bodyBytes.length).append("\r\n");
        sb.append("Connection: close\r\n");
        if (extraHeaders != null) {
            for (Map.Entry<String, String> e : extraHeaders.entrySet()) {
                sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            }
        }
        sb.append("\r\n");
        OutputStream out = socket.getOutputStream();
        out.write(sb.toString().getBytes(UTF8));
        out.write(bodyBytes);
        out.flush();
    }

    private static String reason(int status) {
        switch (status) {
            case 200: return "OK";
            case 202: return "Accepted";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            default: return "Error";
        }
    }

    private static int parseInt(String s, int fallback) {
        try {
            return s == null ? fallback : Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
