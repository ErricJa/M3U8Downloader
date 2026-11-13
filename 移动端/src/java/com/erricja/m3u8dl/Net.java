package com.erricja.m3u8dl;

/* ===========================================================================
 * M3U8 批量下载器 · 安卓版  版本：V3  ——  原生网络层
 *
 * V2 解决的问题（小米澎湃 HyperOS 实测「下集」Read timed out / timeout）：
 *   1. 分片域名与 playlist 域名不同（v1.cdn-gc-02.cc / Cloudflare），自定义
 *      UA 会被区别对待甚至 403 —— 改用标准移动端浏览器 UA，并带上 Referer。
 *   2. V1 固定 20 秒读超时，慢链路单分片要 8~11 秒以上，6 并发互相挤占
 *      必然超时 —— V2 改为「连接 / 单次读 / 分片总时限」三层超时。
 *   3. V1 超时后整个分片从头重下，慢网下永远补不齐 —— V2 用 Range 断点
 *      续传（206 追加、200 重下、416 视为已完成），已下载字节不浪费。
 *   4. Android HttpURLConnection 的 keep-alive 连接池在移动网络会复用
 *      已失效连接造成长时间停滞 —— V2 分片请求默认 Connection: close。
 *   5. V1 全局替换 HttpsURLConnection 默认 SSL 工厂，污染全部 https
 *      连接 —— V2 改为逐连接放宽，仅对需要自签证书的主机生效。
 *
 * 保留 V1 全部公开 API，本地 content:// 分片、合并、mime 判定不变。
 * ========================================================================= */
import android.content.Context;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.Map;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSession;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

public final class Net {
  private Net() {}

  /** V2：与手机浏览器一致的 UA，避免 CDN 对自定义 UA 限流 / 403 */
  public static final String BROWSER_UA =
      "Mozilla/5.0 (Linux; Android 14; Xiaomi 14) AppleWebKit/537.36 "
      + "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36";

  /** playlist 来源的 Referer，逐批由 DownloadService 设置 */
  private static volatile String sourceReferer = "";
  public static void setReferer(String v) { sourceReferer = v == null ? "" : v; }
  public static void clearReferer() { sourceReferer = ""; }

  private static volatile javax.net.ssl.SSLSocketFactory relaxedFactory = null;
  private static final HostnameVerifier RELAXED_VERIFIER = new HostnameVerifier() {
    public boolean verify(String host, SSLSession s) { return true; }
  };
  private static volatile boolean relaxedReady = false;
  private static volatile boolean relaxedEnabled = false;

  public interface Cancel { boolean isCancelled(); }

  /** 分片下载结果：字节数 / 是否发生续传 / 耗时，供调度器统计速度与降档 */
  public static final class SegmentResult {
    public long bytes;
    public boolean resumed;
    public long elapsedMs;
    public SegmentResult(long b, boolean r, long ms) { bytes = b; resumed = r; elapsedMs = ms; }
  }

  /** V2：按 config 打开/关闭自签证书信任；不再全局替换默认工厂 */
  public static synchronized void configure(Map<String, String> cfg) {
    boolean on = Core.cfgOn(cfg, "允许自签证书");
    relaxedEnabled = on;
    if (!on || relaxedReady) return;
    try {
      TrustManager[] tm = new TrustManager[]{ new X509TrustManager() {
        public void checkClientTrusted(X509Certificate[] c, String a) {}
        public void checkServerTrusted(X509Certificate[] c, String a) {}
        public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
      }};
      SSLContext sc = SSLContext.getInstance("TLS");
      sc.init(null, tm, new SecureRandom());
      relaxedFactory = sc.getSocketFactory();
      relaxedReady = true;
    } catch (Exception ignore) { relaxedFactory = null; }
  }

  private static String target(String url, Map<String, String> cfg) {
    String px = Core.cfg(cfg, "代理", "");
    if (px.isEmpty()) return url;
    if (px.contains("{url}")) return px.replace("{url}", java.net.URLEncoder.encode(url));
    return url;
  }

  private static Proxy proxyOf(Map<String, String> cfg) {
    String px = Core.cfg(cfg, "代理", "");
    if (px.isEmpty() || px.contains("{url}")) return null;
    try {
      String s = px.replaceFirst("^(?i)https?://", "");
      int cut = s.lastIndexOf(':');
      if (cut <= 0) return null;
      String host = s.substring(0, cut).replaceAll("/.*$", "");
      int port = Integer.parseInt(s.substring(cut + 1).replaceAll("[^0-9]", ""));
      return new Proxy(Proxy.Type.HTTP, new InetSocketAddress(host, port));
    } catch (Exception e) { return null; }
  }

  private static void applyHeaders(HttpURLConnection h, Map<String, String> cfg,
                                   String range, boolean segment) {
    String hs = Core.cfg(cfg, "请求头", "");
    if (!hs.isEmpty()) {
      String[] pairs = hs.split("\\|");
      for (String p : pairs) {
        int i = p.indexOf(':');
        if (i > 0) h.setRequestProperty(p.substring(0, i).trim(), p.substring(i + 1).trim());
      }
    }
    String ua = Core.cfg(cfg, "浏览器标识", "");
    h.setRequestProperty("User-Agent", ua.isEmpty() ? BROWSER_UA : ua);
    h.setRequestProperty("Accept", "*/*");
    // V2：避免 CDN 对 TS 做压缩导致 Content-Length 与实际字节不一致
    h.setRequestProperty("Accept-Encoding", "identity");
    if (!sourceReferer.isEmpty()) h.setRequestProperty("Referer", sourceReferer);
    if (segment && !Core.cfgOn(cfg, "连接复用")) {
      // V2：禁掉 keep-alive 连接池，避免移动网络复用半开连接造成 20s+ 停滞
      h.setRequestProperty("Connection", "close");
    }
    if (range != null && !range.isEmpty()) h.setRequestProperty("Range", "bytes=" + range);
  }

  private static HttpURLConnection open(String url, Map<String, String> cfg,
                                        String range, boolean segment) throws IOException {
    configure(cfg);
    String tgt = target(url, cfg);
    Proxy px = proxyOf(cfg);
    HttpURLConnection h = (HttpURLConnection) (px == null
        ? new URL(tgt).openConnection() : new URL(tgt).openConnection(px));
    int readSec = Math.max(10, Core.cfgInt(cfg, "超时秒数", 45));
    int connSec = Math.max(5, Core.cfgInt(cfg, "连接超时", 20));
    h.setConnectTimeout(connSec * 1000);
    h.setReadTimeout(readSec * 1000);
    h.setInstanceFollowRedirects(true);
    h.setUseCaches(false);
    if (h instanceof HttpsURLConnection && relaxedEnabled && relaxedReady && relaxedFactory != null) {
      HttpsURLConnection hs = (HttpsURLConnection) h;
      hs.setSSLSocketFactory(relaxedFactory);
      hs.setHostnameVerifier(RELAXED_VERIFIER);
    }
    applyHeaders(h, cfg, range, segment);
    return h;
  }

  private static void check(HttpURLConnection h) throws IOException {
    int code = h.getResponseCode();
    if (code == 403 || code == 429) throw new IOException("HTTP " + code);
    if (code < 200 || code >= 300) throw new IOException("HTTP " + code);
  }

  /* ------------------------------------------------------------ V2 分片下载 */

  /**
   * V2 核心：带 Range 断点续传、三层超时、停滞/总时限检测的分片下载。
   * 失败时已写入的字节保留在 dest 中，下一次调用自动从末尾续传。
   */
  public static SegmentResult fetchSegment(Context c, String url, Map<String, String> cfg,
                                            String range, File dest, Cancel cancel) throws IOException {
    long t0 = System.currentTimeMillis();
    if (!Core.isNetwork(url)) {
      if (cancel != null && cancel.isCancelled()) throw new IOException("已停止");
      byte[] local = Store.readAll(c, url);
      FileOutputStream lf = new FileOutputStream(dest);
      try { lf.write(local); lf.flush(); } finally { lf.close(); }
      return new SegmentResult(local.length, false, System.currentTimeMillis() - t0);
    }

    boolean resumeOn = Core.cfgOn(cfg, "断点续传");
    long existing = (range == null && resumeOn && dest.exists()) ? dest.length() : 0;
    String hdr = range;
    if (hdr == null && existing > 0) hdr = existing + "-";

    HttpURLConnection h = open(url, cfg, hdr, true);
    try {
      int code = h.getResponseCode();
      if (code == 416) {   // Range 越界：说明文件已完整
        return new SegmentResult(dest.length(), existing > 0, System.currentTimeMillis() - t0);
      }
      boolean append = false;
      if (existing > 0) {
        if (code == 206) append = true;
        else existing = 0;  // 服务器忽略 Range，只能从头写
      }
      check(h);
      // getHeaderFieldLong 为 API 24+，minSdk 23 需手工解析，避免低版本 NoSuchMethodError
      long expected = -1L;
      String cl = h.getHeaderField("Content-Length");
      if (cl != null) {
        try { expected = Long.parseLong(cl.trim()); } catch (NumberFormatException ignore) { }
      }
      InputStream in = h.getInputStream();
      if (in == null) throw new IOException("空响应：" + url);

      long budgetMs = Math.max(30000L, Core.cfgInt(cfg, "分片总超时", 180) * 1000L);
      long deadline = t0 + budgetMs;
      FileOutputStream out = new FileOutputStream(dest, append);
      byte[] buf = new byte[32768];
      long total = 0;
      int n;
      try {
        while ((n = in.read(buf)) > 0) {
          if (cancel != null && cancel.isCancelled()) throw new IOException("已停止");
          out.write(buf, 0, n);
          total += n;
          if (System.currentTimeMillis() > deadline)
            throw new SocketTimeoutException("分片总时限 " + (budgetMs / 1000) + "s 已到，已缓存 "
                + (existing + total) + " 字节，稍后续传");
        }
        out.flush();
      } finally {
        try { in.close(); } catch (Exception ignore) {}
        try { out.close(); } catch (Exception ignore) {}
      }
      if (expected > 0 && total < expected)
        throw new IOException("传输不完整（" + total + "/" + expected + " 字节），稍后续传");
      return new SegmentResult(existing + total, existing > 0, System.currentTimeMillis() - t0);
    } finally { try { h.disconnect(); } catch (Exception ignore) {} }
  }

  /** 兼容 V1 调用点：内部走 V2 分片实现，但返回值仍为写入字节数 */
  public static long fetchToFile(Context c, String url, Map<String, String> cfg,
                                 String range, File dest, Cancel cancel) throws IOException {
    return fetchSegment(c, url, cfg, range, dest, cancel).bytes;
  }

  public static byte[] fetchBytes(Context c, String url, Map<String, String> cfg,
                                  String range, Cancel cancel) throws IOException {
    File tmp = File.createTempFile("m3u8_", ".bin", c.getCacheDir());
    try {
      fetchSegment(c, url, cfg, range, tmp, cancel);
      return Store.readAll(c, tmp.getAbsolutePath());
    } finally { tmp.delete(); }
  }

  public static String fetchText(Context c, String url, Map<String, String> cfg,
                                 Cancel cancel) throws IOException {
    byte[] b = fetchBytes(c, url, cfg, null, cancel);
    return Store.decodeText(b);
  }

  /** 读取源（网络或本地），返回播放列表文本；本地清单的相对引用改写为 SAF URI */
  public static String readSourceText(Context c, String src, Map<String, String> cfg,
                                      Cancel cancel) throws IOException {
    if (Core.isNetwork(src)) return fetchText(c, src, cfg, cancel);
    return localize(Store.readText(c, src), src);
  }

  private static boolean absoluteRef(String s) {
    return s.matches("^(?i)(https?|ftp|file|content|data)://.*") || s.startsWith("/");
  }

  /** 把本地 m3u8 里的相对分片行 / KEY / MAP URI 改写为可读取的 content:// 或文件路径 */
  private static String localize(String text, String base) {
    if (base == null || base.isEmpty()) return text;
    String[] lines = text.split("\n", -1);
    StringBuilder out = new StringBuilder();
    for (int i = 0; i < lines.length; i++) {
      String line = lines[i];
      String s = line.trim();
      if (i > 0) out.append('\n');
      if (s.isEmpty()) { out.append(line); continue; }
      if (s.charAt(0) == '#') { out.append(rewriteUris(line, base)); continue; }
      out.append(absoluteRef(s) ? line : Store.resolveLocalRef(base, s));
    }
    return out.toString();
  }

  private static String rewriteUris(String line, String base) {
    int idx = 0;
    StringBuilder b = new StringBuilder();
    String upper = line.toUpperCase(java.util.Locale.US);
    while ((idx = upper.indexOf("URI=", idx)) >= 0) {
      b.append(line, 0, idx + 4);
      int start = idx + 4;
      boolean quoted = start < line.length() && line.charAt(start) == '"';
      int from = quoted ? start + 1 : start;
      int to = from;
      while (to < line.length() && line.charAt(to) != (quoted ? '"' : ',')) to++;
      String v = line.substring(from, Math.min(to, line.length()));
      String rep = absoluteRef(v) ? v : Store.resolveLocalRef(base, v);
      b.append(quoted ? "\"" + rep + "\"" : rep);
      int after = Math.min(to + (quoted ? 1 : 0), line.length());
      b.append(line, after, line.length());
      return b.toString();   // 一行仅一处 URI（HLS 规范）
    }
    return line;
  }

  /** 合并缓存分片到单一私有临时文件（② 合并，流式追加，不占内存） */
  public static long mergeFiles(Context c, String taskId, int count, boolean hasMap,
                                File initFile, File out, Cancel cancel) throws IOException {
    FileOutputStream outStream = new FileOutputStream(out);
    long total = 0;
    try {
      if (hasMap && initFile != null && initFile.exists()) total += append(initFile, outStream, cancel);
      for (int i = 0; i < count; i++) {
        if (cancel != null && cancel.isCancelled()) throw new IOException("已停止");
        File f = Store.segFile(c, taskId, i);
        if (f.exists()) total += append(f, outStream, cancel);
      }
      outStream.flush();
    } finally { try { outStream.close(); } catch (Exception ignore) {} }
    return total;
  }

  private static long append(File f, OutputStream out, Cancel cancel) throws IOException {
    InputStream in = new FileInputStream(f);
    byte[] buf = new byte[65536];
    long n = 0; int k;
    try {
      while ((k = in.read(buf)) > 0) {
        if (cancel != null && cancel.isCancelled()) throw new IOException("已停止");
        out.write(buf, 0, k); n += k;
      }
    } finally { try { in.close(); } catch (Exception ignore) {} }
    return n;
  }

  public static String mimeOf(String ext) {
    return ".mp4".equals(ext) ? "video/mp4" : "video/mp2t";
  }
}
