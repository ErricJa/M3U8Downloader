package com.erricja.m3u8dl;

/* ===========================================================================
 * M3U8 批量下载器 · 安卓版  版本：V3  ——  HLS 播放列表解析（无 Android 依赖）
 *
 * 复刻桌面端 V10 的探测层：master 自动选最高 SDR 配置、子播放列表下探、
 * AES-128 密钥、fMP4/CMAF #EXT-X-MAP、BYTERANGE、外挂字幕、僵尸直播提前判失败。
 * ========================================================================= */
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class Hls {
  private Hls() {}

  private static final String[] PLAYABLE = {
    "h264", "hevc", "h265", "avc1", "hvc1", "av01", "av1", "vp09", "vp9"
  };

  public static class Key {
    public String method = "NONE";
    public String uri = "";
    public String iv = "";
  }

  public static class Segment {
    public int index;
    public String url = "";
    public double duration = 0;
    public long seq = 0;
    public Key key;
    public String range = "";      // "length@start" 或 "length"
  }

  public static class Variant {
    public String url = "";
    public long bandwidth = 0;
    public int width = 0, height = 0;
    public String codecs = "";
    public String videoRange = "SDR";
    public String audio = "";
    public String subtitles = "";
  }

  public static class Subtitle {
    public String url = "", lang = "", name = "";
  }

  public static class Playlist {
    public boolean valid = false;
    public boolean isMaster = false;
    public boolean isVod = false;
    public boolean hasMap = false;
    public boolean liveLike = false;
    public String mapUrl = "";
    public String mapRange = "";
    public String problem = "";
    public String detail = "";
    public String codec = "unknown";
    public long mediaSequence = 0;
    public double targetDuration = 0;
    public List<Segment> segments = new ArrayList<Segment>();
    public List<Variant> variants = new ArrayList<Variant>();
    public List<Subtitle> subtitles = new ArrayList<Subtitle>();
  }

  /* ------------------------------------------------------------ 属性解析 */

  /** 解析 KEY=value,KEY="a,b" 形式的属性行（引号内逗号不切分） */
  public static Map<String, String> attrs(String line) {
    Map<String, String> m = new LinkedHashMap<String, String>();
    int colon = line.indexOf(':');
    String s = colon >= 0 ? line.substring(colon + 1) : line;
    int i = 0, n = s.length();
    while (i < n) {
      while (i < n && (s.charAt(i) == ',' || s.charAt(i) == ' ')) i++;
      int eq = s.indexOf('=', i);
      if (eq < 0) break;
      String k = s.substring(i, eq).trim().toUpperCase(Locale.US);
      i = eq + 1;
      String v;
      if (i < n && s.charAt(i) == '"') {
        i++;
        int end = s.indexOf('"', i);
        if (end < 0) end = n;
        v = s.substring(i, end);
        i = Math.min(end + 1, n);
      } else {
        int end = i;
        while (end < n && s.charAt(end) != ',') end++;
        v = s.substring(i, end).trim();
        i = end;
      }
      if (!k.isEmpty()) m.put(k, v);
      while (i < n && s.charAt(i) != ',') i++;
    }
    return m;
  }

  public static String attr(Map<String, String> m, String key) {
    String v = m.get(key.toUpperCase(Locale.US));
    return v == null ? "" : v;
  }

  private static long longOf(String s, long fallback) {
    try { return Long.parseLong(s.replaceAll("[^0-9]", "")); } catch (Exception e) { return fallback; }
  }
  private static double doubleOf(String s, double fallback) {
    try { return Double.parseDouble(s.trim()); } catch (Exception e) { return fallback; }
  }

  /* -------------------------------------------------------------- URL 拼接 */

  /** V3：默认让相对分片继承 base 的 query 鉴权参数（参考 Util.concatUriList） */
  public static boolean inheritQueryFromBase = true;

  /** 相对 URL 解析（不依赖 android.net.Uri，可在标准 JVM 单测） */
  public static String resolveUrl(String base, String ref) {
    return resolveUrl(base, ref, false);   // 兼容 V2 旧语义
  }

  public static String resolveUrl(String base, String ref, boolean inheritQuery) {
    if (inheritQuery) return Core.concatUriList(base, ref);
    String r = String.valueOf(ref == null ? "" : ref).trim();
    String b = String.valueOf(base == null ? "" : base).trim();
    if (r.isEmpty()) return b;
    if (r.matches("^(?i)(https?|ftp|file|content)://.*")) return r;
    if (r.startsWith("//")) {
      int p = b.indexOf("://");
      return p < 0 ? r : b.substring(0, p + 1) + r;
    }
    if (r.startsWith("?")) {
      int q = b.indexOf('?');
      return (q < 0 ? b : b.substring(0, q)) + r;
    }
    int scheme = b.indexOf("://");
    if (scheme < 0) return joinPath(b, r);
    String head = b.substring(0, scheme + 3);
    String rest = b.substring(scheme + 3);
    int slash = rest.indexOf('/');
    String authority = slash < 0 ? rest : rest.substring(0, slash);
    String path = slash < 0 ? "/" : rest.substring(slash);
    int q = path.indexOf('?');
    String query = "";
    if (q >= 0) { query = ""; path = path.substring(0, q); }  // 相对分片不继承 query
    if (r.startsWith("/")) return head + authority + normalizePath(r);
    int cut = path.lastIndexOf('/');
    String dir = cut >= 0 ? path.substring(0, cut + 1) : "/";
    return head + authority + normalizePath(dir + r) + query;
  }

  private static String joinPath(String base, String ref) {
    String p = base.replace('\\', '/');
    int cut = p.lastIndexOf('/');
    return (cut >= 0 ? p.substring(0, cut + 1) : "") + ref;
  }

  /** 规范化 . / .. 路径段 */
  public static String normalizePath(String path) {
    boolean absolute = path.startsWith("/");
    String[] parts = path.replace('\\', '/').split("/");
    List<String> out = new ArrayList<String>();
    for (int i = 0; i < parts.length; i++) {
      String p = parts[i];
      if (p.isEmpty() || ".".equals(p)) continue;
      if ("..".equals(p)) { if (!out.isEmpty()) out.remove(out.size() - 1); continue; }
      out.add(p);
    }
    StringBuilder b = new StringBuilder(absolute ? "/" : "");
    for (int i = 0; i < out.size(); i++) {
      if (i > 0) b.append('/');
      b.append(out.get(i));
    }
    return b.toString();
  }

  /* ------------------------------------------------------------ 主解析入口 */

  public static Playlist parse(String text, String baseUrl) {
    Playlist p = new Playlist();
    String[] lines = String.valueOf(text == null ? "" : text).split("\\r\\n|\\n|\\r");
    Variant pendingVariant = null;
    Key currentKey = null;
    String pendingRange = "";
    double pendingDur = 0;
    int nextIndex = 0;

    for (int i = 0; i < lines.length; i++) {
      String line = lines[i].trim();
      if (line.isEmpty()) continue;

      if (line.startsWith("#EXTM3U")) { p.valid = true; continue; }
      if (line.startsWith("#EXT-X-STREAM-INF")) {
        p.isMaster = true;
        Map<String, String> a = attrs(line);
        Variant v = new Variant();
        v.bandwidth = longOf(attr(a, "BANDWIDTH"), 0);
        String res = attr(a, "RESOLUTION");
        int x = res.toLowerCase(Locale.US).indexOf('x');
        if (x > 0) {
          v.width = (int) longOf(res.substring(0, x), 0);
          v.height = (int) longOf(res.substring(x + 1), 0);
        }
        v.codecs = attr(a, "CODECS");
        String vr = attr(a, "VIDEO-RANGE");
        v.videoRange = vr.isEmpty() ? "SDR" : vr.toUpperCase(Locale.US);
        v.audio = attr(a, "AUDIO");
        v.subtitles = attr(a, "SUBTITLES");
        pendingVariant = v;
        continue;
      }
      if (line.startsWith("#EXT-X-MEDIA:")) {
        Map<String, String> a = attrs(line);
        if ("SUBTITLES".equalsIgnoreCase(attr(a, "TYPE")) && !attr(a, "URI").isEmpty()) {
          Subtitle s = new Subtitle();
          s.url = resolveUrl(baseUrl, attr(a, "URI"), inheritQueryFromBase);
          s.lang = attr(a, "LANGUAGE");
          s.name = attr(a, "NAME");
          p.subtitles.add(s);
        }
        continue;
      }
      if (line.startsWith("#EXT-X-KEY")) {
        Map<String, String> a = attrs(line);
        Key k = new Key();
        k.method = attr(a, "METHOD").toUpperCase(Locale.US);
        k.uri = attr(a, "URI").isEmpty() ? "" : resolveUrl(baseUrl, attr(a, "URI"), inheritQueryFromBase);
        k.iv = attr(a, "IV");
        currentKey = "NONE".equals(k.method) ? null : k;
        continue;
      }
      if (line.startsWith("#EXT-X-MAP")) {
        Map<String, String> a = attrs(line);
        p.hasMap = true;
        p.mapUrl = attr(a, "URI").isEmpty() ? "" : resolveUrl(baseUrl, attr(a, "URI"), inheritQueryFromBase);
        p.mapRange = attr(a, "BYTERANGE");
        continue;
      }
      if (line.startsWith("#EXT-X-BYTERANGE")) {
        int c = line.indexOf(':');
        pendingRange = c >= 0 ? line.substring(c + 1).trim() : "";
        continue;
      }
      if (line.startsWith("#EXT-X-MEDIA-SEQUENCE")) {
        int c = line.indexOf(':');
        p.mediaSequence = longOf(c >= 0 ? line.substring(c + 1) : "", 0);
        continue;
      }
      if (line.startsWith("#EXTINF")) {
        int c = line.indexOf(':');
        String v = c >= 0 ? line.substring(c + 1) : "";
        int comma = v.indexOf(',');
        pendingDur = doubleOf(comma >= 0 ? v.substring(0, comma) : v, 0);
        continue;
      }
      if (line.startsWith("#EXT-X-ENDLIST")) { p.isVod = true; continue; }
      if (line.startsWith("#EXT-X-PLAYLIST-TYPE") && line.toUpperCase(Locale.US).contains("VOD")) {
        p.isVod = true; continue;
      }
      if (line.startsWith("#EXT-X-TARGETDURATION")) {
        int c = line.indexOf(':');
        p.targetDuration = doubleOf(c >= 0 ? line.substring(c + 1) : "", 0);
        continue;
      }
      if (line.charAt(0) == '#') continue;   // 其他标签忽略

      if (pendingVariant != null) {
        pendingVariant.url = resolveUrl(baseUrl, line, inheritQueryFromBase);
        p.variants.add(pendingVariant);
        pendingVariant = null;
        continue;
      }
      Segment s = new Segment();
      s.index = nextIndex++;
      s.url = resolveUrl(baseUrl, line, inheritQueryFromBase);
      s.duration = pendingDur;
      s.seq = p.mediaSequence + s.index;
      s.key = currentKey;
      s.range = pendingRange;
      p.segments.add(s);
      pendingRange = "";
      pendingDur = 0;
    }

    p.detail = p.segments.size() + " 个分片" + (p.hasMap ? "（fMP4/CMAF）" : "");
    Variant chosen = best(p);
    List<Variant> codecPool = new ArrayList<Variant>();
    if (chosen != null) codecPool.add(chosen); else codecPool.addAll(p.variants);
    p.codec = codecOf(codecPool);
    p.liveLike = !p.isVod && p.segments.size() <= 3;
    p.problem = problem(p);
    return p;
  }

  private static String codecOf(List<Variant> vs) {
    String best = "";
    long bw = -1;
    for (Variant v : vs) {
      if (v.bandwidth > bw) { bw = v.bandwidth; best = v.codecs; }
    }
    if (best.isEmpty()) return "unknown";
    String low = best.toLowerCase(Locale.US);
    for (int i = 0; i < PLAYABLE.length; i++) if (low.contains(PLAYABLE[i])) return PLAYABLE[i];
    return "unknown";
  }

  /** 提前判失败：桌面端 V10 的探测层规则 */
  public static String problem(Playlist p) {
    if (!p.valid) return "不是有效的 m3u8（缺少 #EXTM3U）";
    if (p.isMaster) {
      if (p.variants.isEmpty()) return "master 无可用子播放列表（0 个 variant）";
      return "";
    }
    if (p.segments.isEmpty()) return "播放列表总分片数为 0（失效直播流或空列表）";
    if (!p.isVod) return "不支持直播流（播放列表缺少 #EXT-X-ENDLIST / PLAYLIST-TYPE:VOD）";
    if (p.hasMap && p.mapUrl.isEmpty()) return "#EXT-X-MAP 缺少 URI（无法取得 fMP4 init 分片）";
    for (Segment s : p.segments) {
      if (s.key != null && !"AES-128".equals(s.key.method))
        return "不支持的加密方式 " + s.key.method + "（安卓版仅支持 AES-128）";
    }
    return "";
  }

  /** master 自动选最高 SDR 配置：优先 SDR、按带宽降序、同带宽按分辨率 */
  public static Variant best(Playlist p) {
    if (p == null || p.variants.isEmpty()) return null;
    List<Variant> pool = new ArrayList<Variant>();
    for (Variant v : p.variants) {
      if ("SDR".equalsIgnoreCase(v.videoRange)) pool.add(v);
    }
    if (pool.isEmpty()) pool.addAll(p.variants);
    Variant best = pool.get(0);
    for (int i = 1; i < pool.size(); i++) {
      Variant v = pool.get(i);
      if (v.bandwidth > best.bandwidth
          || (v.bandwidth == best.bandwidth && (long) v.width * v.height > (long) best.width * best.height))
        best = v;
    }
    return best;
  }

  /** #EXT-X-BYTERANGE: length@start → [offset, length]；无 @ 时按上一次末尾续接 */
  public static long[] rangeOf(String spec, long previousEnd) {
    long[] out = new long[]{previousEnd, 0};
    if (spec == null || spec.trim().isEmpty()) return out;
    String[] a = spec.trim().split("@");
    long len = longOf(a[0], 0);
    long start = a.length > 1 ? longOf(a[1], previousEnd) : previousEnd;
    return new long[]{start, len};
  }

  /** HLS AES-128 缺省 IV：media sequence 的大端 128 位 */
  public static byte[] aesIv(String hex, long seq) {
    byte[] iv = new byte[16];
    if (hex != null && !hex.trim().isEmpty()) {
      String h = hex.replaceFirst("(?i)^0x", "").replaceAll("[^0-9a-fA-F]", "");
      for (int i = 0; i < 16 && i * 2 + 1 < h.length(); i++)
        iv[i] = (byte) Integer.parseInt(h.substring(i * 2, i * 2 + 2), 16);
      return iv;
    }
    long v = seq & 0xFFFFFFFFL;
    iv[12] = (byte) ((v >>> 24) & 255); iv[13] = (byte) ((v >>> 16) & 255);
    iv[14] = (byte) ((v >>> 8) & 255);  iv[15] = (byte) (v & 255);
    return iv;
  }
}
