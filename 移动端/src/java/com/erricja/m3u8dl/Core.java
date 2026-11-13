package com.erricja.m3u8dl;

/* ===========================================================================
 * M3U8 批量下载器 · 安卓版  版本：V3  ——  纯逻辑内核（无 Android 依赖）
 *
 * 依据桌面端 V10（m3u8_downloader.py / config.txt / ReadMe.log）复刻：
 *   - 隐藏配置全部键名与「键=值;」单行格式（移动端默认值已适配）
 *   - 输入层：网络 m3u8 / 本地 .m3u8 / 本地 .txt 清单
 *   - TXT 清单：奇数行=地址，偶数行=文件名，末尾空行隔断，下一行=保存目录（可空缺）
 *   - 命令式交互（承接网页版命令集）、批次去重、线程自适应、失败理由统计
 *   - 批次日志沿用桌面端 <时间戳>_batch.log 文本格式
 * 本文件不 import android.*，可直接用标准 JDK 编译并运行 CoreTest 单元测试。
 * ========================================================================= */
import java.io.ByteArrayOutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class Core {
  private Core() {}

  public static final String VERSION = "V3";
  public static final String APP_NAME = "M3U8 批量下载器 · 安卓版";
  public static final String TEMP_DIR_NAME = "ffmpeg temp";
  public static final String FAILED_CACHE_PREFIX = "失败缓存_";
  public static final int CONNECT_TRIES = 3;
  public static final int CONNECT_GAP = 15;

  /** 桌面端 config.txt 的全部键（顺序保持一致），后 4 项为安卓适配项 */
  public static final String[] CONFIG_KEYS = {
    "程序路径", "保存路径", "代理", "请求头", "删除临时文件", "MP4混流边下边看",
    "二进制合并", "仅解析模式", "不写入日期", "最大线程", "最小线程", "重试次数",
    "超时秒数", "停止速度", "最大速度", "不合并", "不使用系统代理", "仅合并音频",
    "允许自签证书", "TS转MP4", "后台保活", "失败缓存保留",
    "连接超时", "分片总超时", "断点续传", "连接复用", "起始并发", "浏览器标识",
    "预探测分片", "探测并发", "偏移直写", "继承查询参数", "重定向上限"
  };

  private static final String QUOTE_CHARS = "\"'\u201c\u201d\u2018\u2019\u300c\u300d\u300e\u300f";
  private static final String[][] QUOTE_PAIRS = {
    {"\"", "\""}, {"'", "'"}, {"\u201c", "\u201d"}, {"\u2018", "\u2019"},
    {"\u300c", "\u300d"}, {"\u300e", "\u300f"}
  };
  private static final String[] VIDEO_EXTS = {
    ".mp4", ".mkv", ".ts", ".mov", ".flv", ".avi", ".webm", ".mpg", ".mpeg", ".m3u8"
  };

  /* ---------------------------------------------------------------- 配置 */

  /** 移动端默认配置：保留桌面端键名，数值按手机网络/内存特性下调 */
  public static Map<String, String> defaultConfig() {
    Map<String, String> m = new LinkedHashMap<String, String>();
    m.put("程序路径", "原生下载内核");
    m.put("保存路径", "系统默认下载目录");
    m.put("代理", "");
    m.put("请求头", "");
    m.put("删除临时文件", "0");
    m.put("MP4混流边下边看", "0");
    m.put("二进制合并", "0");
    m.put("仅解析模式", "0");
    m.put("不写入日期", "0");
    m.put("最大线程", "4");
    m.put("最小线程", "1");
    m.put("重试次数", "4");
    m.put("超时秒数", "45");
    m.put("停止速度", "0");
    m.put("最大速度", "0");
    m.put("不合并", "0");
    m.put("不使用系统代理", "0");
    m.put("仅合并音频", "0");
    m.put("允许自签证书", "1");
    m.put("TS转MP4", "1");
    m.put("后台保活", "1");
    m.put("失败缓存保留", "1");
    m.put("连接超时", "20");       // V2 连接超时（秒），手机 DNS/TLS 较慢
    m.put("分片总超时", "180");   // V2 单个分片最长耗时（秒），超时保留已下载字节
    m.put("断点续传", "1");       // V2 Range 续传：206 追加 / 200 重下 / 416 视为完成
    m.put("连接复用", "0");       // V2 默认禁 keep-alive 连接池，避免移动网络复用半开连接
    m.put("起始并发", "2");       // V2 起始并发，运行中按超时率自适应
    m.put("浏览器标识", "");      // V2 空=内置标准移动端浏览器 UA
    m.put("预探测分片", "1");     // V3 参考 preloadSize：开工前探测每个分片大小
    m.put("探测并发", "8");       // V3 尺寸探测并发数（只发 HEAD，不占带宽）
    m.put("偏移直写", "1");       // V3 预分配正片 + Worker 按绝对偏移写入
    m.put("继承查询参数", "1");   // V3 相对分片继承 base 的 uid/token 鉴权参数
    m.put("重定向上限", "5");     // V3 手工跨主机重定向最多次数
    return m;
  }

  /** 桌面端 config.txt 里「程序路径/保存路径」是 Base64；其余为明文。兼容两种。 */
  public static String decodeConfigValue(String key, String value) {
    if (value == null) return "";
    if (!"程序路径".equals(key) && !"保存路径".equals(key)) return value.trim();
    String v = value.trim();
    if (v.isEmpty() || v.length() % 4 != 0 || !v.matches("^[A-Za-z0-9+/=]+$")) return v;
    try {
      byte[] raw = base64Decode(v);
      String utf8 = new String(raw, "UTF-8");
      if (printable(utf8)) return utf8;
      return new String(raw, "GBK");
    } catch (Exception e) { return v; }
  }

  private static boolean printable(String s) {
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c < 32 && c != '\r' && c != '\n' && c != '\t') return false;
      if (c == 0xFFFD) return false;
    }
    return true;
  }

  public static byte[] base64Decode(String s) {
    final String T = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    int acc = 0, bits = 0;
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c == '=') break;
      int v = T.indexOf(c);
      if (v < 0) continue;
      acc = (acc << 6) | v; bits += 6;
      if (bits >= 8) { bits -= 8; out.write((acc >> bits) & 0xFF); }
    }
    return out.toByteArray();
  }

  /** 解析「键=值;键=值;...」，兼容 UTF-8 / BOM / 末尾分号 */
  public static Map<String, String> parseConfig(String text) {
    Map<String, String> m = defaultConfig();
    if (text == null) return m;
    String s = text.trim();
    if (s.length() > 0 && s.charAt(0) == 0xFEFF) s = s.substring(1);
    String[] parts = s.split(";");
    for (int i = 0; i < parts.length; i++) {
      String p = parts[i].trim();
      if (p.isEmpty() || p.startsWith("#")) continue;
      int eq = p.indexOf('=');
      if (eq <= 0) continue;
      String k = p.substring(0, eq).trim();
      String v = p.substring(eq + 1).trim();
      m.put(k, decodeConfigValue(k, v));
    }
    return m;
  }

  public static String serializeConfig(Map<String, String> cfg) {
    StringBuilder b = new StringBuilder();
    for (int i = 0; i < CONFIG_KEYS.length; i++) {
      String k = CONFIG_KEYS[i];
      if (b.length() > 0) b.append(';');
      b.append(k).append('=').append(cfg.containsKey(k) ? cfg.get(k) : "");
    }
    return b.toString();
  }

  public static String cfg(Map<String, String> m, String key, String fallback) {
    String v = m == null ? null : m.get(key);
    return v == null || v.isEmpty() ? fallback : v;
  }

  public static int cfgInt(Map<String, String> m, String key, int fallback) {
    try { return Integer.parseInt(cfg(m, key, "").trim()); } catch (Exception e) { return fallback; }
  }

  public static boolean cfgOn(Map<String, String> m, String key) {
    return "1".equals(cfg(m, key, "0").trim());
  }

  /* ------------------------------------------------------------ 字符串工具 */

  public static String stripQuotes(String s) {
    String v = String.valueOf(s == null ? "" : s).trim();
    boolean hit = true;
    while (hit && v.length() >= 2) {
      hit = false;
      for (int i = 0; i < QUOTE_PAIRS.length; i++) {
        if (v.charAt(0) == QUOTE_PAIRS[i][0].charAt(0)
            && v.charAt(v.length() - 1) == QUOTE_PAIRS[i][1].charAt(0)) {
          v = v.substring(1, v.length() - 1).trim(); hit = true; break;
        }
      }
    }
    while (v.length() > 0 && QUOTE_CHARS.indexOf(v.charAt(0)) >= 0) v = v.substring(1);
    while (v.length() > 0 && QUOTE_CHARS.indexOf(v.charAt(v.length() - 1)) >= 0)
      v = v.substring(0, v.length() - 1);
    return v.trim();
  }

  public static String safeName(String title, String fallback) {
    String s = title == null ? "" : title;
    StringBuilder b = new StringBuilder();
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c < 32 || "\\/:*?\"<>|".indexOf(c) >= 0) b.append('_');
      else b.append(c);
    }
    String v = b.toString().replaceAll("[ .]+$", "").trim();
    if (v.length() > 110) v = v.substring(0, 110);
    return v.isEmpty() ? (fallback == null ? "video" : fallback) : v;
  }

  public static String cleanTitle(String name) {
    String n = stripQuotes(name);
    int dot = n.lastIndexOf('.');
    if (dot > 0) {
      String ext = n.substring(dot).toLowerCase(Locale.US);
      for (int i = 0; i < VIDEO_EXTS.length; i++) {
        if (VIDEO_EXTS[i].equals(ext)) { n = n.substring(0, dot); break; }
      }
    }
    return safeName(n, "");
  }

  public static boolean isNetwork(String s) {
    return s != null && s.trim().matches("^(?i)(https?|ftp)://.*");
  }

  public static boolean isContent(String s) {
    if (s == null) return false;
    String v = s.toLowerCase(Locale.US);
    return v.startsWith("content://") || v.startsWith("file://");
  }

  /** 标题缺省时从地址推导（与桌面端 title_from_source 一致） */
  public static String titleFromSource(String src, int idx) {
    String s = src == null ? "" : src;
    if (s.startsWith("local:")) s = s.substring(6);
    String name;
    if (isNetwork(s)) {
      String noQuery = s.split("\\?")[0].replaceAll("/+$", "");
      name = noQuery.substring(noQuery.lastIndexOf('/') + 1);
    } else {
      String p = s.replace('\\', '/');
      name = p.substring(p.lastIndexOf('/') + 1);
    }
    int dot = name.lastIndexOf('.');
    if (dot > 0) name = name.substring(0, dot);
    return safeName(name, "video_" + (idx < 10 ? "0" + idx : String.valueOf(idx)));
  }

  /** 网络地址原样；本地路径去引号后原样（存在性由 Android 层用 SAF 判定） */
  public static String normalizeSource(String raw) {
    String v = stripQuotes(raw);
    if (isNetwork(v)) return v;
    if (v.isEmpty()) throw new IllegalArgumentException("地址为空");
    return v;
  }

  /** 清单内相对路径按清单所在目录解析；网络地址 / content:// / 绝对路径原样 */
  public static String resolveFromList(String value, String listBase) {
    String v = stripQuotes(value);
    if (v.isEmpty()) return v;
    if (isNetwork(v) || isContent(v) || v.startsWith("/") || v.matches("^[A-Za-z]:[\\\\/].*")) return v;
    String base = listBase == null ? "" : listBase;
    if (isNetwork(base)) return Hls.resolveUrl(base, v);
    String p = base.replace('\\', '/');
    int cut = p.lastIndexOf('/');
    String parent = cut >= 0 ? p.substring(0, cut) : "";
    if (isContent(base)) return parent + "/" + v;   // content tree URI，上层按 DocumentsContract 解析
    return parent.isEmpty() ? v : parent + "/" + v;
  }

  /* --------------------------------------------------------------- 任务清单 */

  public static class Task {
    public String src;
    public String title;
    public Task(String src, String title) { this.src = src; this.title = title; }
  }

  public static class ListResult {
    public List<Task> tasks = new ArrayList<Task>();
    public String saveDir = null;      // 安卓版读取但不使用：一律写系统 Download
    public List<String> notes = new ArrayList<String>();
    public int duplicates = 0;
  }

  /** 引用解析注入点：安卓层用 SAF/DocumentsContract 实现，纯逻辑层保持零 Android 依赖 */
  public interface RefResolver { String resolve(String value, String listBase); }

  /** V10 TXT 清单解析：奇数行地址 / 偶数行文件名 / 空行隔断 / 隔断后首行保存目录 */
  public static ListResult parseTaskFile(String text, String listBase) {
    return parseTaskFile(text, listBase, null);
  }

  public static ListResult parseTaskFile(String text, String listBase, RefResolver rr) {
    ListResult out = new ListResult();
    String[] lines = (text == null ? "" : text).split("\\r\\n|\\n|\\r", -1);
    int sep = -1;
    for (int i = 0; i < lines.length; i++) {
      if (lines[i].trim().isEmpty()) { sep = i; break; }
    }
    int end = sep < 0 ? lines.length : sep;
    if (sep >= 0) {
      for (int j = sep + 1; j < lines.length; j++) {
        String v = stripQuotes(lines[j]);
        if (!v.isEmpty()) {
          out.saveDir = rr != null ? rr.resolve(v, listBase) : resolveFromList(v, listBase);
          break;
        }
      }
    }
    List<String> seen = new ArrayList<String>();
    for (int i = 0; i < end; i += 2) {
      String addrLine = lines[i];
      String titleLine = (i + 1 < end) ? lines[i + 1] : "";
      String addr = stripQuotes(addrLine);
      if (addr.isEmpty()) continue;
      String resolved = rr != null ? rr.resolve(addr, listBase) : resolveFromList(addr, listBase);
      String src;
      try { src = normalizeSource(resolved); }
      catch (IllegalArgumentException e) {
        out.notes.add("清单第 " + (i + 1) + " 行：" + e.getMessage());
        continue;
      }
      String title = titleLine.trim().isEmpty()
          ? titleFromSource(src, out.tasks.size() + 1) : cleanTitle(titleLine);
      if (title.isEmpty()) title = titleFromSource(src, out.tasks.size() + 1);
      if (seen.contains(src)) { out.duplicates++; out.notes.add("去重跳过：" + title); continue; }
      seen.add(src);
      out.tasks.add(new Task(src, title));
    }
    return out;
  }

  /* ----------------------------------------------------------- 重试 / 线程 */

  /** 与桌面端 retry_delay 一致：403/429 从 2 秒指数退避，其余从 15 秒，上限 60 秒 */
  public static int retryDelay(int attempt, String detail) {
    String d = String.valueOf(detail == null ? "" : detail);
    int base = d.matches("(?s).*HTTP (403|429).*") ? Math.min(CONNECT_GAP, 2) : CONNECT_GAP;
    int v = base;
    for (int i = 1; i < Math.max(1, attempt); i++) v *= 2;
    return Math.min(v, 60);
  }

  /** 线程自适应：按超时率降档，连续成功升档（跨批次保留） */
  public static class Governor {
    private final int[][] tiers;
    private int idx = 0;
    private int good = 0;
    public Governor(int hi, int lo) {
      int a = Math.max(1, hi), b = Math.max(1, Math.min(lo, a));
      tiers = new int[][] {
        {a, b},
        {Math.max(1, a / 2), Math.max(1, b / 2)},
        {Math.max(1, Math.min(3, a)), Math.max(1, Math.min(2, b))},
        {2, 1}
      };
    }
    public int current() { return tiers[idx][0]; }
    public int floor() { return tiers[idx][1]; }
    public String observe(int fails, int total, boolean success) {
      int t = Math.max(1, total);
      boolean bad = fails >= 4 || (double) fails / t > 0.12 || (!success && fails > 0);
      int before = current();
      if (bad) {
        if (idx < tiers.length - 1) { idx++; good = 0; return "超时/重试 " + fails + " 次（" + t + " 分片），降低并发 " + before + " → " + current(); }
        good = 0; return null;
      }
      if (!success) { good = 0; return null; }
      good++;
      if (good >= 2 && idx > 0) { idx--; good = 0; return "连续任务无超时，恢复并发 " + before + " → " + current(); }
      return null;
    }
  }

  /* ------------------------------------------- V2 慢链路自适应（纯逻辑） */

  /** V2：从播放列表地址提取 Referer 源（scheme://host/），供跨 CDN 分片请求使用 */
  public static String originOf(String src) {
    if (src == null) return "";
    try {
      java.net.URL u = new java.net.URL(src.trim());
      if (u.getProtocol() == null || u.getHost() == null) return "";
      return u.getProtocol() + "://" + u.getHost()
          + (u.getPort() > 0 ? ":" + u.getPort() : "") + "/";
    } catch (Exception e) { return ""; }
  }

  /** 错误分类：transport=传输超时/不完整，link=连接/DNS/TLS，throttle=限流，hard=确定性失败 */
  public static String classifyError(String detail) {
    String d = String.valueOf(detail == null ? "" : detail).toLowerCase(Locale.US);
    if (d.contains("http 403") || d.contains("http 429")) return "throttle";
    // 连接类必须先于传输类判断：connect timed out 也含 "timed out"
    if (d.contains("connect timed out") || d.contains("connection timed out")
        || d.contains("failed to connect") || d.contains("connection refused")
        || d.contains("unknownhost") || d.contains("unreachable")
        || d.contains("enetunreach") || d.contains("ssl") || d.contains("handshake")) return "link";
    if (d.contains("read timed out") || d.contains("socket timeout") || d.contains("timeout")
        || d.contains("timed out") || d.contains("传输不完整") || d.contains("分片总时限")
        || d.contains("stalled")) return "transport";
    return "hard";
  }

  /**
   * V2 分片重试退避：传输超时/限流用短退避并配合 Range 续传（2/4/8/16 秒）；
   * 连接级错误与确定性错误沿用桌面端 15/30/60 秒语义。
   */
  public static int segmentRetryDelay(int attempt, String detail) {
    String kind = classifyError(detail);
    int base = ("transport".equals(kind) || "throttle".equals(kind)) ? 2 : CONNECT_GAP;
    int cap = ("transport".equals(kind) || "throttle".equals(kind)) ? 16 : 60;
    int v = base;
    for (int i = 1; i < Math.max(1, attempt); i++) v *= 2;
    return Math.min(v, cap);
  }

  /** V2 滑动窗口并发：批内实时降档，连续顺利再升档，避免 6 并发挤爆慢链路 */
  public static class AdaptiveWindow {
    private final int lo, hi;
    private int cur, good = 0;
    public AdaptiveWindow(int start, int min, int max) {
      lo = Math.max(1, min);
      hi = Math.max(lo, max);
      cur = Math.max(lo, Math.min(hi, start));
    }
    public int current() { return cur; }
    public int floor() { return lo; }
    public int ceiling() { return hi; }
    /** @return 调整说明；无调整返回 null */
    public String observe(int timeouts, int failures, int ok, long elapsedMs, long bytes) {
      int before = cur;
      if (timeouts > 0 || failures > 0) {
        good = 0;
        if (cur > lo) {
          cur = Math.max(lo, cur - 1);
          return "本窗口超时 " + timeouts + " 次 / 失败 " + failures + " 次，并发 "
              + before + " → " + cur + "（慢链路保护）";
        }
        return null;
      }
      if (ok <= 0) return null;
      double kbps = elapsedMs > 0 ? (bytes * 1000.0 / elapsedMs / 1024.0) : 0.0;
      if (kbps > 0 && kbps < 12) { good = 0; return null; }   // 低于 12 KB/s 不升档
      good++;
      if (good >= 2 && cur < hi) {
        cur++; good = 0;
        return "连续窗口顺利（约 " + (int) kbps + " KB/s），并发 " + before + " → " + cur;
      }
      return null;
    }
  }

  /* --------------------------------------------------------------- 产物工具 */

  /* ------------------------------------------- V3 远程主机解析（纯逻辑） */

  /**
   * 参考 M3U8Loader / ru.yourok.dwl.client.Util.concatUriList：
   * 绝对 URL 直接返回；相对分片基于 base 的目录拼接，并继承 base 的
   * scheme / host / port 与 query。CDN 常把 uid、token 放在 playlist URL 上，
   * 相对分片若不继承就会 403。V2 的 Hls.resolveUrl 明确丢弃 query，此处修正。
   * 同时修正参考实现 URLDecoder.decode 会把 "+" 变成空格的问题（先转义为 %2B）。
   */
  public static String concatUriList(String base, String ref) {
    String r = String.valueOf(ref == null ? "" : ref).trim();
    String b = String.valueOf(base == null ? "" : base).trim();
    if (r.isEmpty()) return b;
    if (r.matches("^(?i)(https?|ftp|file|content|data)://.*")) return r;
    int scheme = b.indexOf("://");
    if (scheme < 0) return Hls.resolveUrl(b, r, false);
    if (r.startsWith("//")) return b.substring(0, scheme + 1) + r;
    if (r.startsWith("?")) {
      int q = b.indexOf('?');
      return (q < 0 ? b : b.substring(0, q)) + r;
    }
    String head = b.substring(0, scheme + 3);
    String rest = b.substring(scheme + 3);
    int slash = rest.indexOf('/');
    String authority = slash < 0 ? rest : rest.substring(0, slash);
    String path = slash < 0 ? "/" : rest.substring(slash);
    int q = path.indexOf('?');
    String query = q >= 0 ? path.substring(q) : "";
    if (q >= 0) path = path.substring(0, q);
    String full;
    if (r.startsWith("/")) {
      full = Hls.normalizePath(r);
    } else {
      int cut = path.lastIndexOf('/');
      String dir = cut >= 0 ? path.substring(0, cut + 1) : "/";
      full = Hls.normalizePath(dir + r);
    }
    String out = head + authority + full + query;
    try { return java.net.URLDecoder.decode(out.replace("+", "%2B"), "UTF-8"); }
    catch (Exception e) { return out; }
  }

  /** V3：由各分片尺寸累加出绝对偏移（参考 FileWriter.write 的 off 累加） */
  public static long[] offsetsOf(long[] sizes) {
    long[] off = new long[sizes == null ? 0 : sizes.length];
    long acc = 0;
    for (int i = 0; i < off.length; i++) { off[i] = acc; acc += Math.max(0, sizes[i]); }
    return off;
  }

  /** V3：预分配正片的总大小 */
  public static long totalOf(long[] sizes) {
    long t = 0;
    if (sizes != null) for (long s : sizes) t += Math.max(0, s);
    return t;
  }

  /** 与桌面端 detectKind 一致：TS 同步字节 / fMP4 ftyp box */
  public static String detectKind(byte[] head, boolean hasMap) {
    if (head == null) return hasMap ? "fmp4" : "unknown";
    if (head.length >= 8 && head[4] == 'f' && head[5] == 't' && head[6] == 'y' && head[7] == 'p') return "fmp4";
    if (head.length >= 1 && (head[0] & 0xFF) == 0x47) return "ts";
    if (hasMap) return "fmp4";
    return "unknown";
  }

  public static String planExt(String kind) { return "fmp4".equals(kind) ? ".mp4" : ".ts"; }
  public static String planMime(String kind) {
    return "fmp4".equals(kind) ? "video/mp4" : "video/mp2t";
  }

  /** 合并产物体积下限：拒绝 V1 网页版出现的 0.9KB 空壳文件，避免生成无法播放的假产物 */
  public static long minPlausibleSize(int segments) {
    return Math.max(2048L, Math.min(32768L, (long) segments * 256L));
  }

  public static String humanSize(long n) {
    if (n <= 0) return "0 B";
    String[] u = {"B", "KB", "MB", "GB", "TB"};
    double v = n; int i = 0;
    while (v >= 1024 && i < u.length - 1) { v /= 1024; i++; }
    return String.format(Locale.US, i == 0 ? "%.0f %s" : "%.1f %s", v, u[i]);
  }

  public static String stamp() {
    return new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.CHINA).format(new Date());
  }

  /** WebVTT → SRT（桌面端 vtt_to_srt 的等价实现，纯逻辑便于单测） */
  public static String vttToSrt(String vtt) {
    if (vtt == null) return "";
    String[] lines = vtt.replace("\r\n", "\n").replace('\r', '\n').split("\n");
    StringBuilder out = new StringBuilder();
    int no = 0;
    for (int i = 0; i < lines.length; i++) {
      String s = lines[i].trim();
      if (s.startsWith("WEBVTT") || s.startsWith("NOTE") || s.startsWith("STYLE")
          || s.startsWith("REGION") || s.isEmpty()) continue;
      if (s.contains("-->")) {
        String ts = s.replace('.', ',');
        int arrow = ts.indexOf("-->");
        String a = ts.substring(0, arrow).trim();
        String b = ts.substring(arrow + 3).trim();
        int sp = b.indexOf(' ');
        if (sp > 0) b = b.substring(0, sp);
        if (a.length() == 8) a = "00:" + a;
        if (b.length() == 8) b = "00:" + b;
        out.append(++no).append('\n').append(a).append(" --> ").append(b).append('\n');
        StringBuilder body = new StringBuilder();
        int j = i + 1;
        while (j < lines.length && !lines[j].trim().isEmpty()) {
          String t = lines[j].trim()
              .replaceAll("<c[^>]*>", "").replaceAll("</c>", "")
              .replaceAll("<v[^>]*>", "").replaceAll("</v>", "")
              .replaceAll("<[^>]+>", "");
          if (!t.isEmpty()) body.append(t).append('\n');
          j++;
        }
        out.append(body).append('\n');
        i = j;
      }
    }
    return out.toString();
  }
  public static String fullDate() {
    return new SimpleDateFormat("yyyy/MM/dd HH:mm:ss", Locale.CHINA).format(new Date());
  }
  public static String today() {
    return new SimpleDateFormat("yyyy/MM/dd", Locale.CHINA).format(new Date());
  }

  /* ------------------------------------------------------------- 批次统计 */

  public static class Result {
    public int idx;
    public String title = "";
    public String src = "";
    public String result = "FAILED";
    public String reason = "";
    public int segments = 0;
    public int segmentsOnDisk = 0;
    public long size = 0;
    public String path = "";
    public String level = "";
    public String codec = "unknown";
    public String cache = "";
    public List<String> subtitles = new ArrayList<String>();
  }

  /** 沿用桌面端 write_batch_log 的文本格式 */
  public static String batchLog(List<Result> results, String savePath, String batchTs) {
    StringBuilder b = new StringBuilder();
    b.append("LOG ").append(today()).append('\n');
    b.append("Batch Start: ").append(fullDate()).append('\n');
    b.append("Save Path: ").append(savePath).append('\n');
    b.append("Platform: Android / ").append(APP_NAME).append(' ').append(VERSION).append('\n');
    b.append("Tasks: ").append(results == null ? 0 : results.size()).append("\n\n");
    if (results != null) {
      for (Result r : results) {
        b.append('[').append(r.idx).append('/').append(results.size()).append("] ")
         .append(r.title).append('\n');
        b.append("    Source  : ").append(r.src).append('\n');
        b.append("    Download: ").append(r.segmentsOnDisk > 0 ? "OK" : "FAILED")
         .append(" (").append(r.segmentsOnDisk > 0 ? r.segmentsOnDisk : r.segments)
         .append(" segments, ").append(r.codec).append(")\n");
        b.append("    Mux     : ").append(r.level == null || r.level.isEmpty() ? "-" : r.level).append('\n');
        b.append("    Result  : ").append(r.result).append('\n');
        if (r.result != null && !"SUCCESS".equals(r.result) && r.reason != null && !r.reason.isEmpty())
          b.append("    Reason  : ").append(r.reason).append('\n');
        b.append("    Path    : ").append(r.path).append('\n');
        b.append("    Size    : ").append(humanSize(r.size)).append('\n');
        b.append("    Cache   : ").append(r.cache).append("\n\n");
      }
    }
    return b.toString();
  }

  /* ----------------------------------------------------------------- 命令 */

  public static class Cmd {
    public String name;
    public String arg;
    public Cmd(String name, String arg) { this.name = name; this.arg = arg; }
  }

  /** 命令式交互：首词为命令，其余为参数；空行返回 name="" */
  public static Cmd parseCommand(String line) {
    String s = line == null ? "" : line.trim();
    if (s.isEmpty()) return new Cmd("", "");
    String[] p = s.split("\\s+", 2);
    String name = p[0].toLowerCase(Locale.US);
    if ("?".equals(name)) name = "help";
    if ("start".equals(name)) name = "run";
    if ("quit".equals(name)) name = "exit";
    return new Cmd(name, p.length > 1 ? p[1].trim() : "");
  }

  /* ------------------------------------------------------- V3 输入与排队 */

  /** V3：只有链接、没填文件名却直接 run 时的提示（用户指定文案） */
  public static final String TITLE_MISSING_NOTICE =
      "当前任务没有设置文件名 如果按默认文件名建立任务请按y 如果需要设置文件名请直接输入文件名并回车确认 然后点击run或在对话框发送run";

  /** V3：运行中提交新批次时的排队提示；queued = 除当前运行批次外的排队批数 */
  public static String queueNotice(int queued) {
    return "你输入的任务正在排队 系统正在运行 运行队列除当前正在运行外还有" + queued + "批 请稍等";
  }

  /**
   * V3：批次编号。当前正在运行的批次计为「第 -1 批」，每入队一批编号 +1，
   * 即队列中第 1 批为「第 0 批」，第 2 批为「第 1 批」……
   */
  public static String batchLabel(int queueIndex) {
    return "第 " + queueIndex + " 批";
  }

  /** V3：y / Y / yes 均视为确认（忽略大小写与首尾空白） */
  public static boolean isYes(String s) {
    String v = s == null ? "" : s.trim();
    return "y".equalsIgnoreCase(v) || "yes".equalsIgnoreCase(v);
  }

  /** V3：取首个词并小写——命令判定统一走这里，实现全部命令忽略大小写 */
  public static String firstWord(String line) {
    String s = line == null ? "" : line.trim();
    if (s.isEmpty()) return "";
    return s.split("\\s+", 2)[0].toLowerCase(Locale.US);
  }

  /** V3：命令字集合（与界面命令一致；判定前统一小写，命令全部忽略大小写） */
  public static final java.util.Set<String> COMMAND_WORDS =
      java.util.Collections.unmodifiableSet(
          new java.util.LinkedHashSet<String>(java.util.Arrays.asList(
              "help", "?", "about", "version", "add", "file", "list", "reset", "config",
              "set", "proxy", "run", "start", "stop", "logs", "failed", "purge", "open",
              "clear", "exit", "quit", "queue")));

  /** V3：是否命令（忽略大小写；帮助别名 ? 也计入） */
  public static boolean isCommand(String line) {
    String f = firstWord(line);
    return !f.isEmpty() && COMMAND_WORDS.contains(f);
  }

  /**
   * V3：是否地址类输入——网络 m3u8、本地 content:// / file://、
   * 绝对路径（/ 或 \\ 或带盘符）以及 *.m3u8 / *.txt 清单文件。
   */
  public static boolean looksLikeSource(String s) {
    if (s == null) return false;
    String low = s.trim().toLowerCase(Locale.US);
    if (low.isEmpty()) return false;
    String v = stripQuotes(s).trim();
    String vlow = v.toLowerCase(Locale.US);
    if (isNetwork(v)) return true;
    if (low.startsWith("content://") || low.startsWith("file://")) return true;
    if (vlow.startsWith("/") || vlow.startsWith("\\\\") || vlow.contains(":\\")) return true;
    return vlow.endsWith(".m3u8") || vlow.endsWith(".txt");
  }

  public static final String HELP =
    "命令一览（不区分大小写；直接输入网址也可添加任务）\n" +
    "  help / ?          显示本帮助\n" +
    "  about / version   版本、内核、保存目录说明\n" +
    "  add               提示逐条添加方式（直接粘贴地址即可，无需进入模式）\n" +
    "  <网址>            添加任务：地址 → 文件名（可省略）→ 直接 run，无需空行\n" +
    "  queue             查看运行状态、排队批次与待运行任务\n" +
    "  file              打开系统文件选择器，导入本地 .m3u8 / .txt 清单\n" +
    "  list              列出当前批次任务\n" +
    "  reset             清空当前批次任务（需二次确认：y 确认，其余/回车取消）\n" +
    "  config            显示全部隐藏配置\n" +
    "  set <键> <值>     修改配置，如：set 最大线程 4\n" +
    "  proxy <地址|off>  设置 / 关闭代理（{url} 占位符可用）\n" +
    "  run / start       开始本批下载（缓存分片 → 合并 → 复制到系统下载目录）\n" +
    "                    本批运行中再次 run：新任务自动排队，本批结束自动接续\n" +
    "  stop              立即停止本批（响应当前分片与等待中的 retry）\n" +
    "  logs              导出全部日志到系统下载目录\n" +
    "  failed            查看失败缓存目录\n" +
    "  purge             清空本地分片缓存\n" +
    "  open              打开系统下载目录\n" +
    "  clear             清屏并重新显示默认 about 内容（日志仍保留）\n" +
    "  exit              退出程序（同时清理本次分片缓存与任务队列）\n" +
    "\nTXT 清单：奇数行=视频地址，偶数行=文件名；末尾空一行隔断；下一行=保存目录（可空缺）。\n" +
    "          本地路径与保存目录均可带引号；相对路径按清单所在目录解析。\n" +
    "          安卓版一律保存到系统默认下载目录，清单中的保存目录会被读取但忽略。\n";

  /** 把桌面端的保存目录分级规则映射到安卓：不询问，固定系统 Download */
  public static String classifySaveDirForAndroid(String preset, String systemDownload) {
    return systemDownload;
  }
}
