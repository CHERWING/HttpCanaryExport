# HttpCanary 历史导出 — LSPosed 模块

在 HttpCanary 历史记录列表里左右滑动某一行导出那一次抓包；
并内嵌 MCP Server，让 AI 客户端查询/导出抓包历史。

## 安装使用

1. 安装 `HttpCanaryExport-lsposed-v1.5.2.apk`（包名 `com.hcyexport.module`，Android 7.0+）。
2. 打开 LSPosed → 模块 → 启用「HttpCanary 历史导出」，作用域勾选 HttpCanary
   （普通版 `com.guoshi.httpcanary` / 高级版 `com.guoshi.httpcanary.premium`，
   作用域已预置，默认就会勾上）。
3. **强制停止 HttpCanary 后重新打开**（LSPosed 只在进程启动时注入）。
4. 在历史记录列表里**左右滑动某一行**，确认后导出那一次抓包，
   文件在 `Download/HttpCanaryExport/httpcanary_时间_session.har` 和同名 `.json`，
   导出完成弹窗里可直接分享 HAR。长按删除、点击进入、上下滚动都不受影响。

滑动没反应时排查：模块是否启用、作用域是否勾对包名、HttpCanary 是否强停重开；
LSPosed 日志里搜 `HcyExport`，正常会有 `HcyExport: hooking com.guoshi.httpcanary`。

## MCP 服务

HttpCanary 打开后，模块自动在手机 `127.0.0.1:8765/mcp` 提供 MCP
（Streamable HTTP，无状态模式）。开关、端口、Token、默认脱敏、局域网访问
都在 HttpCanary 设置页顶部的「历史导出 · MCP 服务」面板里改。
面板里的 Token 默认打码显示（只露首尾 4 位，点按才显示完整，离开设置页自动恢复打码），截图分享设置页不会带出完整 Token；「复制客户端配置」不受影响。

电脑端连接：

```bash
adb forward tcp:8765 tcp:8765
curl http://127.0.0.1:8765/health   # 健康检查
```

支持 HTTP MCP 的客户端直接用面板里「复制客户端配置」得到的 JSON；
只支持 stdio 的客户端用源码包根目录的 `mcp_bridge.py` 做桥接
（用法见文件头注释）。

提供的 tools：

| tool | 说明 |
|---|---|
| `list_sessions` | 列历史抓包会话（时间/条数/持续时间） |
| `search_records` | 按关键词/App/域名/方法/状态码/时间搜索记录摘要 |
| `get_record` | 单条完整请求+响应（可脱敏、body 截断） |
| `get_session_records` | 某次会话的全部记录摘要 |
| `export_session` | 导出某次会话为 HAR + JSON，返回路径 |
| `export_all` | 导出全部/最近 N 条为 HAR + JSON，返回路径 |
| `stats` | 按 App/域名/状态码/方法统计 |

设置面板里有「导出时自动清洗敏感信息」开关（默认关）：打开后滑动导出和
MCP 导出都会把 Cookie/Authorization/Token 等替换成 `***`（含 URL 参数、JSON/表单 body 字段、JWT），文件名带 `_redacted` 后缀；
MCP 的 export_session/export_all 也可传 `redact` 参数单次覆盖。
设置里导出清洗开关开着时，滑动导出先扫描这一条历史里出现过的头名/URL 参数/body 字段；开关关着不扫描，直接原样导出
（带次数和来源），弹窗多选勾选要清洗的，点「按勾选清洗导出」或
「原样导出」；弹窗里有独立的「保存清洗参数到设置」按钮，点它就把
当前勾选记到设置，不用先导出，导出本身不保存；下次默认按保存的
勾选（Bearer/JWT 形态清洗始终保留）。
MCP 导出用保存的名单。
收藏页左右滑动任意一条包进入多选模式（被滑的默认选中），点选其他
条目后点底部操作栏「导出」，再走同一套清洗流程；选中的收藏导出为
一个 HAR + JSON（文件名带 favorites）。收藏标记靠收藏标志列/收藏表
自动发现，行 URL 截断时用方法 + URL 前缀匹配。
「允许 IPv6 监听」开关（默认开）关掉后只绑 IPv4，地址列表也不显示 IPv6。
MCP 查询脱敏（面板「查询结果默认脱敏」，默认开）覆盖 search_records /
get_session_records 的摘要 URL 和 get_record 的 URL、起始行、敏感头、
body 字段，三个工具都可传 `redact` 单次覆盖；脱敏时二进制 body 不返回。
清洗名单与滑动导出保存的共用一份。设置面板里点「已保存的清洗参数」
弹窗取消勾选即可移除，也可恢复默认规则。

安全：默认只绑 127.0.0.1 且强制 Bearer Token，查询默认脱敏；
局域网监听默认关，开了也务必只在可信网络用。

## 原理

- 经典 Xposed API 82（`assets/xposed_init` + manifest meta-data），
  LSPosed 原版及各分支（mod / Vector 等）都能加载，不依赖新版 libxposed。
- 不猜历史记录页的混淆类名：Hook `Activity.onResume` 后包装 Window.Callback
  观察手势，靠行内文本（日期 + 记录数）识别历史会话行，HttpCanary 升级换 UI 也不容易失效。
- 点击后在 HttpCanary 自己进程里读 `databases/app` 的 `HTTP_CAPTURE_RECORD` 表
  + 外部 cache 的 `http_req_*.hcy` / `http_rsp_*.hcy`，按 UUID 合并；
  同进程读私有数据库不需要额外 root 授权。
- 写文件优先走 MediaStore 写 `Download/HttpCanaryExport/`（Android 10+ 无需存储权限），
  失败依次退到直接写 Download、再退到 `Android/data/<包名>/files/HttpCanaryExport/`。
- gzip / chunked 自动还原，二进制 body 在 HAR/JSON 里走 base64。

## 从源码构建

不用 Gradle / Android Studio，手工流水线（aapt2 + javac + d8 + apksigner）：

```bash
# 前置：JDK 17+、Android SDK（platforms;android-34 + build-tools）
./build_apk.sh
# 或指定路径：JAVA_HOME=... ANDROID_HOME=... ./build_apk.sh
```

Xposed API 用 `stubs/` 里的编译期桩（只声明本模块用到的签名，与 API 82 一致），
桩类不进 dex，运行时由 LSPosed 提供。首次构建自动生成 `debug.keystore` 签名；
换机器重建会生成新 key，覆盖安装前需先卸载旧模块，正式分发请换自己的签名。

## 注意

导出文件含真实 Cookie / Token / 账号信息，别直接分享给别人。
cache 被清理过的记录只剩数据库索引，导出弹窗会提示有几条缺完整报文。
