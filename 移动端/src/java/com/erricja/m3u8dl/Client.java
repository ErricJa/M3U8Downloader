package com.erricja.m3u8dl;

/* ===========================================================================
 * M3U8 批量下载器 · 安卓版  版本：V3  ——  统一网络客户端（ClientBuilder 模型）
 *
 * 参考 M3U8Loader_1.3.177 / ru.yourok.dwl.client：
 *   - ClientBuilder.new(uri)：按 scheme 分派 http(s) / content / file 三种 Client，
 *     对上层暴露统一的 connect(pos) / read(buf) / size() / close() 接口。
 *   - Http：手工跟随 301/302/303/307/308 重定向（最多 5 次，可跨主机），
 *     每次重定向都重新施加 UA / Referer / 自定义请求头；解析 Content-Range
 *     得到资源总长度；Accept-Ranges:none 表示服务器忽略 Range，须从头写。
 *   - Http.read：循环填充缓冲区到半满，减少慢链路小包读次数。
 *   - gzip：Accept-Encoding: gzip 时用 GZIPInputStream 解压（V3 新增）。
 *   - 逐连接自签证书放宽（IP 直连 HTTPS），不再污染全局默认工厂。
 *   - probe()：HEAD 预探测分片大小，失败回退 GET 只读响应头后立刻关闭，
 *     用于 V3 的「预探测分片尺寸 → 预分配正片 → 偏移直写」。
 *
 * 与 V2 的差异：V2 的 Net 用 HttpURLConnection 自动重定向、每分片写独立
 * 缓存文件；本类把「连接」抽象为可续传的 Source，供 Worker 直接按偏移写入
 * 最终文件，且重定向后的最终主机地址可被上层读取用于后续请求。
 * ========================================================================= */
import android.content.Context;
import android.net.Uri;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.Locale;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

public final class Client {
  private Client() {}

  public static final String DWL_UA = "DWL/1.1.0 (Android)";
  public static final int MAX_REDIRECT = 5;

  /** 连接结果：总长度 / 本次响应体长度 / Range 支持 / 最终 URL / 是否被强制从头 */
  public static final class Reply {
    public long total = -1;
    public long body = -1;
    public boolean ranges = true;
    public boolean restarted = false;
    public String finalUrl = "";
    public int code;
  }

  /** 参考 ru.yourok.dwl.client.Client 接口 */
  public interface Source {
    Reply connect(long pos) throws IOException;
    int read(byte[] b) throws IOException;
    long total();
    String finalUrl();
    boolean ranges();
    void close();
  }

  /** ClientBuilder：按 scheme 分派三种 Client */
  public static Source open(Context c, String url, Map<String, String> cfg, String referer) {
    String s = String.valueOf(url).toLowerCase(Locale.US);
    if (s.startsWith("http://") || s.startsWith("https://"))
      return new HttpSource(url, cfg, referer);
    if (s.startsWith("content://"))
      return new ContentSource(c, url);
    return new FileSource(url);
  }

  /** 预探测资源大小（HEAD 优先；不支持 HEAD 时 GET 只读响应头立即关闭） */
  public static long probe(Context c, String url, Map<String, String> cfg,
                           String referer) throws IOException {
    if (!Core.isNetwork(url)) {
      if (url != null && url.toLowerCase(Locale.US).startsWith("content://")) {
        InputStream in = c.getContentResolver().openInputStream(Uri.parse(url));
        if (in == null) return -1;
        try { return in.available(); } finally { try { in.close(); } catch (Exception ignore) {} }
      }
      String p = url == null ? "" : url;
      if (p.startsWith("file://")) p = Uri.parse(p).getPath();
      File f = new File(p == null ? "" : p);
      return f.isFile() ? f.length() : -1;
    }
    HttpSource hs = new HttpSource(url, cfg, referer);
    try {
      long n = hs.headSize();
      if (n > 0) return n;
      Reply r = hs.connect(0);
      hs.close();
      return r.total;
    } catch (IOException e) {
      hs.close();
      throw e;
    }
  }

  /* --------------------------------------------------------------- SSL 放宽 */
  private static volatile SSLSocketFactory relaxed = null;
  private static volatile boolean relaxedReady = false;
  private static final HostnameVerifier ANY_HOST = new HostnameVerifier() {
    public boolean verify(String host, SSLSession s) { return true; }
  };

  private static synchronized SSLSocketFactory relaxedFactory() {
    if (relaxedReady) return relaxed;
    try {
      TrustManager[] tm = new TrustManager[]{ new X509TrustManager() {
        public void checkClientTrusted(X509Certificate[] c, String a) {}
        public void checkServerTrusted(X509Certificate[] c, String a) {}
        public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
      }};
      SSLContext sc = SSLContext.getInstance("TLS");
      sc.init(null, tm, new SecureRandom());
      relaxed = sc.getSocketFactory();
    } catch (Exception e) { relaxed = null; }
    relaxedReady = true;
    return relaxed;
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

  /* ------------------------------------------------------------ HTTP Client */
  public static final class HttpSource implements Source {
    private String cur;
    private final Map<String, String> cfg;
    private final String referer;
    private HttpURLConnection h;
    private InputStream in;
    private Reply reply = new Reply();

    public HttpSource(String url, Map<String, String> cfg, String referer) {
      this.cur = url;
      this.cfg = cfg;
      this.referer = referer == null ? "" : referer;
    }

    private HttpURLConnection build(String url, long pos, String method) throws IOException {
      String tgt = url;
      String px = Core.cfg(cfg, "代理", "");
      if (!px.isEmpty() && px.contains("{url}"))
        tgt = px.replace("{url}", java.net.URLEncoder.encode(url, "UTF-8"));
      Proxy p = proxyOf(cfg);
      HttpURLConnection c = (HttpURLConnection) (p == null
          ? new URL(tgt).openConnection() : new URL(tgt).openConnection(p));
      c.setRequestMethod(method);
      c.setConnectTimeout(Math.max(5, Core.cfgInt(cfg, "连接超时", 20)) * 1000);
      c.setReadTimeout(Math.max(10, Core.cfgInt(cfg, "超时秒数", 45)) * 1000);
      c.setInstanceFollowRedirects(false);   // V3：手工跟随，可跨主机且保留自定义头
      c.setUseCaches(false);
      if (c instanceof HttpsURLConnection && Core.cfgOn(cfg, "允许自签证书")) {
        HttpsURLConnection hs = (HttpsURLConnection) c;
        SSLSocketFactory sf = relaxedFactory();
        if (sf != null) { hs.setSSLSocketFactory(sf); hs.setHostnameVerifier(ANY_HOST); }
      }
      String ua = Core.cfg(cfg, "浏览器标识", "");
      c.setRequestProperty("User-Agent", ua.isEmpty() ? Net.BROWSER_UA : ua);
      c.setRequestProperty("UserAgent", DWL_UA);         // 参考程序同名头
      c.setRequestProperty("Accept", "*/*");
      c.setRequestProperty("Accept-Encoding", "gzip");   // V3：由 GZIPInputStream 解压
      c.setRequestProperty("Connection", "close");        // 避开移动网络半开连接池
      if (!referer.isEmpty()) c.setRequestProperty("Referer", referer);
      String hs = Core.cfg(cfg, "请求头", "");
      if (!hs.isEmpty()) {
        String[] pairs = hs.split("\\|");
        for (String pair : pairs) {
          int i = pair.indexOf(':');
          if (i > 0) c.setRequestProperty(pair.substring(0, i).trim(), pair.substring(i + 1).trim());
        }
      }
      if (pos > 0 && Core.cfgOn(cfg, "断点续传"))
        c.setRequestProperty("Range", "bytes=" + pos + "-");
      return c;
    }

    /** HEAD 探测：只读 Content-Length / Content-Range，不下载响应体 */
    public long headSize() throws IOException {
      for (int i = 0; i <= MAX_REDIRECT; i++) {
        HttpURLConnection c = build(cur, 0, "HEAD");
        int code = c.getResponseCode();
        if (isRedirect(code)) {
          String loc = c.getHeaderField("Location");
          c.disconnect();
          if (loc == null || loc.isEmpty()) throw new IOException("重定向缺少 Location");
          cur = new URL(new URL(cur), loc).toString();
          continue;
        }
        if (code == 200 || code == 206) {
          long n = parseTotal(c);
          c.disconnect();
          return n;
        }
        c.disconnect();
        return -1;
      }
      throw new IOException("too many redirects");
    }

    private static boolean isRedirect(int code) {
      return code == 301 || code == 302 || code == 303 || code == 307 || code == 308;
    }

    private static long parseTotal(HttpURLConnection c) {
      String cr = c.getHeaderField("Content-Range");
      if (cr != null && cr.lastIndexOf('/') >= 0) {
        try {
          long v = Long.parseLong(cr.substring(cr.lastIndexOf('/') + 1).trim());
          if (v > 0) return v;
        } catch (NumberFormatException ignore) {}
      }
      String cl = c.getHeaderField("Content-Length");
      if (cl != null) {
        try { return Long.parseLong(cl.trim()); } catch (NumberFormatException ignore) {}
      }
      return -1;
    }

    public Reply connect(long pos) throws IOException {
      for (int i = 0; i <= MAX_REDIRECT; i++) {
        h = build(cur, pos, "GET");
        int code = h.getResponseCode();
        if (isRedirect(code)) {
          String loc = h.getHeaderField("Location");
          h.disconnect(); h = null;
          if (loc == null || loc.isEmpty()) throw new IOException("重定向缺少 Location");
          cur = new URL(new URL(cur), loc).toString();
          continue;
        }
        if (code == 416) {  // Range 越界：资源已完整
          Reply done = new Reply();
          done.code = 416; done.total = pos; done.body = 0;
          done.finalUrl = cur; done.ranges = true;
          reply = done;
          h.disconnect(); h = null;
          return done;
        }
        if (code != 200 && code != 206)
          throw new IOException("HTTP " + code + " " + String.valueOf(h.getResponseMessage()));

        Reply r = new Reply();
        r.code = code;
        r.total = parseTotal(h);
        r.body = r.total;
        String ar = h.getHeaderField("Accept-Ranges");
        r.ranges = !"none".equalsIgnoreCase(String.valueOf(ar));
        r.restarted = (pos > 0 && code != 206);   // 服务器忽略 Range → 从头写
        r.finalUrl = h.getURL().toString();
        reply = r;
        in = h.getInputStream();
        if (in == null) throw new IOException("空响应：" + cur);
        if ("gzip".equalsIgnoreCase(String.valueOf(h.getContentEncoding())))
          in = new GZIPInputStream(in);
        return r;
      }
      throw new IOException("too many redirects");
    }

    /** 参考 Http.read：循环填充到半满，减少慢链路小包读次数 */
    public int read(byte[] b) throws IOException {
      if (in == null) return -1;
      int n = in.read(b, 0, b.length);
      if (n <= 0) return n;
      int size = n;
      while (size < b.length / 2) {
        int k = in.read(b, size, b.length - size);
        if (k <= 0) break;
        size += k;
      }
      return size;
    }

    public long total() { return reply.total; }
    public String finalUrl() { return reply.finalUrl.isEmpty() ? cur : reply.finalUrl; }
    public boolean ranges() { return reply.ranges; }

    public void close() {
      try { if (in != null) in.close(); } catch (Exception ignore) {}
      try { if (h != null) h.disconnect(); } catch (Exception ignore) {}
      in = null; h = null;
    }
  }

  /* --------------------------------------------------------- content:// 源 */
  public static final class ContentSource implements Source {
    private final Context ctx;
    private final String url;
    private InputStream in;
    private long total = -1;
    private Reply reply = new Reply();

    public ContentSource(Context c, String url) { ctx = c; this.url = url; }

    public Reply connect(long pos) throws IOException {
      in = ctx.getContentResolver().openInputStream(Uri.parse(url));
      if (in == null) throw new IOException("无法打开 " + url);
      if (pos > 0) {
        long left = pos;
        while (left > 0) {
          long k = in.skip(left);
          if (k <= 0) break;
          left -= k;
        }
      }
      long avail = in.available();
      Reply r = new Reply();
      r.code = 200; r.total = pos + avail; r.body = avail;
      r.finalUrl = url; r.ranges = false; r.restarted = false;
      reply = r; total = r.total;
      return r;
    }
    public int read(byte[] b) throws IOException { return in == null ? -1 : in.read(b, 0, b.length); }
    public long total() { return total; }
    public String finalUrl() { return url; }
    public boolean ranges() { return true; }
    public void close() { try { if (in != null) in.close(); } catch (Exception ignore) {} in = null; }
  }

  /* ------------------------------------------------------------- 本地文件源 */
  public static final class FileSource implements Source {
    private final String url;
    private RandomAccessFile raf;
    private long total = -1;

    public FileSource(String url) { this.url = url; }

    public Reply connect(long pos) throws IOException {
      String p = url;
      if (p.startsWith("file://")) p = Uri.parse(p).getPath();
      if (p == null) p = url;
      raf = new RandomAccessFile(new File(p), "r");
      long len = raf.length();
      if (pos > 0 && pos < len) raf.seek(pos);
      else pos = 0;
      Reply r = new Reply();
      r.code = 200; r.total = len; r.body = len - pos;
      r.finalUrl = url; r.ranges = true;
      total = len;
      return r;
    }
    public int read(byte[] b) throws IOException { return raf == null ? -1 : raf.read(b, 0, b.length); }
    public long total() { return total; }
    public String finalUrl() { return url; }
    public boolean ranges() { return true; }
    public void close() { try { if (raf != null) raf.close(); } catch (Exception ignore) {} raf = null; }
  }
}
