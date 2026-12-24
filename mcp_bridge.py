#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
HttpCanary MCP stdio 桥接：给只支持 stdio 的 MCP 客户端用。

手机端模块已提供 Streamable HTTP MCP 服务（127.0.0.1:8765/mcp），
支持 HTTP MCP 的客户端可直连，不需要本桥接。只支持 stdio 的客户端
（如部分桌面 AI 应用）把本脚本配为 MCP server 命令即可：

  先转发端口：  adb forward tcp:8765 tcp:8765
  客户端配置：
  {
    "mcpServers": {
      "httpcanary": {
        "command": "python3",
        "args": ["/path/to/mcp_bridge.py", "--token", "<模块设置里的 Token>"]
      }
    }
  }

Token 也可用环境变量 HTTPCANARY_MCP_TOKEN，地址用 HTTPCANARY_MCP_URL
或 --url 覆盖（默认 http://127.0.0.1:8765/mcp）。
"""
import argparse
import json
import os
import sys
import urllib.error
import urllib.request


def main():
    parser = argparse.ArgumentParser(description="HttpCanary MCP stdio 桥接")
    parser.add_argument("--url", default=os.environ.get(
        "HTTPCANARY_MCP_URL", "http://127.0.0.1:8765/mcp"))
    parser.add_argument("--token", default=os.environ.get(
        "HTTPCANARY_MCP_TOKEN", ""))
    args = parser.parse_args()
    if not args.token:
        print("缺少 Token：用 --token 或环境变量 HTTPCANARY_MCP_TOKEN 传入"
              "（在 HttpCanary 设置页的模块面板里查看）", file=sys.stderr)
        return 2

    session_id = None
    protocol_version = None
    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue
        headers = {
            "Content-Type": "application/json",
            "Accept": "application/json, text/event-stream",
            "Authorization": "Bearer " + args.token,
        }
        if session_id:
            headers["Mcp-Session-Id"] = session_id
        if protocol_version:
            headers["MCP-Protocol-Version"] = protocol_version
        request = urllib.request.Request(
            args.url, data=line.encode("utf-8"), headers=headers,
            method="POST")
        try:
            with urllib.request.urlopen(request, timeout=120) as resp:
                if resp.headers.get("Mcp-Session-Id"):
                    session_id = resp.headers["Mcp-Session-Id"]
                body = resp.read().decode("utf-8").strip()
                status = resp.status
        except urllib.error.HTTPError as e:
            body = e.read().decode("utf-8", "replace").strip()
            status = e.code
        except Exception as e:  # 连接不上手机服务时回 JSON-RPC 错误
            req_id = None
            try:
                req_id = json.loads(line).get("id")
            except Exception:
                pass
            if req_id is not None:
                print(json.dumps({
                    "jsonrpc": "2.0", "id": req_id,
                    "error": {"code": -32000,
                              "message": f"连不上 HttpCanary MCP 服务 "
                                         f"({args.url}): {e}。"
                                         "确认 HttpCanary 已打开、模块 MCP "
                                         "服务已启用，并已执行 adb forward。"},
                }, ensure_ascii=False), flush=True)
            continue
        if status == 202 or not body:
            continue  # 通知类消息无响应
        # 兼容 SSE 响应：取最后一条 data: 行
        if body.startswith("event:") or "\ndata:" in body:
            data_lines = [ln[5:].strip() for ln in body.splitlines()
                          if ln.startswith("data:")]
            if data_lines:
                body = data_lines[-1]
        try:
            parsed = json.loads(body)
            result = parsed.get("result") or {}
            if result.get("protocolVersion"):
                protocol_version = result["protocolVersion"]
        except Exception:
            pass
        # stdio 传输要求一行一条消息
        print(body.replace("\n", " "), flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
