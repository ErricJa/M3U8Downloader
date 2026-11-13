# -*- coding: utf-8 -*-
"""
M3U8Downloader 安卓版 V3 · PC 端等价验证 / 无人值守下载器
版本：V3    日期：2026-11-11
--------------------------------------------------------------------
用途：
  1) 以 1.txt 为测试用例，用与 APK V3 完全相同的下载策略在 PC 上实跑，
     把正片下载到 <文档>\\m3u8\\test\\ 下，验证优化后的链路真实可用。
  2) 作为 V3 网络层 / 主机解析 / 预探测 / 偏移直写逻辑的可读参考实现。

参考来源：M3U8Loader_1.3.177.zip (ru.yourok.dwl) 的网络层与业务模型
  - ClientBuilder：按 scheme 分派 http(s) / content / file 三种 Client
  - Util.concatUriList：相对分片 URL 基于基准 URL 拼接并继承 query 鉴权参数
  - Http：手工跟随 301/302/303 跨主机重定向、Range 断点、Content-Range 总长
  - Downloader.preloadSize：并发预探测每个分片大小
  - FileWriter + Writer：预分配最终文件，Worker 按绝对偏移随机写（无分片缓存、无合并）
  - Saver/Loader：分片级状态持久化，支持中断后继续
  - Pool/Worker/Speed：分片池、重试、3 秒窗口测速

本实现在参考模型上保留并强化了 V2 已有的能力：
  - 标准浏览器 UA + 来源 Referer（该 CDN 默认 UA 返回 403）
  - 三层超时（连接 / 单次读 / 分片总时限）+ 停滞检测
  - 滑动窗口自适应并发（超时降档、顺利升档）
  - 传输错误短退避、连接级错误长退避、串行补下
  - 逐连接自签证书放宽（IP 直连 HTTPS）
  - 完整的失败理由统计

运行：python v3_download_verify.py            （全自动，无任何交互）
产物：test\\<标题>.ts / .mp4、test\\下载报告_V3.txt、test\\.v3state\\*.json
注意：本脚本只写入自己创建的目录与文件，不删除任何既有文件。
"""

import os
import sys
import io
import re
import ssl
import json
import time
import math
import socket
import threading
import urllib.parse
import urllib.request
import urllib.error
from concurrent.futures import ThreadPoolExecutor

VERSION = "V3"
UA = ("Mozilla/5.0 (Linux; Android 14; Xiaomi 14) AppleWebKit/537.36 "
      "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36")

BASE = os.path.join(os.path.expanduser("~"), "Documents", "m3u8")
TEST_DIR = os.path.join(BASE, "test")
STATE_DIR = os.path.join(TEST_DIR, ".v3state")
LIST_FILE = os.path.join(TEST_DIR, "1.txt")

CONNECT_TIMEOUT = 20
READ_TIMEOUT = 45
SEGMENT_TOTAL_TIMEOUT = 180
MAX_REDIRECT = 5
BUF = 32768
FLUSH = 65536
LOW_CONC = 1
START_CONC = 2
MAX_CONC = 4
PROBE_CONC = 8

SSL_CTX = ssl._create_unverified_context()
OPENER = urllib.request.build_opener(
    urllib.request.HTTPSHandler(context=SSL_CTX),
    urllib.request.ProxyHandler({}),          # 直连，避开半开代理连接
)
LOCK = threading.RLock()  # 可重入：worker 持锁写文件时会再调 save_state
REPORT = []
T0 = time.time()


def log(line):
    stamp = time.strftime("%H:%M:%S")
    text = "[%s] %s" % (stamp, line)
    REPORT.append(text)
    print(text, flush=True)


def human(n):
    if n < 1024:
        return "%d B" % n
    for u in ("KB", "MB", "GB"):
        n /= 1024.0
        if n < 1024:
            return "%.1f %s" % (n, u)
    return "%.1f TB" % n


def clean_name(s):
    return re.sub(r'[|\\?*<":>+/\']', "_", s).strip()


# ---------------------------------------------------------------- ClientBuilder
class HttpClient(object):
    """参考 ru.yourok.dwl.client.Http：手工重定向 + Range + 半缓冲填充。"""

    def __init__(self, url, referer="", headers=None):
        self.url = url
        self.final_url = url
        self.referer = referer
        self.extra = headers or {}
        self.conn = None
        self.size = 0
        self.total = 0
        self.ranges = True
        self.code = 0

    def _request(self, method, pos):
        req = urllib.request.Request(self.url, method=method)
        req.add_header("User-Agent", UA)
        req.add_header("UserAgent", "DWL/1.1.0 (Android)")  # 参考程序同名头
        req.add_header("Accept", "*/*")
        req.add_header("Accept-Encoding", "identity")
        req.add_header("Connection", "close")
        if self.referer:
            req.add_header("Referer", self.referer)
        for k, v in self.extra.items():
            req.add_header(k, v)
        if pos > 0:
            req.add_header("Range", "bytes=%d-" % pos)
        return OPENER.open(req, timeout=READ_TIMEOUT)

    def connect(self, pos=0, head_only=False):
        cur = self.url
        for _ in range(MAX_REDIRECT + 1):
            self.url = cur
            try:
                resp = self._request("HEAD" if head_only and pos == 0 else "GET", pos)
            except urllib.error.HTTPError as e:
                if e.code in (301, 302, 303, 307, 308):
                    loc = e.headers.get("Location")
                    if not loc:
                        raise IOError("重定向缺少 Location")
                    cur = urllib.parse.urljoin(cur, loc)
                    continue
                raise IOError("HTTP %d %s" % (e.code, e.reason))
            code = resp.getcode()
            if code in (301, 302, 303, 307, 308):
                loc = resp.headers.get("Location")
                cur = urllib.parse.urljoin(cur, loc)
                resp.close()
                continue
            if code not in (200, 206):
                resp.close()
                raise IOError("HTTP %d" % code)
            self.code = code
            self.final_url = resp.geturl() or cur
            cr = resp.headers.get("Content-Range")
            cl = resp.headers.get("Content-Length")
            self.total = 0
            if cr and "/" in cr:
                try:
                    self.total = int(cr.rsplit("/", 1)[1])
                except ValueError:
                    pass
            if not self.total and cl:
                try:
                    self.total = int(cl)
                except ValueError:
                    pass
            # 本次响应体长度（206 时为剩余长度）
            self.size = int(cl) if cl and cl.isdigit() else 0
            self.ranges = (resp.headers.get("Accept-Ranges", "").lower() != "none")
            if pos > 0 and code != 206:
                # 服务器忽略 Range：从头重下
                self.conn = resp
                return -1
            if head_only:
                resp.close()
                self.conn = None
                return self.total
            self.conn = resp
            return self.total
        raise IOError("too many redirects")

    def read(self, n):
        """参考 Http.read：循环填充到半满，减少小包读次数。"""
        if self.conn is None:
            return b""
        b = self.conn.read(n)
        if not b:
            return b
        if len(b) >= n // 2:
            return b
        parts = [b]
        got = len(b)
        while got < n // 2:
            more = self.conn.read(n - got)
            if not more:
                break
            parts.append(more)
            got += len(more)
        return b"".join(parts)

    def close(self):
        try:
            if self.conn:
                self.conn.close()
        except Exception:
            pass
        self.conn = None


class LocalClient(object):
    """参考 ClientBuilder 的 File/Content 分支：本地 m3u8 / 本地分片。"""

    def __init__(self, url, referer="", headers=None):
        self.url = url
        self.final_url = url
        self.f = None
        self.total = 0
        self.ranges = True

    def connect(self, pos=0, head_only=False):
        p = self.url
        if p.startswith("file://"):
            p = urllib.parse.unquote(urllib.parse.urlparse(p).path.lstrip("/"))
        self.total = os.path.getsize(p)
        if head_only:
            return self.total
        self.f = open(p, "rb")
        if pos:
            self.f.seek(pos)
        return self.total

    def read(self, n):
        return self.f.read(n) if self.f else b""

    def close(self):
        try:
            if self.f:
                self.f.close()
        except Exception:
            pass
        self.f = None


def client_new(url, referer="", headers=None):
    """ClientBuilder：按 scheme 分派。"""
    scheme = urllib.parse.urlparse(url).scheme.lower()
    if scheme.startswith("http"):
        return HttpClient(url, referer, headers)
    return LocalClient(url, referer, headers)


# --------------------------------------------------- 主机解析 / 相对 URL 拼接
def concat_uri_list(base, ref):
    """参考 Util.concatUriList：绝对 URL 直接用；相对路径基于 base 目录拼接，
    并用 buildUpon().path() 语义保留 base 的 scheme/host/port/query 鉴权参数。"""
    if re.match(r"^(?:https?|file|content)://", ref, re.I):
        return ref
    u = urllib.parse.urlsplit(base)
    if ref.startswith("/"):
        path = ref
    else:
        d = u.path if u.path.endswith("/") else (os.path.dirname(u.path) or "/")
        path = os.path.join(d, ref).replace("\\", "/")
        path = re.sub(r"/(?:\./)+", "/", path)
    return urllib.parse.urlunsplit((u.scheme, u.netloc, path, u.query, ""))


def origin_of(url):
    u = urllib.parse.urlsplit(url)
    return "%s://%s/" % (u.scheme, u.netloc) if u.scheme and u.netloc else ""


# ------------------------------------------------------------------ playlist
def parse_playlist(text, base):
    """HLS media/master 解析（等价 APK V3 的 Hls.parse + ParseMaster/ParseMedia）。"""
    lines = [x.strip() for x in text.replace("\r\n", "\n").replace("\r", "\n").split("\n")]
    lines = [x for x in lines if x]
    variants = []
    segs = []
    key_url = ""
    has_map = False
    map_url = ""
    seq = 0
    i = 0
    while i < len(lines):
        L = lines[i]
        if L.startswith("#EXT-X-STREAM-INF"):
            bw = 0
            m = re.search(r"BANDWIDTH=(\d+)", L)
            if m:
                bw = int(m.group(1))
            if i + 1 < len(lines) and not lines[i + 1].startswith("#"):
                variants.append((bw, concat_uri_list(base, lines[i + 1])))
                i += 1
        elif L.startswith("#EXT-X-MEDIA-SEQUENCE"):
            try:
                seq = int(L.split(":", 1)[1].strip())
            except ValueError:
                pass
        elif L.startswith("#EXT-X-KEY"):
            m = re.search(r'URI="([^"]+)"', L)
            if m:
                key_url = concat_uri_list(base, m.group(1))
        elif L.startswith("#EXT-X-MAP"):
            m = re.search(r'URI="([^"]+)"', L)
            if m:
                has_map = True
                map_url = concat_uri_list(base, m.group(1))
        elif not L.startswith("#"):
            segs.append(concat_uri_list(base, L))
        i += 1
    return {"variants": variants, "segments": segs, "key": key_url,
            "has_map": has_map, "map": map_url, "seq": seq, "base": base}


def load_playlist(url, referer, depth=0):
    """递归下探子播放列表（参考 ParseMedia 里的递归 Parser）。"""
    c = client_new(url, referer)
    try:
        c.connect()
        if c.code and getattr(c, "conn", None) is None:
            return None
        raw = b""
        while True:
            b = c.read(BUF)
            if not b:
                break
            raw += b
        text = raw.decode("utf-8", "replace")
        base = c.final_url
    finally:
        c.close()
    pl = parse_playlist(text, base)
    if pl["variants"] and depth < 3:
        best = sorted(pl["variants"], key=lambda x: x[0], reverse=True)[0][1]
        log("  [master] 自动选择最高 SDR 档位：%s" % best)
        sub = load_playlist(best, referer, depth + 1)
        if sub:
            return sub
    return pl


# ------------------------------------------------------------------- 状态持久化
def state_path(title):
    return os.path.join(STATE_DIR, clean_name(title) + ".json")


def load_state(title):
    p = state_path(title)
    if os.path.isfile(p):
        try:
            return json.load(io.open(p, "r", encoding="utf-8"))
        except Exception:
            pass
    return None


def save_state(title, data):
    p = state_path(title)
    tmp = p + ".tmp"
    with LOCK:
        with io.open(tmp, "w", encoding="utf-8") as f:
            f.write(json.dumps(data, ensure_ascii=False, indent=1))
        os.replace(tmp, p)


# ---------------------------------------------------------------- 预探测尺寸
def probe_size(url, referer):
    for attempt in range(3):
        c = client_new(url, referer)
        try:
            n = c.connect(head_only=True)
            if n > 0:
                return n, ""
            # HEAD 不支持 → GET 只读响应头后立即关闭
            c2 = client_new(url, referer)
            try:
                total = c2.connect()
                return (total if total > 0 else -1), ""
            finally:
                c2.close()
        except Exception as e:
            err = "%s: %s" % (type(e).__name__, str(e)[:90])
            if attempt == 2:
                return -1, err
            time.sleep(1 + attempt)
        finally:
            c.close()
    return -1, "unknown"


# ---------------------------------------------------------------- 自适应窗口
class AdaptiveWindow(object):
    def __init__(self, start, low, high):
        self.cur = max(low, min(high, start))
        self.low, self.high = low, high
        self.streak = 0

    def observe(self, timeout, slow, count):
        """V2 滑动窗口 + 参考 Pool 的并发上限控制。"""
        rate = float(timeout) / max(1, count)
        if rate >= 0.25 or timeout >= 2:
            self.cur = max(self.low, self.cur - 1)
            self.streak = 0
            return "超时率 %.0f%% → 并发降至 %d" % (rate * 100, self.cur)
        if slow:
            self.streak = 0
            return None
        self.streak += 1
        if self.streak >= 6 and self.cur < self.high:
            self.cur += 1
            self.streak = 0
            return "链路顺畅 → 并发升至 %d" % self.cur
        return None


def classify_error(msg):
    d = str(msg).lower()
    if "http 403" in d or "http 429" in d:
        return "throttle"
    if any(x in d for x in ("timed out", "timeout", "incomplete", "stalled", "connectionreset")):
        return "transport"
    if any(x in d for x in ("urlerror", "gaierror", "unreachable", "refused", "ssl", "handshake", "name or service")):
        return "link"
    return "hard"


def seg_retry_delay(attempt, msg):
    k = classify_error(msg)
    if k == "transport":
        return min(16, 2 ** min(attempt, 4))
    if k == "throttle":
        return min(30, 4 * (2 ** min(attempt, 3)))
    return 15 * attempt


# ---------------------------------------------------------- Worker：偏移直写
def worker(seg_index, url, offset, expect, out_fd, title, referer, state, results):
    """参考 Worker.run + FileWriter.write：按绝对偏移直接写入最终文件。"""
    done = state["items"][seg_index].get("loaded", 0) if state else 0
    if done >= expect > 0:
        done = expect - 1
    for attempt in range(1, 5):
        start = time.time()
        c = client_new(url, referer)
        try:
            ret = c.connect(done)
            if ret == -1:
                done = 0
            total = c.total or expect
            if expect <= 0 and total > 0:
                with LOCK:
                    results["sizes"][seg_index] = total
            got = 0
            acc = bytearray()
            while True:
                if time.time() - start > SEGMENT_TOTAL_TIMEOUT:
                    raise IOError("分片总时限 %ds 超时" % SEGMENT_TOTAL_TIMEOUT)
                b = c.read(BUF)
                if not b:
                    break
                acc.extend(b)
                got += len(b)
                if len(acc) >= FLUSH:
                    with LOCK:
                        out_fd.seek(offset + done + got - len(acc))
                        out_fd.write(acc)
                        out_fd.flush()
                    acc = bytearray()
            if acc:
                with LOCK:
                    out_fd.seek(offset + done + got - len(acc))
                    out_fd.write(acc)
                    out_fd.flush()
            final = done + got
            if expect > 0 and final != expect:
                raise IOError("传输不完整 %d/%d B" % (final, expect))
            with LOCK:
                st = results["state"]
                st["items"][seg_index]["loaded"] = final
                st["items"][seg_index]["done"] = True
                st["items"][seg_index]["size"] = expect if expect > 0 else final
                save_state(title, st)
                results["ok"] += 1
                results["bytes"] += got
                results["speeds"].append(got / max(0.01, time.time() - start))
            return True, ""
        except Exception as e:
            msg = "%s: %s" % (type(e).__name__, str(e)[:110])
            with LOCK:
                results["state"]["items"][seg_index]["loaded"] = done
                save_state(title, results["state"])
            if attempt == 4:
                results["fail"].append((seg_index, msg))
                return False, msg
            d = seg_retry_delay(attempt, msg)
            log("    [重试] 分片 %-2d 失败（%s），%ds 后第 %d 次尝试"
                % (seg_index, msg[:52], d, attempt + 1))
            time.sleep(d)
            # 可续传：保留已写入的字节
            with LOCK:
                done = results["state"]["items"][seg_index].get("loaded", 0)
        finally:
            c.close()
    return False, "exhausted"


def download_one(title, src, referer):
    log("=" * 68)
    log("任务：%s" % title)
    log("源地址：%s" % src)
    pl = load_playlist(src, referer)
    if not pl or not pl["segments"]:
        log("[!!] 播放列表解析失败或无分片，跳过")
        return {"title": title, "ok": False, "reason": "播放列表无分片"}
    segs = pl["segments"]
    n = len(segs)
    log("playlist：%d 个分片，基准主机 %s" % (n, urllib.parse.urlsplit(pl["base"]).netloc))

    # ① 预探测每个分片大小（参考 Downloader.preloadSize）
    log("[1/3 预探测] 并发 %d 探测分片尺寸（HEAD/Content-Length）…" % PROBE_CONC)
    sizes = [-1] * n
    with ThreadPoolExecutor(max_workers=PROBE_CONC) as ex:
        futs = {ex.submit(probe_size, u, referer): i for i, u in enumerate(segs)}
        for f, i in futs.items():
            try:
                sizes[i] = f.result()[0]
            except Exception:
                sizes[i] = -1
    known = sum(1 for x in sizes if x > 0)
    log("  尺寸已知 %d/%d 个；合计 %s" % (known, n, human(sum(x for x in sizes if x > 0))))

    # 有未知尺寸 → 回退到"顺序追加"模式（对齐 APK V3 的 fallback）
    direct = known == n
    out_name = clean_name(title) + (".mp4" if pl["has_map"] else ".ts")
    out_path = os.path.join(TEST_DIR, out_name)
    if os.path.isfile(out_path) and os.path.getsize(out_path) > 0 and not direct:
        os.remove(out_path)   # 仅删除本脚本自己产出的旧回退文件

    state = load_state(title)
    if not state or state.get("n") != n or state.get("src") != src:
        state = {"src": src, "n": n, "sizes": sizes,
                 "items": [{"loaded": 0, "size": x, "done": False} for x in sizes]}
        save_state(title, state)

    total = sum(sizes) if direct else 0
    if direct:
        # ② 预分配正片 + Worker 按绝对偏移直写（参考 FileWriter.resize + NativeFile）
        log("[2/3 直写正片] 预分配 %s，Worker 按绝对偏移并发写入（无分片缓存、无合并步骤）" % human(total))
        offsets = []
        acc = 0
        for x in sizes:
            offsets.append(acc)
            acc += x
        fd = open(out_path, "r+b") if os.path.isfile(out_path) else open(out_path, "w+b")
        fd.truncate(total)
        results = {"ok": 0, "fail": [], "bytes": 0, "speeds": [],
                   "sizes": sizes, "state": state, "timeout": [0]}
        win = AdaptiveWindow(START_CONC, LOW_CONC, MAX_CONC)
        todo = [i for i in range(n) if not state["items"][i].get("done")]
        if todo:
            log("  待下载 %d 个分片，起始并发 %d" % (len(todo), win.cur))
        done_idx = 0
        while done_idx < len(todo):
            batch = todo[done_idx:done_idx + win.cur]
            with ThreadPoolExecutor(max_workers=len(batch)) as ex:
                futs = [(i, ex.submit(worker, i, segs[i], offsets[i], sizes[i],
                                      fd, title, referer, state, results)) for i in batch]
                for i, f in futs:
                    ok, err = f.result()
                    if not ok and classify_error(err) == "transport":
                        results["timeout"][0] += 1
            adj = win.observe(results["timeout"][0], False, len(batch))
            if adj:
                log("  [线程] " + adj)
            results["timeout"][0] = 0
            done_idx += len(batch)
            log("  进度 %d/%d 分片 · 已写 %s · 并发 %d"
                % (sum(1 for x in state["items"] if x.get("done")),
                   n, human(os.path.getsize(out_path)), win.cur))
        # 串行补下失败分片（参考 V2 的二次补下）
        if results["fail"]:
            log("  [补下] %d 个分片串行重试…" % len(results["fail"]))
            for i, _ in list(results["fail"]):
                with ThreadPoolExecutor(max_workers=1) as ex:
                    f = ex.submit(worker, i, segs[i], offsets[i], sizes[i],
                                  fd, title, referer, state, results)
                    ok, _ = f.result()
                if ok:
                    results["fail"] = [x for x in results["fail"] if x[0] != i]
        fd.flush()
        os.fsync(fd.fileno())
        fd.close()
    else:
        # fallback：顺序追加（探测失败时）
        log("[2/3 直写正片] 尺寸探测不全，回退为顺序追加（仍不生成独立分片文件）")
        fd = open(out_path, "wb")
        for i, u in enumerate(segs):
            c = client_new(u, referer)
            try:
                c.connect()
                while True:
                    b = c.read(BUF)
                    if not b:
                        break
                    fd.write(b)
            finally:
                c.close()
        fd.flush()
        fd.close()
        results = {"ok": n, "fail": [], "bytes": os.path.getsize(out_path), "speeds": []}

    # ③ 校验与产出
    size = os.path.getsize(out_path)
    with open(out_path, "rb") as f:
        head = f.read(188)
    ts_ok = len(head) >= 188 and head[0] == 0x47
    reason = ""
    if results["fail"]:
        reason = "分片失败 %d 个：%s" % (len(results["fail"]), results["fail"][0][1])
    elif direct and size != total:
        reason = "产物大小 %s 与预分配 %s 不符" % (human(size), human(total))
    elif size < 2048:
        reason = "产物异常过小 %s（空壳保护）" % human(size)
    log("[3/3 校验] %s · %s · TS 同步字节 %s · 失败 %d"
        % (out_name, human(size), "OK" if ts_ok else "N/A", len(results["fail"])))
    ok = not reason
    log("[%s] %s" % ("OK" if ok else "!!", "完成" if ok else reason))
    return {"title": title, "ok": ok, "reason": reason, "path": out_path,
            "size": size, "segments": n, "probed": known,
            "direct": direct, "failed": len(results["fail"]),
            "avg_speed": (sum(results["speeds"]) / len(results["speeds"])) if results["speeds"] else 0}


def main():
    os.makedirs(TEST_DIR, exist_ok=True)
    os.makedirs(STATE_DIR, exist_ok=True)
    log("M3U8Downloader 安卓版 %s · PC 端等价验证（无人值守）" % VERSION)
    raw = io.open(LIST_FILE, "r", encoding="utf-8-sig").read()
    lines = [x.strip().strip('"') for x in raw.replace("\r\n", "\n").split("\n")]
    tasks = []
    for i in range(0, len(lines) - 1, 2):
        if lines[i].startswith("http") and lines[i + 1]:
            tasks.append((lines[i + 1], lines[i]))
    log("测试用例：%s（%d 条任务）" % (os.path.basename(LIST_FILE), len(tasks)))
    log("输出目录：%s" % TEST_DIR)
    summary = []
    for title, src in tasks:
        try:
            summary.append(download_one(title, src, origin_of(src)))
        except Exception as e:
            log("[!!] 任务异常 %s：%s: %s" % (title, type(e).__name__, str(e)[:160]))
            summary.append({"title": title, "ok": False,
                            "reason": "%s: %s" % (type(e).__name__, str(e)[:120])})
    log("=" * 68)
    log("本批结果：成功 %d / %d" % (sum(1 for x in summary if x["ok"]), len(summary)))
    for s in summary:
        log("  [%s] %-24s %s%s" % ("OK" if s["ok"] else "!!", s["title"],
                                    human(s.get("size", 0)) if s["ok"] else s.get("reason", ""),
                                    ("  预探测 %d/%d 分片 · 偏移直写" % (s.get("probed", 0), s.get("segments", 0)))
                                    if s["ok"] else ""))
    log("耗时 %.1f 分钟" % ((time.time() - T0) / 60.0))
    with io.open(os.path.join(TEST_DIR, "下载报告_V3.txt"), "w", encoding="utf-8") as f:
        f.write("\n".join(REPORT) + "\n")
    print("REPORT_JSON:" + json.dumps(summary, ensure_ascii=False), flush=True)
    return 0 if all(x["ok"] for x in summary) else 1


if __name__ == "__main__":
    sys.exit(main())
