#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
HttpCanary 历史抓包批量导出工具（零第三方依赖，Python 3.8+）

数据来源（两路可单独用，也可合并）：
  1. 数据库  /data/data/com.guoshi.httpcanary/databases/app
             表 HTTP_CAPTURE_RECORD（SESSION_ID / TIME / APP / URL ...）
             表 CAPTURE_SESSION
  2. 缓存    /sdcard/Android/data/com.guoshi.httpcanary/cache/
             http_req_<uuid>.hcy / http_rsp_<uuid>.hcy（原始 HTTP 报文）

数据库里有来源 App、URL、时间等索引信息，完整请求/响应头和 body 在 .hcy 里，
所以最完整的导出是两者都拿到、按 UUID 合并。拿不到数据库时（无 root），
只靠外部存储的 cache 也能导出完整报文，只是缺来源 App 信息。

导出格式：har / json / jsonl / csv / txt(原始报文) / curl
"""

import argparse
import base64
import csv
import gzip
import io
import json
import os
import re
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import zlib
from datetime import datetime, timezone
from pathlib import Path
from urllib.parse import parse_qsl, quote, urlsplit, urlunsplit

PACKAGES = ["com.guoshi.httpcanary", "com.guoshi.httpcanary.premium"]
UUID_RE = re.compile(
    r"[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"
)
REQ_START_RE = re.compile(
    rb"(?m)^(GET|POST|PUT|DELETE|HEAD|OPTIONS|PATCH|TRACE|CONNECT)\s+(\S+)\s+HTTP/(\d+(?:\.\d+)?)"
)
RSP_START_RE = re.compile(rb"(?m)^HTTP/(\d+(?:\.\d+)?)\s+(\d{3})(?:\s+([^\r\n]*))?")
SENSITIVE_HEADERS = {
    "authorization", "cookie", "set-cookie", "x-api-key", "api-key",
    "x-auth-token", "auth-token", "token", "x-token", "proxy-authorization",
}
SENSITIVE_PARAMS = {
    "token", "access_token", "refresh_token", "password", "passwd", "pwd",
    "secret", "api_key", "apikey", "auth", "session", "cookie", "sign",
}


# ---------------------------------------------------------------- 基础工具

def eprint(*args):
    print(*args, file=sys.stderr)


def parse_time_value(v):
    """把数据库里各种形态的时间戳统一成带时区的 datetime，失败返回 None。"""
    if v is None or v == "":
        return None
    if isinstance(v, (bytes, bytearray)):
        v = bytes(v).decode("utf-8", "ignore").strip()
    if isinstance(v, str):
        s = v.strip()
        # ISO / 常见日期字符串
        for fmt in ("%Y-%m-%d %H:%M:%S.%f", "%Y-%m-%d %H:%M:%S",
                    "%Y/%m/%d %H:%M:%S", "%Y-%m-%dT%H:%M:%S.%f", "%Y-%m-%dT%H:%M:%S"):
            try:
                return datetime.strptime(s, fmt).astimezone()
            except ValueError:
                pass
        try:
            v = float(s)
        except ValueError:
            return None
    if isinstance(v, (int, float)):
        ts = float(v)
        # 自动判断秒 / 毫秒 / 微秒 / 纳秒
        while ts > 1e11:
            ts /= 1000.0
        if ts <= 0:
            return None
        try:
            return datetime.fromtimestamp(ts).astimezone()
        except (OverflowError, OSError, ValueError):
            return None
    return None


def iso(dt):
    return dt.isoformat(timespec="milliseconds") if dt else None


def decode_text(data: bytes):
    """返回 (文本, 是否无损)。优先 UTF-8，其次 GB18030。"""
    if not data:
        return "", True
    for enc in ("utf-8", "gb18030"):
        try:
            return data.decode(enc), True
        except UnicodeDecodeError:
            continue
    return data.decode("utf-8", "replace"), False


def jsonable(v):
    if isinstance(v, (bytes, bytearray)):
        data = bytes(v)
        text, lossless = decode_text(data)
        if lossless and all(ord(c) >= 9 for c in text):
            return text
        return {"__bytes_b64": base64.b64encode(data).decode(), "len": len(data)}
    return v


def header_get(headers, name):
    name = name.lower()
    for k, v in headers:
        if k.lower() == name:
            return v
    return None


# ---------------------------------------------------------------- 报文解析

def _dechunk(data: bytes) -> bytes:
    out = bytearray()
    pos = 0
    while pos < len(data):
        nl = data.find(b"\r\n", pos)
        sep = 2
        if nl < 0:
            nl = data.find(b"\n", pos)
            sep = 1
        if nl < 0:
            break
        size_str = data[pos:nl].split(b";")[0].strip()
        try:
            size = int(size_str, 16)
        except ValueError:
            return data
        if size == 0:
            break
        start = nl + sep
        out += data[start:start + size]
        pos = start + size + sep
    return bytes(out)


def _decode_body(body: bytes, headers) -> bytes:
    te = (header_get(headers, "transfer-encoding") or "").lower()
    if "chunked" in te:
        body = _dechunk(body)
    ce = (header_get(headers, "content-encoding") or "").lower()
    try:
        if "gzip" in ce:
            body = gzip.decompress(body)
        elif "deflate" in ce:
            try:
                body = zlib.decompress(body)
            except zlib.error:
                body = zlib.decompress(body, -zlib.MAX_WBITS)
    except Exception:
        pass  # 解不开就保留原始字节，导出时走 base64
    return body


def parse_http_message(raw: bytes, kind: str):
    """
    解析 .hcy 里的原始报文。kind: 'request' / 'response'。
    容错：文件头若有少量前缀字节，自动定位到请求行/状态行再解析；
    完全不像 HTTP 的文件则整份当 body 返回。
    """
    if not raw:
        return None
    m = (REQ_START_RE.search(raw) if kind == "request"
         else RSP_START_RE.search(raw))
    if m and 0 < m.start() < 8192:
        raw = raw[m.start():]
        m = (REQ_START_RE.match(raw) if kind == "request"
             else RSP_START_RE.match(raw))

    # 头 / 体分隔
    idx = raw.find(b"\r\n\r\n")
    sep_len = 4
    if idx < 0:
        idx = raw.find(b"\n\n")
        sep_len = 2
    if idx >= 0:
        head, body = raw[:idx], raw[idx + sep_len:]
    else:
        head, body = raw, b""

    lines = re.split(rb"\r\n|\n", head)
    start_line = lines[0].decode("utf-8", "replace").strip() if lines else ""
    headers = []
    for line in lines[1:]:
        if not line:
            continue
        if line[:1] in (b" ", b"\t") and headers:  # 折行
            k, v = headers[-1]
            headers[-1] = (k, v + " " + line.decode("utf-8", "replace").strip())
            continue
        if b":" in line:
            k, v = line.split(b":", 1)
            headers.append((k.decode("utf-8", "replace").strip(),
                            v.decode("utf-8", "replace").strip()))

    msg = {
        "start_line": start_line,
        "headers": headers,
        "body": _decode_body(body, headers),
        "raw": raw,
        "method": None, "target": None, "version": None,
        "status": None, "reason": "",
    }
    rm = REQ_START_RE.match(raw)
    sm = RSP_START_RE.match(raw)
    if kind == "request" and rm:
        msg["method"] = rm.group(1).decode()
        msg["target"] = rm.group(2).decode("utf-8", "replace")
        msg["version"] = "HTTP/" + rm.group(3).decode()
    elif kind == "response" and sm:
        msg["version"] = "HTTP/" + sm.group(1).decode()
        msg["status"] = int(sm.group(2))
        msg["reason"] = (sm.group(3) or b"").decode("utf-8", "replace").strip()
    elif not headers and not rm and not sm:
        # 不是 HTTP 报文：整份当 body
        msg["body"] = raw
        msg["start_line"] = ""
    return msg


def infer_url(req, db_url=None):
    if db_url:
        return db_url
    if not req or not req.get("target"):
        return ""
    target = req["target"]
    if target.lower().startswith(("http://", "https://")):
        return target
    host = header_get(req["headers"], "host") or ""
    if not host:
        return target
    scheme = "https" if host.endswith(":443") else "http"
    if not target.startswith("/"):
        target = "/" + target
    return f"{scheme}://{host}{target}"


# ---------------------------------------------------------------- 数据库

ALIASES = {
    "session_id": ["sessionid", "session", "uuid", "captureid", "recordid"],
    "time": ["time", "timestamp", "createdat", "createtime", "starttime",
             "date", "requesttime"],
    "app": ["app", "package", "packagename", "apppackage", "process", "uidapp"],
    "url": ["url", "requesturl", "uri", "fullurl"],
    "method": ["method", "requestmethod", "httpmethod"],
    "status": ["status", "statuscode", "code", "responsecode", "httpstatus",
               "status_code"],
    "host": ["host", "hostname", "domain"],
    "mime": ["mime", "mimetype", "contenttype", "type"],
    "size": ["size", "length", "contentlength", "totalsize"],
    "duration": ["duration", "cost", "elapsed", "responsetime", "timecost"],
}


def _norm_col(c):
    return re.sub(r"[^a-z0-9]", "", c.lower())


def _open_db(path: Path):
    """只读打开；WAL 模式只读打开失败时复制到临时目录再开。"""
    uri = f"file:{quote(str(path.resolve()))}?mode=ro"
    try:
        con = sqlite3.connect(uri, uri=True)
        con.execute("SELECT name FROM sqlite_master LIMIT 1").fetchone()
        return con, None
    except sqlite3.Error:
        pass
    tmp = tempfile.mkdtemp(prefix="hcy_db_")
    dst = Path(tmp) / path.name
    shutil.copy2(path, dst)
    for suffix in ("-wal", "-shm", "-journal"):
        side = Path(str(path) + suffix)
        if side.exists():
            shutil.copy2(side, Path(str(dst) + suffix))
    return sqlite3.connect(str(dst)), tmp


def inspect_db(path: Path):
    con, tmp = _open_db(path)
    try:
        tables = [r[0] for r in con.execute(
            "SELECT name FROM sqlite_master WHERE type='table' ORDER BY name")]
        print(f"数据库: {path}")
        for t in tables:
            cols = con.execute(f'PRAGMA table_info("{t}")').fetchall()
            try:
                n = con.execute(f'SELECT COUNT(*) FROM "{t}"').fetchone()[0]
            except sqlite3.Error:
                n = "?"
            print(f"\n表 {t}  ({n} 行)")
            for c in cols:
                print(f"  {c[1]:<24} {c[2]}")
    finally:
        con.close()
        if tmp:
            shutil.rmtree(tmp, ignore_errors=True)


def load_db_records(path: Path):
    con, tmp = _open_db(path)
    con.row_factory = sqlite3.Row
    try:
        tables = [r[0] for r in con.execute(
            "SELECT name FROM sqlite_master WHERE type='table'")]
        if not tables:
            raise SystemExit(f"{path} 里没有表，确认这是 HttpCanary 的 databases/app 文件")

        def columns(t):
            return [r[1] for r in con.execute(f'PRAGMA table_info("{t}")')]

        # 优先 HTTP_CAPTURE_RECORD；否则挑带 URL 列、行数最多的表
        table = None
        for t in tables:
            if t.upper() == "HTTP_CAPTURE_RECORD":
                table = t
                break
        if table is None:
            best = (-1, None)
            for t in tables:
                cols = {_norm_col(c) for c in columns(t)}
                if cols & {"url", "requesturl", "uri"}:
                    try:
                        n = con.execute(f'SELECT COUNT(*) FROM "{t}"').fetchone()[0]
                    except sqlite3.Error:
                        n = 0
                    if n > best[0]:
                        best = (n, t)
            table = best[1]
        if table is None:
            raise SystemExit(
                "没找到抓包记录表（期望 HTTP_CAPTURE_RECORD）。表有: "
                + ", ".join(tables) + "。先跑 --inspect 看结构。")

        cols = columns(table)
        norm_map = {_norm_col(c): c for c in cols}
        field_col = {}
        for field, names in ALIASES.items():
            for name in names:
                if _norm_col(name) in norm_map:
                    field_col[field] = norm_map[_norm_col(name)]
                    break

        records = []
        for row in con.execute(f'SELECT * FROM "{table}"'):
            raw = {k: jsonable(row[k]) for k in cols}
            rec = {"source": "db", "raw_db": raw}
            for field, col in field_col.items():
                rec[field] = row[col]
            sid = rec.get("session_id")
            if sid is not None:
                rec["session_id"] = str(sid).strip().lower()
            rec["time_dt"] = parse_time_value(rec.get("time"))
            if isinstance(rec.get("status"), str) and rec["status"].isdigit():
                rec["status"] = int(rec["status"])
            records.append(rec)
        eprint(f"[db] 表 {table}: {len(records)} 条，字段映射 {field_col}")
        return records
    finally:
        con.close()
        if tmp:
            shutil.rmtree(tmp, ignore_errors=True)


# ---------------------------------------------------------------- 缓存 .hcy

def load_cache(cache_dir: Path):
    """递归扫描 http_req_<uuid>.hcy / http_rsp_<uuid>.hcy，按 uuid 分组。"""
    groups = {}
    files = list(cache_dir.rglob("*.hcy")) if cache_dir.is_dir() else []
    if cache_dir.is_file() and cache_dir.suffix == ".hcy":
        files = [cache_dir]
    for f in files:
        name = f.name.lower()
        m = UUID_RE.search(name)
        if not m:
            continue
        uuid = m.group(0)
        if "req" in name or "request" in name:
            kind = "request"
        elif "rsp" in name or "resp" in name or "response" in name:
            kind = "response"
        else:
            continue
        try:
            data = f.read_bytes()
        except OSError as e:
            eprint(f"[cache] 读不了 {f}: {e}")
            continue
        g = groups.setdefault(uuid, {"session_id": uuid, "source": "cache"})
        g[kind] = parse_http_message(data, kind)
        g[kind + "_file"] = str(f)
        g[kind + "_mtime"] = f.stat().st_mtime
    eprint(f"[cache] {cache_dir}: {len(files)} 个 .hcy，{len(groups)} 组会话")
    return groups


def merge_records(db_records, cache_groups):
    by_id = {}
    ordered = []
    for rec in db_records or []:
        sid = rec.get("session_id")
        if sid and sid in cache_groups:
            rec.update({k: v for k, v in cache_groups.pop(sid).items()
                        if k not in ("session_id", "source")})
            rec["source"] = "db+cache"
        ordered.append(rec)
        if sid:
            by_id[sid] = rec
    for sid, g in cache_groups.items():  # 只有缓存、数据库里没有的
        rec = dict(g)
        rec.setdefault("time_dt", parse_time_value(
            g.get("request_mtime") or g.get("response_mtime")))
        ordered.append(rec)

    for rec in ordered:
        req, rsp = rec.get("request"), rec.get("response")
        if req and not rec.get("method"):
            rec["method"] = req.get("method")
        if rsp and not rec.get("status"):
            rec["status"] = rsp.get("status")
        rec["url"] = infer_url(req, rec.get("url"))
        if not rec.get("host") and rec["url"]:
            rec["host"] = urlsplit(rec["url"]).hostname
        if not rec.get("time_dt"):
            rec["time_dt"] = parse_time_value(rec.get("time"))
    ordered.sort(key=lambda r: (r.get("time_dt") is None,
                                r.get("time_dt") or datetime.min.replace(
                                    tzinfo=timezone.utc)))
    return ordered


# ---------------------------------------------------------------- 过滤 / 脱敏

def apply_filters(records, args):
    since = parse_time_value(args.since) if args.since else None
    until = parse_time_value(args.until) if args.until else None
    out = []
    for r in records:
        if args.app and args.app.lower() not in str(r.get("app") or "").lower():
            continue
        if args.url_contains and args.url_contains.lower() not in (r.get("url") or "").lower():
            continue
        if args.method and (r.get("method") or "").upper() != args.method.upper():
            continue
        if args.status and str(r.get("status") or "") != str(args.status):
            continue
        if args.session and args.session.lower() not in str(r.get("session_id") or ""):
            continue
        if since and (not r.get("time_dt") or r["time_dt"] < since):
            continue
        if until and (not r.get("time_dt") or r["time_dt"] > until):
            continue
        if args.keyword:
            hay = [r.get("url") or ""]
            for kind in ("request", "response"):
                msg = r.get(kind)
                if msg:
                    hay.append(msg["start_line"])
                    hay += [f"{k}: {v}" for k, v in msg["headers"]]
                    hay.append(decode_text(msg["body"])[0])
            if args.keyword.lower() not in "\n".join(hay).lower():
                continue
        out.append(r)
    if args.limit:
        out = out[-args.limit:] if args.latest else out[:args.limit]
    return out


def redact_record(r):
    r = dict(r)
    if r.get("url"):
        parts = urlsplit(r["url"])
        qs = [(k, "***" if k.lower() in SENSITIVE_PARAMS else v)
              for k, v in parse_qsl(parts.query, keep_blank_values=True)]
        from urllib.parse import urlencode
        r["url"] = urlunsplit(parts._replace(query=urlencode(qs)))
    for kind in ("request", "response"):
        msg = r.get(kind)
        if msg:
            msg = dict(msg)
            msg["headers"] = [(k, "***" if k.lower() in SENSITIVE_HEADERS else v)
                              for k, v in msg["headers"]]
            r[kind] = msg
    r.pop("raw_db", None)
    return r


# ---------------------------------------------------------------- 导出

def msg_to_dict(msg):
    if not msg:
        return None
    text, lossless = decode_text(msg["body"])
    d = {
        "start_line": msg["start_line"],
        "headers": [{"name": k, "value": v} for k, v in msg["headers"]],
        "body_size": len(msg["body"]),
    }
    if lossless:
        d["body"] = text
    else:
        d["body_base64"] = base64.b64encode(msg["body"]).decode()
    return d


def record_to_dict(r, include_raw_db=False):
    d = {
        "session_id": r.get("session_id"),
        "time": iso(r.get("time_dt")),
        "app": r.get("app"),
        "method": r.get("method"),
        "url": r.get("url"),
        "host": r.get("host"),
        "status": r.get("status"),
        "source": r.get("source"),
        "request": msg_to_dict(r.get("request")),
        "response": msg_to_dict(r.get("response")),
    }
    if include_raw_db and r.get("raw_db"):
        d["raw_db"] = r["raw_db"]
    return d


def export_json(records, out: Path, include_raw_db=False):
    data = [record_to_dict(r, include_raw_db) for r in records]
    out.write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")


def export_jsonl(records, out: Path, include_raw_db=False):
    with out.open("w", encoding="utf-8") as f:
        for r in records:
            f.write(json.dumps(record_to_dict(r, include_raw_db),
                               ensure_ascii=False) + "\n")


def export_csv(records, out: Path):
    with out.open("w", encoding="utf-8-sig", newline="") as f:
        w = csv.writer(f)
        w.writerow(["time", "app", "method", "status", "host", "url",
                    "session_id", "req_body_size", "rsp_body_size", "source"])
        for r in records:
            w.writerow([
                iso(r.get("time_dt")) or "", r.get("app") or "",
                r.get("method") or "", r.get("status") or "",
                r.get("host") or "", r.get("url") or "",
                r.get("session_id") or "",
                len(r["request"]["body"]) if r.get("request") else "",
                len(r["response"]["body"]) if r.get("response") else "",
                r.get("source") or "",
            ])


def _har_headers(msg):
    if not msg:
        return []
    return [{"name": k, "value": v} for k, v in msg["headers"]]


def _har_content(msg):
    if not msg:
        return {"size": 0, "mimeType": "text/plain", "text": ""}
    mime = (header_get(msg["headers"], "content-type") or "text/plain").split(";")[0]
    text, lossless = decode_text(msg["body"])
    content = {"size": len(msg["body"]), "mimeType": mime}
    if lossless:
        content["text"] = text
    else:
        content["text"] = base64.b64encode(msg["body"]).decode()
        content["encoding"] = "base64"
    return content


def export_har(records, out: Path):
    entries = []
    for r in records:
        req, rsp = r.get("request"), r.get("response")
        url = r.get("url") or ""
        query = [{"name": k, "value": v}
                 for k, v in parse_qsl(urlsplit(url).query, keep_blank_values=True)]
        request = {
            "method": (req or {}).get("method") or r.get("method") or "GET",
            "url": url,
            "httpVersion": (req or {}).get("version") or "HTTP/1.1",
            "cookies": [],
            "headers": _har_headers(req),
            "queryString": query,
            "headersSize": -1,
            "bodySize": len(req["body"]) if req else 0,
        }
        if req and req["body"]:
            mime = (header_get(req["headers"], "content-type")
                    or "application/octet-stream").split(";")[0]
            text, lossless = decode_text(req["body"])
            post = {"mimeType": mime}
            if lossless:
                post["text"] = text
                if "x-www-form-urlencoded" in mime:
                    post["params"] = [{"name": k, "value": v} for k, v in
                                       parse_qsl(text, keep_blank_values=True)]
            else:
                post["text"] = base64.b64encode(req["body"]).decode()
                post["encoding"] = "base64"
            request["postData"] = post
        response = {
            "status": (rsp or {}).get("status") or r.get("status") or 0,
            "statusText": (rsp or {}).get("reason") or "",
            "httpVersion": (rsp or {}).get("version") or "HTTP/1.1",
            "cookies": [],
            "headers": _har_headers(rsp),
            "content": _har_content(rsp),
            "redirectURL": header_get(rsp["headers"], "location") if rsp else "",
            "headersSize": -1,
            "bodySize": len(rsp["body"]) if rsp else 0,
        }
        duration = r.get("duration")
        entries.append({
            "startedDateTime": iso(r.get("time_dt"))
                               or datetime.now().astimezone().isoformat(),
            "time": float(duration) if isinstance(duration, (int, float)) else 0,
            "request": request,
            "response": response,
            "cache": {},
            "timings": {"send": 0, "wait": 0, "receive": 0},
            "_sessionId": r.get("session_id"),
            "_app": r.get("app"),
        })
    har = {"log": {"version": "1.2",
                   "creator": {"name": "httpcanary-export", "version": "1.0"},
                   "entries": entries}}
    out.write_text(json.dumps(har, ensure_ascii=False, indent=2), encoding="utf-8")


def export_txt(records, out: Path):
    with out.open("w", encoding="utf-8") as f:
        for i, r in enumerate(records, 1):
            f.write("=" * 80 + "\n")
            f.write(f"#{i}  {iso(r.get('time_dt')) or ''}  "
                    f"app={r.get('app') or '-'}  session={r.get('session_id') or '-'}\n")
            f.write(f"{r.get('method') or ''} {r.get('url') or ''}  "
                    f"-> {r.get('status') or ''}\n")
            for kind, title in (("request", "REQUEST"), ("response", "RESPONSE")):
                msg = r.get(kind)
                if not msg:
                    continue
                f.write(f"\n----- {title} -----\n")
                f.write(msg["start_line"] + "\n")
                for k, v in msg["headers"]:
                    f.write(f"{k}: {v}\n")
                f.write("\n")
                text, lossless = decode_text(msg["body"])
                f.write(text if lossless else
                        f"[binary {len(msg['body'])} bytes, base64]\n"
                        + base64.b64encode(msg["body"]).decode())
                f.write("\n")
            f.write("\n")


def _shq(s):
    return "'" + str(s).replace("'", "'\\''") + "'"


def export_curl(records, out: Path):
    lines = ["#!/bin/sh", "# 由 httpcanary-export 生成，含真实请求头，注意保管", ""]
    for r in records:
        req = r.get("request")
        method = (req or {}).get("method") or r.get("method") or "GET"
        lines.append(f"# {iso(r.get('time_dt')) or ''} {r.get('app') or ''} "
                     f"status={r.get('status') or ''}")
        parts = [f"curl -X {method} {_shq(r.get('url') or '')}"]
        if req:
            for k, v in req["headers"]:
                if k.lower() in ("host", "content-length", "connection",
                                 "accept-encoding"):
                    continue
                parts.append(f"  -H {_shq(f'{k}: {v}')}")
            if req["body"]:
                text, lossless = decode_text(req["body"])
                if lossless:
                    parts.append(f"  --data-raw {_shq(text)}")
                else:
                    lines.append("# 请求体为二进制，未生成 --data，请看 json/har 导出")
        lines.append(" \\\n".join(parts))
        lines.append("")
    out.write_text("\n".join(lines), encoding="utf-8")


# ---------------------------------------------------------------- adb 拉取

def _adb(args, serial=None, capture=True):
    cmd = ["adb"] + (["-s", serial] if serial else []) + args
    return subprocess.run(cmd, capture_output=capture)


def adb_pull_all(dest: Path, package=None, serial=None):
    """通过 adb 把 cache（外部存储，无需 root）和数据库（需 root/run-as）拉到 dest。"""
    if not shutil.which("adb"):
        raise SystemExit("找不到 adb。装 Android platform-tools 并把 adb 加进 PATH，"
                         "或手动把文件拷出来后用 --db / --cache-dir。")
    r = _adb(["devices"], serial)
    devices = [ln.split()[0] for ln in r.stdout.decode(errors="ignore").splitlines()[1:]
               if ln.strip().endswith("device")]
    if not devices:
        raise SystemExit("adb 没连上设备：检查 USB 调试 / 无线调试，`adb devices` 应能看到 device。")
    if not serial and len(devices) > 1:
        raise SystemExit(f"连了多台设备 {devices}，用 --adb-serial 指定一台。")

    packages = [package] if package else PACKAGES
    dest.mkdir(parents=True, exist_ok=True)
    db_path = cache_dir = None

    for pkg in packages:
        # 1) 外部 cache：不需要 root
        remote_cache = f"/sdcard/Android/data/{pkg}/cache"
        local_cache = dest / f"cache_{pkg}"
        r = _adb(["pull", remote_cache, str(local_cache)], serial)
        pulled = local_cache / "cache" if (local_cache / "cache").is_dir() else local_cache
        if r.returncode == 0 and any(pulled.rglob("*.hcy")):
            cache_dir = pulled
            eprint(f"[adb] cache 已拉取: {remote_cache} -> {pulled}")
            chosen = pkg
            break
        eprint(f"[adb] {remote_cache} 拉取失败或没有 .hcy，换下一个包名试")
    else:
        chosen = packages[0]
        eprint("[adb] 警告: 外部 cache 没拉到（可能被清过/包名不对），继续尝试数据库")

    # 2) 数据库：依次试 run-as、exec-out su、su cp 到 Download 再 pull
    db_local = dest / "app.db"
    attempts = [
        ["exec-out", "run-as", chosen, "cat", "databases/app"],
        ["exec-out", "su", "-c", f"cat /data/data/{chosen}/databases/app"],
        ["exec-out", "su", "0", "cat", f"/data/data/{chosen}/databases/app"],
    ]
    for cmd in attempts:
        r = _adb(cmd, serial)
        if r.stdout.startswith(b"SQLite format 3"):
            db_local.write_bytes(r.stdout)
            db_path = db_local
            eprint(f"[adb] 数据库已拉取（{' '.join(cmd[:3])}...）-> {db_local}")
            break
    if db_path is None:
        remote_tmp = "/sdcard/Download/httpcanary_app_export.db"
        for su_cmd in (f"su -c 'cp /data/data/{chosen}/databases/app {remote_tmp} "
                       f"&& chmod 644 {remote_tmp}'",
                       f"su 0 cp /data/data/{chosen}/databases/app {remote_tmp}"):
            _adb(["shell", su_cmd], serial)
            r = _adb(["pull", remote_tmp, str(db_local)], serial)
            if (r.returncode == 0 and db_local.exists()
                    and db_local.read_bytes()[:15] == b"SQLite format 3"):
                db_path = db_local
                eprint(f"[adb] 数据库已拉取（su cp）-> {db_local}")
                _adb(["shell", "rm", "-f", remote_tmp], serial)
                break
    if db_path is None:
        eprint("[adb] 警告: 数据库没拉到。无 root 时 /data/data 下的数据库拿不到，"
               "这是 Android 沙箱限制；只靠 cache 仍可导出完整报文（缺来源 App）。"
               "有 root 请确认已给 shell / Magisk 授权。")
    return db_path, cache_dir


# ---------------------------------------------------------------- main

def main(argv=None):
    p = argparse.ArgumentParser(
        description="批量导出 HttpCanary 历史抓包记录",
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog="""示例:
  # 一键从手机拉取并导出 HAR（cache 无需 root，数据库需 root）
  python3 httpcanary_export.py --adb -o history.har

  # 已手动拷出文件
  python3 httpcanary_export.py --db app --cache-dir cache -o history.har

  # 只导出某 App、含关键词、最近 200 条，并脱敏
  python3 httpcanary_export.py --adb --app com.example --keyword login \\
      --limit 200 --latest --redact -o out.json

  # 看数据库结构（适配新版本时用）
  python3 httpcanary_export.py --db app --inspect
""")
    p.add_argument("--db", help="databases/app 文件路径")
    p.add_argument("--cache-dir", help="含 http_req_*.hcy 的 cache 目录")
    p.add_argument("--adb", action="store_true", help="通过 adb 从手机拉取")
    p.add_argument("--adb-serial", help="adb 设备序列号（多台设备时）")
    p.add_argument("--package", help="HttpCanary 包名，默认自动试普通版/高级版")
    p.add_argument("--pull-dir", default="httpcanary_pull",
                   help="--adb 拉取文件的存放目录（默认 ./httpcanary_pull）")
    p.add_argument("--inspect", action="store_true", help="只打印数据库表结构")
    p.add_argument("-o", "--output", default="httpcanary_history.har",
                   help="输出文件，格式由扩展名决定: .har/.json/.jsonl/.csv/.txt/.sh(curl)")
    p.add_argument("--format", choices=["har", "json", "jsonl", "csv", "txt", "curl"],
                   help="强制指定格式（覆盖扩展名）")
    p.add_argument("--app", help="按来源 App 包名过滤（包含匹配）")
    p.add_argument("--url-contains", help="按 URL 包含字符串过滤")
    p.add_argument("--method", help="按请求方法过滤，如 POST")
    p.add_argument("--status", help="按响应状态码过滤，如 200")
    p.add_argument("--session", help="按 session UUID 过滤（包含匹配）")
    p.add_argument("--keyword", help="在 URL/头/body 全文搜索")
    p.add_argument("--since", help="起始时间，如 '2026-12-01 00:00:00' 或时间戳")
    p.add_argument("--until", help="结束时间")
    p.add_argument("--limit", type=int, help="最多导出 N 条")
    p.add_argument("--latest", action="store_true",
                   help="与 --limit 配合：取最近 N 条而非最早 N 条")
    p.add_argument("--redact", action="store_true",
                   help="脱敏 Authorization/Cookie/token 等（分享前建议开）")
    p.add_argument("--include-raw-db", action="store_true",
                   help="json/jsonl 导出时附带数据库原始行")
    args = p.parse_args(argv)

    db_path = Path(args.db) if args.db else None
    cache_dir = Path(args.cache_dir) if args.cache_dir else None

    if args.adb:
        pulled_db, pulled_cache = adb_pull_all(
            Path(args.pull_dir), package=args.package, serial=args.adb_serial)
        db_path = db_path or pulled_db
        cache_dir = cache_dir or pulled_cache

    if args.inspect:
        if not db_path:
            raise SystemExit("--inspect 需要 --db 或 --adb")
        inspect_db(db_path)
        return 0

    if not db_path and not cache_dir:
        p.error("至少给一个数据源：--adb，或 --db / --cache-dir")

    db_records = load_db_records(db_path) if db_path else []
    cache_groups = load_cache(cache_dir) if cache_dir else {}
    if not db_records and not cache_groups:
        raise SystemExit("没读到任何记录。检查路径；数据库可用 --inspect 看结构，"
                         "cache 目录里应有 http_req_*.hcy。")

    records = merge_records(db_records, cache_groups)
    records = apply_filters(records, args)
    if args.redact:
        records = [redact_record(r) for r in records]
    if not records:
        raise SystemExit("过滤后没有符合条件的记录，放宽过滤条件再试。")

    out = Path(args.output)
    fmt = args.format or {".har": "har", ".json": "json", ".jsonl": "jsonl",
                          ".csv": "csv", ".txt": "txt", ".sh": "curl"}.get(
                              out.suffix.lower(), "har")
    if fmt == "har":
        export_har(records, out)
    elif fmt == "json":
        export_json(records, out, args.include_raw_db)
    elif fmt == "jsonl":
        export_jsonl(records, out, args.include_raw_db)
    elif fmt == "csv":
        export_csv(records, out)
    elif fmt == "txt":
        export_txt(records, out)
    elif fmt == "curl":
        export_curl(records, out)

    with_body = sum(1 for r in records if r.get("request") or r.get("response"))
    print(f"已导出 {len(records)} 条（{with_body} 条带完整报文）-> {out.resolve()}")
    if with_body < len(records):
        print("提示: 部分记录只有数据库索引、没有 .hcy 报文（cache 可能被清理），"
              "这类记录在 HAR 里只有 URL/方法/状态码。")
    return 0


if __name__ == "__main__":
    sys.exit(main())
