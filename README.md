# HttpCanaryExport

> HttpCanary 历史抓包导出 LSPosed 模块 + 内嵌 MCP 服务，作者 **CHERWIN**

HttpCanary 自带的分享/导出只能一条条来，历史记录没法整批导出，也没法给 AI 客户端查。这个项目补上三件事：

- **滑动导出**：历史记录列表里左右滑动任意一行，导出那一次抓包的全部记录（HAR + JSON）
- **收藏多选导出**：收藏页左右滑动任意一条包进入多选，点选后批量导出
- **内嵌 MCP 服务**：在 HttpCanary 进程里跑一个 MCP Server，AI 客户端可以直接查询/导出抓包历史
- **敏感信息清洗**：导出前扫描参数、勾选要清洗的（Cookie / Token / Authorization 等替换成 `***`），再分享不怕泄密

![version](https://img.shields.io/badge/version-1.5.2-blue)
![platform](https://img.shields.io/badge/Android-LSPosed-green)
![license](https://img.shields.io/badge/license-MIT-lightgrey)

---

## 功能一览

### 滑动导出（历史记录）

在历史记录列表里**左右滑动某一行**，确认后导出那一次抓包会话的全部记录。长按删除、点击进入、上下滚动都不受影响。

导出文件在 `Download/HttpCanaryExport/` 下，HAR + JSON 各一份，HAR 可用 Chrome DevTools / Charles / mitmproxy 打开。完成弹窗可直接分享 HAR。

### 收藏多选导出

收藏页**左右滑动任意一条包**进入多选模式（滑的那条默认选中），点选其他条目，底部操作栏有「已选 N 条 / 全选 / 取消 / 导出」，选中的收藏导出为一份 HAR + JSON。

### 敏感信息清洗

设置里打开「导出时扫描并清洗敏感信息」后，导出时会先**扫描这次要导出的记录**里出现的参数（请求/响应头、URL 参数、Body 字段），弹窗勾选要清洗的，选中的值替换成 `***`，文件名带 `_redacted` 后缀。

- 弹窗里点「保存清洗参数到设置」，勾选会记到设置里，下次导出和 MCP 查询/导出都按这份名单清洗
- 设置面板里可随时取消勾选已保存的参数，或恢复默认规则
- 开关关着时不扫描，直接原样导出

### 内嵌 MCP 服务

HttpCanary 打开后自动在 `127.0.0.1:8765/mcp` 提供 MCP 接口（Streamable HTTP，Bearer Token 鉴权），开关 / 端口 / Token / 局域网访问都在 HttpCanary 设置页顶部的「历史导出 · MCP 服务」面板里。

| 工具 | 说明 |
|---|---|
| `list_sessions` | 列出抓包会话 |
| `search_records` | 按关键词 / App / 主机 / 方法 / 状态码搜索记录 |
| `get_record` | 取单条记录的完整请求/响应 |
| `get_session_records` | 列出某次会话的记录摘要 |
| `export_session` | 导出某次会话为 HAR + JSON |
| `export_all` | 导出全部（或最近 N 条）记录 |
| `stats` | 按 App / 主机 / 状态码 / 方法统计 |

查询结果默认脱敏（Token / Cookie 等），可用每次调用的 `redact` 参数覆盖。只支持 stdio 的 MCP 客户端可以用仓库里的 `mcp_bridge.py` 转发。

电脑端连接（USB 转发）：

```bash
adb forward tcp:8765 tcp:8765
# 客户端 URL: http://127.0.0.1:8765/mcp
# Authorization: Bearer <设置面板里的 Token>
```

也可以在面板里打开局域网访问（支持 IPv4 / IPv6，可单独关 IPv6 监听），面板会列出全部网卡地址，一键复制客户端配置。

> ⚠️ 局域网访问打开后，服务靠 Bearer Token 防护。手机有公网 IPv6 时可能被外网扫到，建议关掉 IPv6 监听或用完就关局域网访问，Token 泄露后在面板里重置。

---

## 安装

1. 到 [Releases](https://github.com/CHERWING/HttpCanaryExport/releases) 下载最新 APK 安装
2. 在 LSPosed 里启用本模块，作用域勾选 HttpCanary（普通版 `com.guoshi.httpcanary` / 高级版 `com.guoshi.httpcanary.premium`）
3. 强制停止 HttpCanary 后重新打开

要求：已 root + LSPosed（经典 Xposed API 82，兼容 LSPosed 原版及常见分支）。

## 其他工具

仓库里还带两个不用模块的方案：

| 方案 | 文件 | 说明 |
|---|---|---|
| 离线提取 | `httpcanary_export.py` | 零依赖 Python，adb 拉取或手动拷文件后导出 HAR/JSON/CSV/curl，支持过滤和 `--redact` 脱敏 |
| Frida 注入 | `frida_export_hook.js` | Frida 版导出按钮注入 |
| MCP stdio 桥 | `mcp_bridge.py` | 给只支持 stdio 的 MCP 客户端转发到手机上的 HTTP 端点 |

HttpCanary 历史数据分两处存：数据库 `/data/data/com.guoshi.httpcanary/databases/app`（索引信息，无 root 拿不到）和外部缓存 `/sdcard/Android/data/com.guoshi.httpcanary/cache/` 下的 `http_req_<uuid>.hcy` / `http_rsp_<uuid>.hcy`（原始报文）。模块在 HttpCanary 进程内读取，所以不需要额外授权。

## 构建

模块不用 Gradle，手动流水线（aapt2 + javac + d8 + apksigner）：

```bash
cd lsposed-module
# 需要 JDK 17 和 Android SDK（platform 34 / build-tools 34.0.0），路径见 build_apk.sh
./build_apk.sh
```

签名 key 不在仓库里，自己构建的包和 Release 包签名不同，安装前需先卸载旧版。

## 注意

导出文件含真实 Cookie / Token / 账号数据，别直接分享给别人；要分享先开清洗导出，或用离线工具的 `--redact`。

## License

[MIT](LICENSE)
