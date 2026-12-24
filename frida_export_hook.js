/*
 * HttpCanary 历史导出 Hook（Frida 版）
 *
 * 思路：不去猜 HttpCanary 历史记录页的混淆类名，而是在它自己的进程里
 *   1. Hook Activity.onResume，给每个页面右下角注入一个「导出历史」悬浮按钮；
 *   2. 点击后以 HttpCanary 自身的身份读 databases/app + cache/*.hcy
 *      （同进程天然有权限，无需另外拿 root 读 /data/data）；
 *   3. 合并后导出 HAR + JSON 到 Download/HttpCanaryExport/（写不了则退到
 *      Android/data/com.guoshi.httpcanary/files/HttpCanaryExport/）。
 *
 * 用法（手机需 root + frida-server，或用 Frida Gadget 重打包）：
 *   frida -U -f com.guoshi.httpcanary -l frida_export_hook.js
 *   # 高级版包名换成 com.guoshi.httpcanary.premium
 * 也可以在 frida REPL 里手动触发：  rpc.exports.exportall()
 *   （脚本里已挂到 globalThis.exportAll，REPL 中直接 exportAll() 亦可）
 */

'use strict';

var BUTTON_TAG = 'hcy_export_btn';
var listenerClass = null;

function log(msg) { console.log('[hcy-export] ' + msg); }

/* ---------------------------------------------------------- 字节/文本 */

function bytesToLatin1(javaBytes) {
  var StringCls = Java.use('java.lang.String');
  return StringCls.$new(javaBytes, 'ISO-8859-1').toString();
}

function latin1ToJavaBytes(s) {
  var StringCls = Java.use('java.lang.String');
  return StringCls.$new(s).getBytes('ISO-8859-1');
}

function latin1ToUtf8(s) {
  try { return decodeURIComponent(escape(s)); } catch (e) { return null; }
}

function base64OfLatin1(s) {
  var chars = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';
  var out = '';
  for (var i = 0; i < s.length; i += 3) {
    var a = s.charCodeAt(i) & 0xff;
    var b = i + 1 < s.length ? s.charCodeAt(i + 1) & 0xff : 0;
    var c = i + 2 < s.length ? s.charCodeAt(i + 2) & 0xff : 0;
    out += chars[a >> 2] + chars[((a & 3) << 4) | (b >> 4)];
    out += i + 1 < s.length ? chars[((b & 15) << 2) | (c >> 6)] : '=';
    out += i + 2 < s.length ? chars[c & 63] : '=';
  }
  return out;
}

function readAllLatin1(inputStream) {
  var ByteArrayOutputStream = Java.use('java.io.ByteArrayOutputStream');
  var baos = ByteArrayOutputStream.$new();
  var buf = Java.array('byte', new Array(8192).fill(0));
  var n;
  while ((n = inputStream.read(buf)) !== -1) baos.write(buf, 0, n);
  inputStream.close();
  return bytesToLatin1(baos.toByteArray());
}

function readFileLatin1(file) {
  var FileInputStream = Java.use('java.io.FileInputStream');
  return readAllLatin1(FileInputStream.$new(file));
}

function gunzipLatin1(s) {
  var ByteArrayInputStream = Java.use('java.io.ByteArrayInputStream');
  var GZIPInputStream = Java.use('java.util.zip.GZIPInputStream');
  var gis = GZIPInputStream.$new(ByteArrayInputStream.$new(latin1ToJavaBytes(s)));
  return readAllLatin1(gis);
}

/* ---------------------------------------------------------- 报文解析 */

function headerGet(headers, name) {
  name = name.toLowerCase();
  for (var i = 0; i < headers.length; i++)
    if (headers[i].name.toLowerCase() === name) return headers[i].value;
  return null;
}

function dechunk(s) {
  var out = '', pos = 0;
  while (pos < s.length) {
    var nl = s.indexOf('\r\n', pos), sep = 2;
    if (nl < 0) { nl = s.indexOf('\n', pos); sep = 1; }
    if (nl < 0) break;
    var size = parseInt(s.substring(pos, nl).split(';')[0].trim(), 16);
    if (isNaN(size)) return s;
    if (size === 0) break;
    out += s.substr(nl + sep, size);
    pos = nl + sep + size + sep;
  }
  return out;
}

function parseMessage(raw, kind) {
  if (!raw) return null;
  var startRe = kind === 'request'
    ? /^(GET|POST|PUT|DELETE|HEAD|OPTIONS|PATCH|TRACE|CONNECT)\s+(\S+)\s+HTTP\/([\d.]+)/m
    : /^HTTP\/([\d.]+)\s+(\d{3})(?:\s+([^\r\n]*))?/m;
  var m = raw.match(startRe);
  if (m && m.index > 0 && m.index < 8192) raw = raw.substring(m.index);

  var idx = raw.indexOf('\r\n\r\n'), sepLen = 4;
  if (idx < 0) { idx = raw.indexOf('\n\n'); sepLen = 2; }
  var head = idx >= 0 ? raw.substring(0, idx) : raw;
  var body = idx >= 0 ? raw.substring(idx + sepLen) : '';

  var lines = head.split(/\r\n|\n/);
  var headers = [];
  for (var i = 1; i < lines.length; i++) {
    var c = lines[i].indexOf(':');
    if (c > 0) headers.push({
      name: lines[i].substring(0, c).trim(),
      value: lines[i].substring(c + 1).trim()
    });
  }
  if ((headerGet(headers, 'transfer-encoding') || '').toLowerCase().indexOf('chunked') >= 0)
    body = dechunk(body);
  if ((headerGet(headers, 'content-encoding') || '').toLowerCase().indexOf('gzip') >= 0) {
    try { body = gunzipLatin1(body); } catch (e) { /* 保留原始字节 */ }
  }

  var msg = { startLine: lines[0] || '', headers: headers, bodyLatin1: body,
              method: null, target: null, version: null, status: null, reason: '' };
  var rm = raw.match(/^(GET|POST|PUT|DELETE|HEAD|OPTIONS|PATCH|TRACE|CONNECT)\s+(\S+)\s+HTTP\/([\d.]+)/);
  var sm = raw.match(/^HTTP\/([\d.]+)\s+(\d{3})(?:\s+([^\r\n]*))?/);
  if (kind === 'request' && rm) {
    msg.method = rm[1]; msg.target = rm[2]; msg.version = 'HTTP/' + rm[3];
  } else if (kind === 'response' && sm) {
    msg.version = 'HTTP/' + sm[1]; msg.status = parseInt(sm[2], 10);
    msg.reason = sm[3] || '';
  }
  return msg;
}

function bodyTextOrB64(msg) {
  if (!msg || !msg.bodyLatin1) return { text: '', size: 0 };
  var utf8 = latin1ToUtf8(msg.bodyLatin1);
  if (utf8 !== null) return { text: utf8, size: msg.bodyLatin1.length };
  return { text: base64OfLatin1(msg.bodyLatin1), encoding: 'base64',
           size: msg.bodyLatin1.length };
}

/* ---------------------------------------------------------- 数据读取 */

function getContext() {
  var ActivityThread = Java.use('android.app.ActivityThread');
  return ActivityThread.currentApplication().getApplicationContext();
}

function readDbRecords(context) {
  var records = [];
  var dbFile = context.getDatabasePath('app');
  if (!dbFile.exists()) { log('数据库不存在: ' + dbFile.getAbsolutePath()); return records; }
  var SQLiteDatabase = Java.use('android.database.sqlite.SQLiteDatabase');
  var db = SQLiteDatabase.openDatabase(
    dbFile.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY.value);
  try {
    var table = null;
    var cur = db.rawQuery(
      "SELECT name FROM sqlite_master WHERE type='table'", null);
    while (cur.moveToNext()) {
      if (cur.getString(0).toUpperCase() === 'HTTP_CAPTURE_RECORD')
        table = cur.getString(0);
    }
    cur.close();
    if (!table) { log('没找到 HTTP_CAPTURE_RECORD 表，只导出 cache'); return records; }

    cur = db.rawQuery('SELECT * FROM "' + table + '"', null);
    var cols = [];
    for (var i = 0; i < cur.getColumnCount(); i++) cols.push(cur.getColumnName(i));
    log('表 ' + table + ' 列: ' + cols.join(', '));
    while (cur.moveToNext()) {
      var row = {};
      for (var j = 0; j < cols.length; j++) {
        var type = cur.getType(j); // 0 null 1 int 2 float 3 string 4 blob
        if (type === 0) row[cols[j]] = null;
        else if (type === 1) row[cols[j]] = Number(cur.getLong(j).toString());
        else if (type === 2) row[cols[j]] = cur.getDouble(j);
        else if (type === 4) row[cols[j]] = '[blob ' + cur.getBlob(j).length + 'B]';
        else row[cols[j]] = cur.getString(j);
      }
      records.push(row);
    }
    cur.close();
  } finally { db.close(); }
  log('数据库记录 ' + records.length + ' 条');
  return records;
}

function listHcyFiles(dir, out) {
  if (!dir || !dir.exists()) return out;
  var files = dir.listFiles();
  if (!files) return out;
  for (var i = 0; i < files.length; i++) {
    var f = files[i];
    if (f.isDirectory()) listHcyFiles(f, out);
    else if (f.getName().toLowerCase().endsWith('.hcy')) out.push(f);
  }
  return out;
}

function readCacheGroups(context) {
  var groups = {};
  var dirs = [context.getExternalCacheDir(), context.getCacheDir()];
  var uuidRe = /[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/;
  dirs.forEach(function (dir) {
    listHcyFiles(dir, []).forEach(function (f) {
      var name = f.getName().toLowerCase();
      var m = name.match(uuidRe);
      if (!m) return;
      var kind = name.indexOf('req') >= 0 ? 'request'
               : (name.indexOf('rsp') >= 0 || name.indexOf('resp') >= 0)
                 ? 'response' : null;
      if (!kind) return;
      try {
        var g = groups[m[0]] || (groups[m[0]] = { sessionId: m[0] });
        g[kind] = parseMessage(readFileLatin1(f), kind);
        g.mtime = Number(f.lastModified().toString());
      } catch (e) { log('读缓存失败 ' + f.getName() + ': ' + e); }
    });
  });
  log('缓存会话 ' + Object.keys(groups).length + ' 组');
  return groups;
}

function pick(row, names) {
  var keys = Object.keys(row);
  for (var i = 0; i < names.length; i++)
    for (var j = 0; j < keys.length; j++)
      if (keys[j].replace(/[^a-z0-9]/gi, '').toLowerCase() === names[i])
        return row[keys[j]];
  return null;
}

function toIsoTime(v) {
  if (v === null || v === undefined || v === '') return null;
  var ts = Number(v);
  if (isNaN(ts)) return null;
  while (ts > 1e11) ts /= 1000;
  if (ts <= 0) return null;
  return new Date(ts * 1000).toISOString();
}

function inferUrl(req, dbUrl) {
  if (dbUrl) return String(dbUrl);
  if (!req || !req.target) return '';
  if (/^https?:\/\//i.test(req.target)) return req.target;
  var host = headerGet(req.headers, 'host') || '';
  if (!host) return req.target;
  return (host.endsWith(':443') ? 'https://' : 'http://') + host +
         (req.target.charAt(0) === '/' ? req.target : '/' + req.target);
}

function collectRecords(context) {
  var groups = readCacheGroups(context);
  var records = [];
  readDbRecords(context).forEach(function (row) {
    var sid = pick(row, ['sessionid', 'uuid', 'captureid']);
    sid = sid ? String(sid).toLowerCase() : null;
    var rec = {
      sessionId: sid,
      time: toIsoTime(pick(row, ['time', 'timestamp', 'createdat', 'starttime'])),
      app: pick(row, ['app', 'package', 'packagename']),
      url: pick(row, ['url', 'requesturl', 'uri']),
      method: pick(row, ['method', 'requestmethod']),
      status: pick(row, ['status', 'statuscode', 'code', 'responsecode']),
      rawDb: row
    };
    if (sid && groups[sid]) {
      rec.request = groups[sid].request;
      rec.response = groups[sid].response;
      delete groups[sid];
    }
    records.push(rec);
  });
  Object.keys(groups).forEach(function (sid) {
    var g = groups[sid];
    records.push({ sessionId: sid, time: toIsoTime(g.mtime), app: null,
                   url: null, method: null, status: null,
                   request: g.request, response: g.response });
  });
  records.forEach(function (r) {
    if (r.request && !r.method) r.method = r.request.method;
    if (r.response && !r.status) r.status = r.response.status;
    r.url = inferUrl(r.request, r.url);
  });
  records.sort(function (a, b) {
    return String(a.time || '').localeCompare(String(b.time || ''));
  });
  return records;
}

/* ---------------------------------------------------------- 导出 */

function toHar(records) {
  var entries = records.map(function (r) {
    var req = r.request, rsp = r.response;
    var query = [];
    var qIdx = (r.url || '').indexOf('?');
    if (qIdx >= 0) r.url.substring(qIdx + 1).split('&').forEach(function (kv) {
      var eq = kv.indexOf('=');
      query.push(eq >= 0
        ? { name: decodeURIComponent(kv.substring(0, eq)),
            value: decodeURIComponent(kv.substring(eq + 1)) }
        : { name: decodeURIComponent(kv), value: '' });
    });
    var request = {
      method: (req && req.method) || r.method || 'GET',
      url: r.url || '',
      httpVersion: (req && req.version) || 'HTTP/1.1',
      cookies: [], headers: req ? req.headers : [], queryString: query,
      headersSize: -1, bodySize: req ? req.bodyLatin1.length : 0
    };
    if (req && req.bodyLatin1) {
      var b = bodyTextOrB64(req);
      request.postData = {
        mimeType: (headerGet(req.headers, 'content-type') ||
                   'application/octet-stream').split(';')[0],
        text: b.text
      };
      if (b.encoding) request.postData.encoding = b.encoding;
    }
    var content = rsp ? bodyTextOrB64(rsp) : { text: '', size: 0 };
    content.mimeType = rsp
      ? (headerGet(rsp.headers, 'content-type') || 'text/plain').split(';')[0]
      : 'text/plain';
    return {
      startedDateTime: r.time || new Date().toISOString(),
      time: 0, request: request,
      response: {
        status: (rsp && rsp.status) || r.status || 0,
        statusText: (rsp && rsp.reason) || '',
        httpVersion: (rsp && rsp.version) || 'HTTP/1.1',
        cookies: [], headers: rsp ? rsp.headers : [], content: content,
        redirectURL: rsp ? (headerGet(rsp.headers, 'location') || '') : '',
        headersSize: -1, bodySize: rsp ? rsp.bodyLatin1.length : 0
      },
      cache: {}, timings: { send: 0, wait: 0, receive: 0 },
      _sessionId: r.sessionId, _app: r.app
    };
  });
  return { log: { version: '1.2',
                  creator: { name: 'httpcanary-export-hook', version: '1.0' },
                  entries: entries } };
}

function toJsonRecords(records) {
  return records.map(function (r) {
    function msg(m) {
      if (!m) return null;
      var b = bodyTextOrB64(m);
      var d = { startLine: m.startLine, headers: m.headers, bodySize: b.size };
      if (b.encoding) d.bodyBase64 = b.text; else d.body = b.text;
      return d;
    }
    return { sessionId: r.sessionId, time: r.time, app: r.app,
             method: r.method, url: r.url, status: r.status,
             request: msg(r.request), response: msg(r.response),
             rawDb: r.rawDb || null };
  });
}

function writeTextFile(dir, name, text) {
  var File = Java.use('java.io.File');
  var FileOutputStream = Java.use('java.io.FileOutputStream');
  var StringCls = Java.use('java.lang.String');
  if (!dir.exists()) dir.mkdirs();
  var file = File.$new(dir, name);
  var fos = FileOutputStream.$new(file);
  fos.write(StringCls.$new(text).getBytes('UTF-8'));
  fos.close();
  return file.getAbsolutePath();
}

function exportAll(showToast) {
  var result = null;
  Java.perform(function () {
    var context = getContext();
    var pkg = context.getPackageName();
    if (pkg.indexOf('com.guoshi.httpcanary') !== 0)
      log('警告: 当前包名是 ' + pkg + '，不是 HttpCanary，继续尝试');
    var records = collectRecords(context);
    var stamp = new Date().toISOString().replace(/[:.]/g, '-').substring(0, 19);
    var harName = 'httpcanary_' + stamp + '.har';
    var jsonName = 'httpcanary_' + stamp + '.json';
    var harText = JSON.stringify(toHar(records), null, 2);
    var jsonText = JSON.stringify(toJsonRecords(records), null, 2);

    var Environment = Java.use('android.os.Environment');
    var File = Java.use('java.io.File');
    var candidates = [
      File.$new(Environment.getExternalStoragePublicDirectory(
        Environment.DIRECTORY_DOWNLOADS.value), 'HttpCanaryExport'),
      File.$new(context.getExternalFilesDir(null), 'HttpCanaryExport')
    ];
    var written = null, lastErr = null;
    for (var i = 0; i < candidates.length && !written; i++) {
      try {
        written = writeTextFile(candidates[i], harName, harText);
        writeTextFile(candidates[i], jsonName, jsonText);
      } catch (e) { lastErr = e; }
    }
    if (!written) throw new Error('写文件失败: ' + lastErr);
    result = { count: records.length, har: written };
    log('已导出 ' + records.length + ' 条 -> ' + written);
    if (showToast) {
      var Toast = Java.use('android.widget.Toast');
      Toast.makeText(context,
        '已导出 ' + records.length + ' 条\n' + written,
        Toast.LENGTH_LONG.value).show();
    }
  });
  return result;
}

/* ---------------------------------------------------------- 注入按钮 */

function ensureListenerClass() {
  if (listenerClass) return listenerClass;
  try {
    listenerClass = Java.registerClass({
      name: 'com.hcyexport.ExportClickListener',
      implements: [Java.use('android.view.View$OnClickListener')],
      methods: {
        onClick: function (view) {
          try { exportAll(true); }
          catch (e) {
            log('导出失败: ' + e);
            var Toast = Java.use('android.widget.Toast');
            Toast.makeText(view.getContext(), '导出失败: ' + e,
                           Toast.LENGTH_LONG.value).show();
          }
        }
      }
    });
  } catch (e) {
    // 脚本重载时类已注册，直接取用
    listenerClass = Java.use('com.hcyexport.ExportClickListener');
  }
  return listenerClass;
}

function injectButton(activity) {
  var decor = activity.getWindow().getDecorView();
  if (decor.findViewWithTag(BUTTON_TAG)) return;
  var Button = Java.use('android.widget.Button');
  var FrameLayout = Java.use('android.widget.FrameLayout');
  var btn = Button.$new(activity);
  btn.setTag(BUTTON_TAG);
  btn.setText('导出历史');
  btn.setAlpha(0.85);
  // -2 = WRAP_CONTENT；Gravity.BOTTOM=80, Gravity.END=8388613（写死避免继承字段反射问题）
  var lp = FrameLayout.LayoutParams.$new(-2, -2, 80 | 8388613);
  lp.setMargins(0, 0, 32, 160);
  btn.setLayoutParams(lp);
  btn.setOnClickListener(ensureListenerClass().$new());
  decor.addView(btn);
  log('已注入导出按钮: ' + activity.getClass().getName());
}

Java.perform(function () {
  var Activity = Java.use('android.app.Activity');
  Activity.onResume.implementation = function () {
    this.onResume();
    try { injectButton(this); } catch (e) { log('注入按钮失败: ' + e); }
  };
  log('Hook 已安装，打开任意页面右下角会出现「导出历史」按钮');
});

globalThis.exportAll = function () { return exportAll(true); };
rpc.exports = {
  exportall: function () { return exportAll(false); }
};
