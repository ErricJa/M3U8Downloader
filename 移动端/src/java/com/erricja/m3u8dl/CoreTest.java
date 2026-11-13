/* ===========================================================================
 * M3U8 批量下载器 · 安卓版  版本：V3  ——  纯逻辑单元测试（标准 JDK，无需 Android）
 * 运行：javac -encoding UTF-8 -d out Core.java Hls.java CoreTest.java && java -cp out CoreTest
 * ========================================================================= */
import com.erricja.m3u8dl.Core;
import com.erricja.m3u8dl.Hls;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public class CoreTest {
  static int pass = 0, fail = 0;

  static void eq(String name, Object got, Object want) {
    boolean ok = (want == null && got == null) || (want != null && want.equals(got));
    if (ok) pass++;
    else { fail++; System.out.println("FAIL " + name + "\n   got  =" + got + "\n   want =" + want); }
  }
  static void ok(String name, boolean v) { eq(name, v, true); }
  static void has(String name, String s, String part) { ok(name + " contains " + part, s != null && s.contains(part)); }

  public static void main(String[] args) {
    System.out.println("=== M3U8 Downloader Android V3 · CoreTest ===");

    /* ---- 配置：桌面端 config.txt 原文（含 Base64 值） ---- */
    String desktopCfg = "程序路径=Tl9tM3U4REwtQ0xJX3YzLjAuMi5leGU=;"
      + "保存路径=QzpcVXNlcnNc6Im+5Yqb5YWLXFZpZGVvcw==;代理=;请求头=;"
      + "删除临时文件=0;MP4混流边下边看=0;二进制合并=0;仅解析模式=0;不写入日期=0;"
      + "最大线程=32;最小线程=16;重试次数=15;超时秒数=10;停止速度=0;最大速度=0;"
      + "不合并=0;不使用系统代理=0;仅合并音频=0";
    Map<String, String> c = Core.parseConfig(desktopCfg);
    eq("C01 Base64 程序路径", c.get("程序路径"), "N_m3u8DL-CLI_v3.0.2.exe");
    has("C02 Base64 保存路径(GBK)", c.get("保存路径"), "Videos");
    eq("C03 最大线程", c.get("最大线程"), "32");
    eq("C04 安卓扩展键默认", Core.cfg(c, "允许自签证书", ""), "1");
    eq("C05 安卓并发默认", Core.defaultConfig().get("最大线程"), "4");
    eq("C06 安卓超时默认", Core.defaultConfig().get("超时秒数"), "45");
    String ser = Core.serializeConfig(c);
    ok("C07 序列化可回读", Core.parseConfig(ser).get("最大线程").equals("32"));
    ok("C08 配置键数（22 + V2 6 + V3 5）", Core.CONFIG_KEYS.length == 33);
    eq("C09 cfgInt 容错", Core.cfgInt(c, "超时秒数", 99), 10);
    eq("C10 cfgInt 非法回退", Core.cfgInt(c, "不存在", 7), 7);
    ok("C11 cfgOn", Core.cfgOn(Core.defaultConfig(), "TS转MP4"));

    /* ---- 字符串与命名 ---- */
    eq("N01 成对双引号", Core.stripQuotes("\"D:/a.m3u8\""), "D:/a.m3u8");
    eq("N02 中文书名号", Core.stripQuotes("「第一集」"), "第一集");
    eq("N03 零散引号", Core.stripQuotes("'a.m3u8'"), "a.m3u8");
    eq("N04 非法字符", Core.safeName("a/b:c*d?e", ""), "a_b_c_d_e");
    eq("N05 去扩展名", Core.cleanTitle("\"上集.mp4\""), "上集");
    eq("N06 保留非视频扩展名", Core.cleanTitle("报告.v2.txt"), "报告.v2.txt");
    eq("N07 域名 URL 推导", Core.titleFromSource("https://x/", 3), "x");
    eq("N07b 空地址回退序号", Core.titleFromSource("", 3), "video_03");
    eq("N08 URL 推导标题", Core.titleFromSource("https://x/a/try.m3u8?uid=1", 1), "try");
    eq("N09 本地推导标题", Core.titleFromSource("/sdcard/Download/a.m3u8", 1), "a");
    ok("N10 网络判定", Core.isNetwork("HTTPS://x/a.m3u8"));
    ok("N11 content 判定", Core.isContent("content://com.android.providers.downloads.documents/document/42"));
    eq("N12 normalizeSource 保留 query", Core.normalizeSource(" \"https://45.150.165.20/v/try.m3u8?uid=407885\" "),
        "https://45.150.165.20/v/try.m3u8?uid=407885");
    eq("N13 相对路径按清单目录", Core.resolveFromList("b.m3u8", "/sdcard/Download/list.txt"),
        "/sdcard/Download/b.m3u8");
    eq("N14 网络地址不拼目录", Core.resolveFromList("https://y/c.m3u8", "/sdcard/list.txt"),
        "https://y/c.m3u8");
    eq("N15 绝对路径原样", Core.resolveFromList("/sdcard/a.m3u8", "/x/list.txt"), "/sdcard/a.m3u8");

    /* ---- TXT 清单 V10 格式（用户实测的两条链接写法） ---- */
    String list =
      "唯美定拍 晓美镣铐秀 上集\n" +   // 注意：真实格式是奇数行地址；这里另测
      "https://45.150.165.20/vod1/public/videos/5d3661aa35de605a2a559677/try.m3u8?uid=407885\n" +
      "唯美定拍 晓美镣铐秀 上集\n" +
      "https://45.150.165.20/vod1/public/videos/5d3661aa35de605a2a559655/try.m3u8?uid=407885\n" +
      "唯美定拍 晓美镣铐秀 下集\n" +
      "\n" +
      "\"/sdcard/Download/我的视频\"\n";
    String proper =
      "https://45.150.165.20/vod1/public/videos/5d3661aa35de605a2a559677/try.m3u8?uid=407885\n" +
      "唯美定拍 晓美镣铐秀 上集\n" +
      "https://45.150.165.20/vod1/public/videos/5d3661aa35de605a2a559655/try.m3u8?uid=407885\n" +
      "唯美定拍 晓美镣铐秀 下集\n" +
      "\n" +
      "\"/sdcard/Download/我的视频\"\n";
    Core.ListResult r = Core.parseTaskFile(proper, "content://tree/list.txt");
    eq("T01 任务数", r.tasks.size(), 2);
    eq("T02 第 1 标题", r.tasks.get(0).title, "唯美定拍 晓美镣铐秀 上集");
    eq("T03 第 2 标题", r.tasks.get(1).title, "唯美定拍 晓美镣铐秀 下集");
    has("T04 上集地址保留 uid", r.tasks.get(0).src, "uid=407885");
    has("T05 下集地址保留 uid", r.tasks.get(1).src, "559655");
    eq("T06 保存目录读取", r.saveDir, "/sdcard/Download/我的视频");
    eq("T07 安卓忽略预设目录", Core.classifySaveDirForAndroid(r.saveDir, "/sdcard/Download"), "/sdcard/Download");
    String noDir = "https://x/a.m3u8\n第一集\nhttps://x/b.m3u8\n第二集\n";
    eq("T08 无隔断无目录", Core.parseTaskFile(noDir, "list.txt").saveDir, null);
    eq("T09 无隔断任务数", Core.parseTaskFile(noDir, "list.txt").tasks.size(), 2);
    String dup = "https://x/a.m3u8\nA\nhttps://x/a.m3u8\nB\n";
    eq("T10 批次内去重", Core.parseTaskFile(dup, "l.txt").tasks.size(), 1);
    eq("T11 去重计数", Core.parseTaskFile(dup, "l.txt").duplicates, 1);
    String odd = "https://x/a.m3u8\n";
    eq("T12 缺标题用默认", Core.parseTaskFile(odd, "l.txt").tasks.get(0).title, "a");
    String quoted = "\"https://x/a.m3u8\"\n\"第三集.ts\"\n\n\n\"E:/视频\"\n";
    eq("T13 引号标题去扩展名", Core.parseTaskFile(quoted, "l.txt").tasks.get(0).title, "第三集");
    eq("T14 隔断后多空行仍取首个非空", Core.parseTaskFile(quoted, "l.txt").saveDir, "E:/视频");
    try { Core.parseTaskFile("", "l.txt"); eq("T15 空清单", 0, 0); } catch (Exception e) { fail++; }
    eq("T16 相对地址按清单目录", Core.parseTaskFile("local.m3u8\n本地\n", "/sdcard/Download/l.txt").tasks.get(0).src,
        "/sdcard/Download/local.m3u8");
    ok("T17 清单异常不抛", Core.parseTaskFile("\n\n", "l.txt").tasks.isEmpty());

    /* ---- URL 解析 ---- */
    String base = "https://45.150.165.20/vod1/public/videos/abc/try.m3u8?uid=407885";
    eq("U01 同目录相对", Hls.resolveUrl(base, "seg0.ts"),
        "https://45.150.165.20/vod1/public/videos/abc/seg0.ts");
    eq("U02 上级目录", Hls.resolveUrl(base, "../hls/seg1.ts"),
        "https://45.150.165.20/vod1/public/videos/hls/seg1.ts");
    eq("U03 根路径", Hls.resolveUrl(base, "/key/enc.key"),
        "https://45.150.165.20/key/enc.key");
    eq("U04 绝对地址", Hls.resolveUrl(base, "http://cdn/x.ts"), "http://cdn/x.ts");
    eq("U05 协议相对", Hls.resolveUrl(base, "//cdn/x.ts"), "https://cdn/x.ts");
    eq("U06 分片自带 query", Hls.resolveUrl(base, "seg.ts?token=1"),
        "https://45.150.165.20/vod1/public/videos/abc/seg.ts?token=1");
    eq("U07 不继承父 query", Hls.resolveUrl(base, "seg.ts").contains("uid="), false);
    eq("U08 纯路径 base", Hls.resolveUrl("/sdcard/a/index.m3u8", "seg.ts"), "/sdcard/a/seg.ts");
    eq("U09 点段清理", Hls.normalizePath("/a/./b/../c.ts"), "/a/c.ts");

    /* ---- HLS 播放列表 ---- */
    String media =
      "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:10\n#EXT-X-MEDIA-SEQUENCE:5\n" +
      "#EXT-X-KEY:METHOD=AES-128,URI=\"../key/enc.key\",IV=0x00000000000000000000000000000001\n" +
      "#EXTINF:9.5,\nseg0.ts\n#EXTINF:10,\nseg1.ts\n" +
      "#EXT-X-ENDLIST\n";
    Hls.Playlist p = Hls.parse(media, base);
    ok("P01 valid", p.valid);
    ok("P02 非 master", !p.isMaster);
    eq("P03 分片数", p.segments.size(), 2);
    eq("P04 VOD", p.isVod, true);
    eq("P05 分片 0 URL（V3 继承 query）", p.segments.get(0).url, "https://45.150.165.20/vod1/public/videos/abc/seg0.ts?uid=407885");
    eq("P06 AES 方法", p.segments.get(0).key.method, "AES-128");
    eq("P07 密钥 URL（V3 继承 query）", p.segments.get(0).key.uri, "https://45.150.165.20/vod1/public/videos/key/enc.key?uid=407885");
    eq("P08 media sequence", p.segments.get(0).seq, 5L);
    eq("P09 分片 1 seq", p.segments.get(1).seq, 6L);
    eq("P10 duration", p.segments.get(0).duration, 9.5);
    eq("P11 detail", p.detail, "2 个分片");
    eq("P12 无问题", p.problem, "");
    eq("P13 IV 解析", Hls.aesIv("0x00000000000000000000000000000001", 0)[15], (byte) 1);
    eq("P14 缺省 IV 用 seq", Hls.aesIv(null, 7)[15], (byte) 7);

    String master =
      "#EXTM3U\n" +
      "#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"subs\",NAME=\"中文\",LANGUAGE=\"zh\",URI=\"sub/zh.m3u8\"\n" +
      "#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360,CODECS=\"avc1.42e00a,mp4a.40.2\"\nlow/index.m3u8\n" +
      "#EXT-X-STREAM-INF:BANDWIDTH=4500000,RESOLUTION=1920x1080,CODECS=\"avc1.640028,mp4a.40.2\",VIDEO-RANGE=SDR\nhigh/index.m3u8\n" +
      "#EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=3840x2160,CODECS=\"hvc1.2.4\",VIDEO-RANGE=PQ\nhdr/index.m3u8\n";
    Hls.Playlist m = Hls.parse(master, "https://x/master.m3u8");
    ok("P15 master", m.isMaster);
    eq("P16 variant 数", m.variants.size(), 3);
    eq("P17 字幕轨数", m.subtitles.size(), 1);
    eq("P18 字幕 URL", m.subtitles.get(0).url, "https://x/sub/zh.m3u8");
    eq("P19 自动选最高 SDR", Hls.best(m).url, "https://x/high/index.m3u8");
    eq("P20 排除 HDR PQ", Hls.best(m).videoRange, "SDR");
    eq("P21 codec", m.codec, "avc1");
    eq("P22 master 无问题", m.problem, "");
    eq("P23 属性引号内逗号", Hls.attrs("#EXT-X-STREAM-INF:CODECS=\"avc1.1,mp4a.2\",BANDWIDTH=10").get("BANDWIDTH"), "10");

    String fmp4 = "#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:4,\nf0.m4s\n#EXTINF:4,\nf1.m4s\n#EXT-X-ENDLIST\n";
    Hls.Playlist f = Hls.parse(fmp4, "https://x/i.m3u8");
    ok("P24 fMP4 MAP", f.hasMap);
    eq("P25 init URL", f.mapUrl, "https://x/init.mp4");
    eq("P26 分片 2", f.segments.size(), 2);
    has("P27 detail fMP4", f.detail, "fMP4/CMAF");

    String br = "#EXTM3U\n#EXT-X-BYTERANGE:1000@200\n#EXTINF:4,\nall.ts\n#EXT-X-BYTERANGE:800\n#EXTINF:4,\nall.ts\n#EXT-X-ENDLIST\n";
    Hls.Playlist b = Hls.parse(br, "https://x/i.m3u8");
    eq("P28 BYTERANGE 显式", b.segments.get(0).range, "1000@200");
    eq("P29 BYTERANGE 续接", b.segments.get(1).range, "800");
    eq("P30 rangeOf 显式", Hls.rangeOf("1000@200", 0)[0], 200L);
    eq("P31 rangeOf 长度", Hls.rangeOf("1000@200", 0)[1], 1000L);
    eq("P32 rangeOf 续接", Hls.rangeOf("800", 1200)[0], 1200L);

    eq("P33 僵尸直播", Hls.parse("#EXTM3U\n#EXTINF:2,\na.ts\n", "https://x/l.m3u8").problem,
        "不支持直播流（播放列表缺少 #EXT-X-ENDLIST / PLAYLIST-TYPE:VOD）");
    has("P34 空列表", Hls.parse("#EXTM3U\n#EXT-X-ENDLIST\n", "https://x/l.m3u8").problem, "0");
    has("P35 非 m3u8", Hls.parse("hello", "https://x/").problem, "#EXTM3U");
    has("P36 不支持加密", Hls.parse("#EXTM3U\n#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"k\"\n#EXTINF:2,\na.ts\n#EXT-X-ENDLIST\n", "https://x/").problem,
        "SAMPLE-AES");
    has("P37 MAP 缺 URI", Hls.parse("#EXTM3U\n#EXT-X-MAP:BYTERANGE=\"100\"\n#EXTINF:2,\na.m4s\n#EXT-X-ENDLIST\n", "https://x/").problem,
        "#EXT-X-MAP 缺少 URI");
    has("P38 master 无 variant", Hls.parse("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=10\n", "https://x/").problem,
        "0 个 variant");

    /* ---- 重试 / 线程 / 产物 ---- */
    eq("R01 普通第 1 次", Core.retryDelay(1, "Failed to fetch"), 15);
    eq("R02 普通第 2 次", Core.retryDelay(2, "timeout"), 30);
    eq("R03 普通第 3 次封顶", Core.retryDelay(3, "timeout"), 60);
    eq("R04 403 第 1 次", Core.retryDelay(1, "HTTP 403"), 2);
    eq("R05 429 第 2 次", Core.retryDelay(2, "HTTP 429"), 4);
    Core.Governor g = new Core.Governor(6, 2);
    eq("R06 初始并发", g.current(), 6);
    has("R07 超时降档", g.observe(5, 41, false), "降低并发");
    eq("R08 降档结果", g.current(), 3);
    ok("R09 成功两次升档", g.observe(0, 41, true) == null && g.observe(0, 41, true) != null);
    eq("R10 升档结果", g.current(), 6);
    byte[] tsHead = new byte[]{0x47, 0, 0, 0, 0, 0, 0, 0};
    byte[] mp4Head = new byte[]{0, 0, 0, 24, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm'};
    eq("R11 TS 探测", Core.detectKind(tsHead, false), "ts");
    eq("R12 fMP4 探测", Core.detectKind(mp4Head, false), "fmp4");
    eq("R13 MAP 回退 fMP4", Core.detectKind(null, true), "fmp4");
    eq("R14 unknown", Core.detectKind(new byte[]{1, 2}, false), "unknown");
    eq("R15 TS 扩展名", Core.planExt("ts"), ".ts");
    eq("R16 MP4 扩展名", Core.planExt("fmp4"), ".mp4");
    eq("R17 humanSize KB", Core.humanSize(2048), "2.0 KB");
    eq("R18 humanSize MB", Core.humanSize(5 * 1024 * 1024), "5.0 MB");
    ok("R19 时间戳格式", Core.stamp().matches("\\d{8}_\\d{6}"));

    /* ---- 命令 / 批次统计 ---- */
    eq("M01 help 归一化", Core.parseCommand("  ?  ").name, "help");
    eq("M02 start→run", Core.parseCommand("start").name, "run");
    eq("M03 quit→exit", Core.parseCommand("quit").name, "exit");
    eq("M04 set 参数", Core.parseCommand("set 最大线程 4").arg, "最大线程 4");
    eq("M05 大写命令", Core.parseCommand("LIST").name, "list");
    eq("M06 空行", Core.parseCommand("").name, "");
    ok("M07 帮助含 file", Core.HELP.contains("file"));
    ok("M08 帮助含 TXT 格式", Core.HELP.contains("奇数行"));
    ok("M09 帮助含 stop", Core.HELP.contains("stop"));

    List<Core.Result> rs = new ArrayList<Core.Result>();
    Core.Result r1 = new Core.Result();
    r1.idx = 1; r1.title = "上集"; r1.src = "https://x/a.m3u8"; r1.result = "SUCCESS";
    r1.segments = 41; r1.segmentsOnDisk = 41; r1.size = 12345678; r1.path = "/sdcard/Download/上集.mp4";
    r1.level = "TS→MP4 remux"; r1.codec = "avc1";
    Core.Result r2 = new Core.Result();
    r2.idx = 2; r2.title = "下集"; r2.result = "FAILED"; r2.reason = "HTTP 403（重试 3 次）";
    rs.add(r1); rs.add(r2);
    String blog = Core.batchLog(rs, "/sdcard/Download", "20261110_210000");
    has("B01 批次日志头", blog, "Save Path: /sdcard/Download");
    has("B02 任务数", blog, "Tasks: 2");
    has("B03 成功项", blog, "Result  : SUCCESS");
    has("B04 失败理由", blog, "Reason  : HTTP 403（重试 3 次）");
    has("B05 平台标识", blog, "Android");
    has("B06 路径", blog, "/sdcard/Download/上集.mp4");

    /* N. V2 慢链路修复：错误分类 / 短退避 / 滑动窗口 / Referer / 默认配置 */
    eq("N01 版本号", Core.VERSION, "V3");
    eq("N02 Read timed out", Core.classifyError("Read timed out"), "transport");
    eq("N03 timeout", Core.classifyError("timeout"), "transport");
    eq("N04 传输不完整", Core.classifyError("传输不完整（12/900 字节）"), "transport");
    eq("N05 分片总时限", Core.classifyError("分片总时限 180s 已到"), "transport");
    eq("N06 HTTP 403", Core.classifyError("HTTP 403"), "throttle");
    eq("N07 HTTP 429", Core.classifyError("HTTP 429"), "throttle");
    eq("N08 DNS 失败", Core.classifyError("UnknownHostException"), "link");
    eq("N09 TLS 握手", Core.classifyError("SSLHandshakeException"), "link");
    eq("N10 其它错误", Core.classifyError("File not found"), "hard");
    eq("N11 传输首退避 2s", Core.segmentRetryDelay(1, "Read timed out"), 2);
    eq("N12 传输二次 4s", Core.segmentRetryDelay(2, "Read timed out"), 4);
    eq("N13 传输三次 8s", Core.segmentRetryDelay(3, "Read timed out"), 8);
    eq("N14 传输退避封顶 16s", Core.segmentRetryDelay(9, "Read timed out"), 16);
    eq("N15 403 短退避", Core.segmentRetryDelay(1, "HTTP 403"), 2);
    eq("N16 连接错误保留 15s", Core.segmentRetryDelay(1, "UnknownHostException"), 15);
    eq("N17 连接错误二次 30s", Core.segmentRetryDelay(2, "connect timed out"), 30);
    eq("N18 桌面端退避不变", Core.retryDelay(1, "Read timed out"), 15);

    Core.AdaptiveWindow aw = new Core.AdaptiveWindow(2, 1, 4);
    eq("N20 起始并发 2", aw.current(), 2);
    eq("N21 首窗顺利不升档", aw.current(), 2);
    ok("N22 首窗无调整", aw.observe(0, 0, 2, 3000, 1500000) == null);
    String up = aw.observe(0, 0, 2, 3000, 1500000);
    eq("N23 连续两窗升到 3", aw.current(), 3);
    has("N24 升档说明", String.valueOf(up), "并发 2 → 3");
    String down = aw.observe(2, 1, 1, 20000, 200000);
    eq("N25 超时立即降到 2", aw.current(), 2);
    has("N26 降档说明", String.valueOf(down), "慢链路保护");
    aw.observe(1, 0, 1, 1000, 1000);
    aw.observe(1, 0, 1, 1000, 1000);
    eq("N27 不低于下限", aw.current(), 1);
    Core.AdaptiveWindow slow = new Core.AdaptiveWindow(2, 1, 4);
    slow.observe(0, 0, 2, 30000, 10000);
    slow.observe(0, 0, 2, 30000, 10000);
    eq("N28 极低速不升档", slow.current(), 2);
    Core.AdaptiveWindow cap = new Core.AdaptiveWindow(4, 1, 4);
    cap.observe(0, 0, 4, 1000, 4000000);
    cap.observe(0, 0, 4, 1000, 4000000);
    eq("N29 不超过上限", cap.current(), 4);

    eq("N30 Referer 源", Core.originOf("https://45.150.165.20/vod1/public/videos/x/try.m3u8?uid=407885"),
        "https://45.150.165.20/");
    eq("N31 Referer 带端口", Core.originOf("https://x.cc:8443/a/b.m3u8"), "https://x.cc:8443/");
    eq("N32 本地源无 Referer", Core.originOf("content://x/y.txt"), "");
    eq("N33 空源", Core.originOf(null), "");

    Map<String, String> dc = Core.defaultConfig();
    eq("N35 默认最大线程", dc.get("最大线程"), "4");
    eq("N36 默认最小线程", dc.get("最小线程"), "1");
    eq("N37 默认起始并发", dc.get("起始并发"), "2");
    eq("N38 默认读超时", dc.get("超时秒数"), "45");
    eq("N39 默认连接超时", dc.get("连接超时"), "20");
    eq("N40 默认总时限", dc.get("分片总超时"), "180");
    eq("N41 断点续传默认开", dc.get("断点续传"), "1");
    eq("N42 连接复用默认关", dc.get("连接复用"), "0");
    eq("N43 配置键总数（V3）", Core.CONFIG_KEYS.length, 33);
    ok("N44 帮助已移除 dir", !Core.HELP.contains("  dir "));
    has("N45 帮助标明大小写", Core.HELP, "不区分大小写");
    has("N46 帮助标明 reset 确认", Core.HELP, "y 确认");
    has("N47 帮助标明 clear 默认内容", Core.HELP, "默认 about");

    /* P. V3：参考 M3U8Loader 的远程主机解析 / 偏移直写纯逻辑 */
    eq("P01 绝对分片 URL 直接返回", Core.concatUriList("https://a.com/p/live.m3u8?uid=7",
        "https://cdn.b.com/x/index0.ts"), "https://cdn.b.com/x/index0.ts");
    eq("P02 相对分片继承 query 鉴权", Core.concatUriList(
        "https://45.150.165.20/vod1/a/try.m3u8?uid=407885", "index0.ts"),
        "https://45.150.165.20/vod1/a/index0.ts?uid=407885");
    eq("P03 相对分片基于 base 目录", Core.concatUriList(
        "https://a.com/vod/x/try.m3u8?token=ab+cd", "../seg/0.ts"),
        "https://a.com/vod/seg/0.ts?token=ab+cd");
    eq("P04 根路径分片", Core.concatUriList("https://a.com/vod/try.m3u8?k=1", "/abs/0.ts"),
        "https://a.com/abs/0.ts?k=1");
    eq("P05 协议相对 URL", Core.concatUriList("https://a.com/vod/try.m3u8?k=1", "//cdn.b/0.ts"),
        "https://cdn.b/0.ts");
    eq("P06 查询串替换", Core.concatUriList("https://a.com/vod/try.m3u8?k=1", "?k=2"),
        "https://a.com/vod/try.m3u8?k=2");
    ok("P07 + 不被 URLDecoder 吞掉", Core.concatUriList(
        "https://a.com/vod/try.m3u8?token=ab+cd", "0.ts").contains("ab+cd"));
    long[] sz = new long[]{766852L, 700000L, 512L, 0L};
    long[] off = Core.offsetsOf(sz);
    eq("P08 偏移 0", off[0], 0L);
    eq("P09 偏移 1", off[1], 766852L);
    eq("P10 偏移 2", off[2], 1466852L);
    eq("P11 偏移 3", off[3], 1467364L);
    eq("P12 预分配总大小", Core.totalOf(sz), 1467364L);
    eq("P13 空尺寸表", Core.totalOf(new long[0]), 0L);
    ok("P14 V3 默认开启预探测", Core.cfgOn(Core.defaultConfig(), "预探测分片"));
    ok("P15 V3 默认开启偏移直写", Core.cfgOn(Core.defaultConfig(), "偏移直写"));
    ok("P16 V3 默认继承查询参数", Core.cfgOn(Core.defaultConfig(), "继承查询参数"));
    ok("P17 V3 默认探测并发 8", Core.cfgInt(Core.defaultConfig(), "探测并发", 0) == 8);
    ok("P18 V3 默认重定向上限 5", Core.cfgInt(Core.defaultConfig(), "重定向上限", 0) == 5);
    Hls.inheritQueryFromBase = true;
    Hls.Playlist pp = Hls.parse("#EXTM3U\n#EXTINF:10,\nindex0.ts\n#EXTINF:10,\nindex1.ts\n#EXT-X-ENDLIST",
        "https://45.150.165.20/vod1/a/try.m3u8?uid=407885");
    eq("P19 parse 继承 query", pp.segments.get(0).url,
        "https://45.150.165.20/vod1/a/index0.ts?uid=407885");
    Hls.inheritQueryFromBase = false;
    Hls.Playlist pq = Hls.parse("#EXTM3U\n#EXTINF:10,\nindex0.ts\n#EXT-X-ENDLIST",
        "https://45.150.165.20/vod1/a/try.m3u8?uid=407885");
    eq("P20 关闭继承后不附带 query", pq.segments.get(0).url,
        "https://45.150.165.20/vod1/a/index0.ts");
    Hls.inheritQueryFromBase = true;
    ok("P21 V2 两参 resolveUrl 保持旧语义", Hls.resolveUrl(
        "https://a.com/vod/try.m3u8?k=1", "0.ts").equals("https://a.com/vod/0.ts"));


    /* ---- V3：输入流程 / 排队计数 / 退出清理相关纯逻辑 ---- */
    has("Q01 缺文件名提示", Core.TITLE_MISSING_NOTICE, "当前任务没有设置文件名");
    has("Q02 提示含按 y 说明", Core.TITLE_MISSING_NOTICE, "请按y");
    has("Q03 提示含 run 说明", Core.TITLE_MISSING_NOTICE, "发送run");
    eq("Q04 排队提示 n=1", Core.queueNotice(1),
        "你输入的任务正在排队 系统正在运行 运行队列除当前正在运行外还有1批 请稍等");
    eq("Q05 排队提示 n=3", Core.queueNotice(3),
        "你输入的任务正在排队 系统正在运行 运行队列除当前正在运行外还有3批 请稍等");
    eq("Q06 运行批次编号", Core.batchLabel(-1), "第 -1 批");
    eq("Q07 队列首批编号", Core.batchLabel(0), "第 0 批");
    eq("Q08 队列第三批编号", Core.batchLabel(2), "第 2 批");
    ok("Q09 y 确认", Core.isYes("y"));
    ok("Q10 Y 确认（大写+空白）", Core.isYes(" Y "));
    ok("Q11 yes 确认", Core.isYes("YES"));
    ok("Q12 n 不是确认", !Core.isYes("n"));
    ok("Q13 空输入不是确认", !Core.isYes(""));
    eq("Q14 firstWord 大写命令", Core.firstWord("RUN"), "run");
    eq("Q15 firstWord 带参数", Core.firstWord("  Set  最大线程 4 "), "set");
    eq("Q16 firstWord 空行", Core.firstWord("   "), "");
    ok("Q17 大写 RUN 是命令", Core.isCommand("RUN"));
    ok("Q18 混合大小写 Start 是命令", Core.isCommand("Start"));
    ok("Q19 QUIT 是命令", Core.isCommand("QUIT"));
    ok("Q20 ? 是命令", Core.isCommand("?"));
    ok("Q21 网址不是命令", !Core.isCommand("https://a.com/x.m3u8"));
    ok("Q22 中文文件名不是命令", !Core.isCommand("唯美定拍 晓美镣铐秀 上集"));
    eq("Q23 parseCommand 大写", Core.parseCommand("RUN").name, "run");
    eq("Q24 START 别名", Core.parseCommand("START").name, "run");
    eq("Q25 QUIT 别名", Core.parseCommand("Quit").name, "exit");
    eq("Q26 ? 别名", Core.parseCommand("?").name, "help");
    has("Q27 HELP 含 queue", Core.HELP, "queue");
    has("Q28 HELP 含免空行说明", Core.HELP, "无需空行");
    has("Q29 HELP 含排队自动接续", Core.HELP, "自动接续");
    has("Q30 HELP 含退出清理", Core.HELP, "清理本次分片缓存");
    ok("Q31 网络地址判定", Core.looksLikeSource("https://a.com/try.m3u8"));
    ok("Q32 大写协议判定", Core.looksLikeSource("HTTPS://a.com/try.m3u8"));
    ok("Q33 content:// 判定", Core.looksLikeSource("content://com.android.providers/x/1.txt"));
    ok("Q34 绝对路径判定", Core.looksLikeSource("/sdcard/Download/a.m3u8"));
    ok("Q35 相对 txt 判定", Core.looksLikeSource("1.txt"));
    ok("Q36 带引号地址判定", Core.looksLikeSource("\"https://a.com/try.m3u8\""));
    ok("Q37 中文标题不是地址", !Core.looksLikeSource("唯美定拍 晓美镣铐秀 下集"));
    ok("Q38 命令字不是地址", !Core.looksLikeSource("run"));
    ok("Q39 空串不是地址", !Core.looksLikeSource(""));
    int cmdUpper = 0;
    for (String w : Core.COMMAND_WORDS)
      if (Core.isCommand(w.toUpperCase(java.util.Locale.US))) cmdUpper++;
    eq("Q40 全部命令大写均可识别", cmdUpper, Core.COMMAND_WORDS.size());
    ok("Q41 批次编号随入队递增", Core.batchLabel(1).equals("第 1 批"));

    System.out.println("=== PASS " + pass + " / FAIL " + fail + " ===");
    if (fail > 0) System.exit(1);
  }
}
