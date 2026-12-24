#!/usr/bin/env python3
"""用合成的数据库 + .hcy 缓存验证导出（不依赖真机）。"""
import gzip
import json
import sqlite3
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
UUID1 = "11111111-2222-3333-4444-555555555555"
UUID2 = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"  # 只有缓存、没有数据库行


def make_sample(base: Path):
    cache = base / "cache"
    cache.mkdir(parents=True)
    (cache / f"http_req_{UUID1}.hcy").write_bytes(
        b"POST /api/login?token=secret123 HTTP/1.1\r\n"
        b"Host: example.com\r\nContent-Type: application/json\r\n"
        b"Authorization: Bearer abc\r\nContent-Length: 17\r\n\r\n"
        + b'{"user":"chen"}  ')
    body = gzip.compress('{"ok":true,"msg":"登录成功"}'.encode())
    (cache / f"http_rsp_{UUID1}.hcy").write_bytes(
        b"HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\n"
        b"Content-Encoding: gzip\r\nSet-Cookie: sid=xyz\r\n\r\n" + body)
    (cache / f"http_req_{UUID2}.hcy").write_bytes(
        b"GET https://cdn.example.com/a.png HTTP/1.1\r\nHost: cdn.example.com\r\n\r\n")
    (cache / f"http_rsp_{UUID2}.hcy").write_bytes(
        b"HTTP/1.1 404 Not Found\r\nContent-Type: text/plain\r\n\r\nnope")

    db = base / "app"
    con = sqlite3.connect(db)
    con.execute("CREATE TABLE CAPTURE_SESSION (ID TEXT, TIME INTEGER)")
    con.execute(
        "CREATE TABLE HTTP_CAPTURE_RECORD "
        "(SESSION_ID TEXT, TIME INTEGER, APP TEXT, URL TEXT, METHOD TEXT, STATUS INTEGER)")
    con.execute("INSERT INTO CAPTURE_SESSION VALUES (?, ?)", (UUID1, 1766000000000))
    con.execute(
        "INSERT INTO HTTP_CAPTURE_RECORD VALUES (?,?,?,?,?,?)",
        (UUID1, 1766000000000, "com.example.app",
         "https://example.com/api/login?token=secret123", "POST", 200))
    con.commit()
    con.close()
    return db, cache


def run(*args):
    return subprocess.run(
        [sys.executable, str(ROOT / "httpcanary_export.py"), *args],
        capture_output=True, text=True)


class ExportTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.base = Path(self.tmp.name)
        self.db, self.cache = make_sample(self.base)

    def tearDown(self):
        self.tmp.cleanup()

    def test_har_merge_and_gzip(self):
        out = self.base / "out.har"
        r = run("--db", str(self.db), "--cache-dir", str(self.cache), "-o", str(out))
        self.assertEqual(r.returncode, 0, r.stderr)
        har = json.loads(out.read_text(encoding="utf-8"))
        entries = har["log"]["entries"]
        self.assertEqual(len(entries), 2)  # db+cache 合并 1 条 + 纯 cache 1 条
        e = [x for x in entries if x["_sessionId"] == UUID1][0]
        self.assertEqual(e["_app"], "com.example.app")
        self.assertEqual(e["request"]["method"], "POST")
        self.assertIn("chen", e["request"]["postData"]["text"])
        self.assertEqual(e["response"]["status"], 200)
        self.assertIn("登录成功", e["response"]["content"]["text"])  # gzip 已解

    def test_filter_and_redact(self):
        out = self.base / "out.json"
        r = run("--db", str(self.db), "--cache-dir", str(self.cache),
                "--app", "com.example", "--redact", "-o", str(out))
        self.assertEqual(r.returncode, 0, r.stderr)
        data = json.loads(out.read_text(encoding="utf-8"))
        self.assertEqual(len(data), 1)
        self.assertNotIn("secret123", data[0]["url"])
        headers = {h["name"]: h["value"] for h in data[0]["request"]["headers"]}
        self.assertEqual(headers["Authorization"], "***")

    def test_csv_and_curl_and_inspect(self):
        out = self.base / "out.csv"
        r = run("--cache-dir", str(self.cache), "--status", "404", "-o", str(out))
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn("cdn.example.com", out.read_text(encoding="utf-8-sig"))

        out = self.base / "out.sh"
        r = run("--db", str(self.db), "--cache-dir", str(self.cache),
                "--keyword", "login", "-o", str(out))
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn("curl -X POST", out.read_text(encoding="utf-8"))

        r = run("--db", str(self.db), "--inspect")
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn("HTTP_CAPTURE_RECORD", r.stdout)


if __name__ == "__main__":
    unittest.main(verbosity=2)
