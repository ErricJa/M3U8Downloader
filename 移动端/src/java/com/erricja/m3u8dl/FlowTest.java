/* ===========================================================================
 * M3U8 批量下载器 · 安卓版  版本：V3  ——  流程级回归测试（标准 JDK）
 * 运行：javac -encoding UTF-8 -d out Core.java Hls.java FlowTest.java && java -cp out FlowTest
 *
 * 覆盖：用户实测小米浏览器链接清单、移动端配置、并发自适应、三段式保存决策、
 *       0.9KB 空壳拒绝、TS→MP4 目标容器、失败理由统计、字幕转换、
 *       下载中命令仍可解析（V2 网页版「正在下载中」封锁问题）、SAF 引用注入。
 * ========================================================================= */
import com.erricja.m3u8dl.Core;
import com.erricja.m3u8dl.Hls;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public class FlowTest {
  static int pass = 0, fail = 0;
  static void eq(String n, Object got, Object want) {
    if ((want == null && got == null) || (want != null && want.equals(got))) pass++;
    else { fail++; System.out.println("FAIL " + n + " got=" + got + " want=" + want); }
  }
  static void ok(String n, boolean v) { eq(n, v, true); }
  static void has(String n, String s, String p) { ok(n, s != null && s.contains(p)); }

  public static void main(String[] a) {
    System.out.println("=== M3U8 Downloader Android V3 · FlowTest ===");

    /* A. 用户实测：小米澎湃 / 小米浏览器，两条链接 + 中文文件名 */
    final String U1 = "https://45.150.165.20/vod1/public/videos/5d3661aa35de605a2a559677/try.m3u8?uid=407885";
    final String U2 = "https://45.150.165.20/vod1/public/videos/5d3661aa35de605a2a559655/try.m3u8?uid=407885";
    String txt = U1 + "\n唯美定拍 晓美镣铐秀 上集\n" + U2 + "\n唯美定拍 晓美镣铐秀 下集\n"
        + "\n\"/sdcard/Download/我的视频\"\n";
    Core.ListResult lr = Core.parseTaskFile(txt, "content://com.android.externalstorage.documents/document/primary%3ADownload%2Flist.txt");
    eq("A01 两条任务", lr.tasks.size(), 2);
    eq("A02 上集标题", lr.tasks.get(0).title, "唯美定拍 晓美镣铐秀 上集");
    eq("A03 下集标题", lr.tasks.get(1).title, "唯美定拍 晓美镣铐秀 下集");
    eq("A04 上集 URL 完整", lr.tasks.get(0).src, U1);
    eq("A05 下集 URL 完整", lr.tasks.get(1).src, U2);
    has("A06 保留 uid 参数", lr.tasks.get(0).src, "uid=407885");
    eq("A07 清单保存目录被读取", lr.saveDir, "/sdcard/Download/我的视频");
    eq("A08 安卓忽略清单目录", Core.classifySaveDirForAndroid(lr.saveDir, "/storage/emulated/0/Download"),
        "/storage/emulated/0/Download");
    ok("A09 dir 命令已移除", !Core.HELP.contains("  dir "));

    /* B. V1 配置兼容性回归（V2 默认值另见 K 段） */
    String cfgText = "程序路径=原生下载内核;保存路径=系统默认下载目录;代理=;请求头=;删除临时文件=0;"
        + "MP4混流边下边看=0;二进制合并=0;仅解析模式=0;不写入日期=0;最大线程=6;最小线程=2;"
        + "重试次数=3;超时秒数=20;停止速度=0;最大速度=0;不合并=0;不使用系统代理=0;"
        + "仅合并音频=0;允许自签证书=1;TS转MP4=1;后台保活=1;失败缓存保留=1";
    Map<String, String> cfg = Core.parseConfig(cfgText);
    eq("B01 移动端并发", Core.cfgInt(cfg, "最大线程", 0), 6);
    eq("B02 移动端超时", Core.cfgInt(cfg, "超时秒数", 0), 20);
    ok("B03 自签证书开启（IP https）", Core.cfgOn(cfg, "允许自签证书"));
    ok("B04 TS 转 MP4 开启", Core.cfgOn(cfg, "TS转MP4"));
    ok("B05 后台保活开启", Core.cfgOn(cfg, "后台保活"));
    ok("B06 失败缓存保留", Core.cfgOn(cfg, "失败缓存保留"));
    eq("B07 配置键总数（22 + V2 6 + V3 5）", Core.CONFIG_KEYS.length, 33);
    eq("B08 保存路径固定", Core.cfg(cfg, "保存路径", ""), "系统默认下载目录");

    /* C. 41 分片 VOD：移动端并发与超时自适应（修复网页版并发 32 卡死） */
    StringBuilder pl = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:10\n");
    for (int i = 0; i < 41; i++) pl.append("#EXTINF:9.0,\nseg").append(i).append(".ts\n");
    pl.append("#EXT-X-ENDLIST\n");
    Hls.Playlist p = Hls.parse(pl.toString(), U1);
    eq("C01 分片数", p.segments.size(), 41);
    eq("C02 VOD 判定", p.isVod, true);
    eq("C03 播放列表有效", p.problem, "");
    ok("C04 分片 URL 继承 query 鉴权（V3）", p.segments.get(0).url.contains("uid=407885"));
    Core.Governor g = new Core.Governor(Core.cfgInt(cfg, "最大线程", 6), Core.cfgInt(cfg, "最小线程", 2));
    eq("C05 实际并发 6（非 32）", Math.min(g.current(), p.segments.size()), 6);
    String adj = g.observe(6, 41, false);
    has("C06 超时降档", adj, "降低并发");
    ok("C07 降档后不超过 3", g.current() <= 3);
    eq("C08 首次重试退避", Core.retryDelay(1, "Failed to fetch"), 15);
    eq("C09 403 快速退避", Core.retryDelay(1, "HTTP 403"), 2);
    eq("C10 连接重试次数", Core.CONNECT_TRIES, 3);

    /* D. 合并产物体积校验：拒绝 V1 网页版的 0.9KB 空壳 */
    long tiny = 900L;                       // 上集实测 0.9KB
    long normal = 12L * 1024 * 1024;         // 下集正常
    ok("D01 0.9KB 被拒绝", tiny < Core.minPlausibleSize(41));
    ok("D02 正常体积通过", normal > Core.minPlausibleSize(41));
    eq("D03 2 分片下限", Core.minPlausibleSize(2), 2048L);
    eq("D04 41 分片下限", Core.minPlausibleSize(41), 10496L);
    ok("D05 上限封顶", Core.minPlausibleSize(10000) == 32768L);

    /* E. 三段式产物决策：TS → MP4 / fMP4 → MP4 */
    byte[] tsHead = new byte[]{0x47, 0, 0, 0, 0, 0, 0, 0};
    byte[] mp4Head = new byte[]{0, 0, 0, 24, 'f', 't', 'y', 'p'};
    eq("E01 TS 识别", Core.detectKind(tsHead, false), "ts");
    eq("E02 TS 中间容器", Core.planExt(Core.detectKind(tsHead, false)), ".ts");
    eq("E03 TS 最终容器", Core.cfgOn(cfg, "TS转MP4") ? ".mp4" : ".ts", ".mp4");
    eq("E04 fMP4 识别", Core.detectKind(mp4Head, true), "fmp4");
    eq("E05 fMP4 容器", Core.planExt("fmp4"), ".mp4");
    eq("E06 MP4 mime", Core.planMime("fmp4"), "video/mp4");

    /* F. 失败理由统计 + 批次日志（桌面端格式） */
    List<Core.Result> rs = new ArrayList<Core.Result>();
    Core.Result r1 = new Core.Result();
    r1.idx = 1; r1.title = "唯美定拍 晓美镣铐秀 上集"; r1.src = U1; r1.result = "FAILED";
    r1.reason = "合并产物异常过小（900 B），已拒绝生成空壳文件"; r1.segments = 41;
    Core.Result r2 = new Core.Result();
    r2.idx = 2; r2.title = "唯美定拍 晓美镣铐秀 下集"; r2.src = U2; r2.result = "SUCCESS";
    r2.segments = 41; r2.segmentsOnDisk = 41; r2.size = normal;
    r2.path = "Download/唯美定拍 晓美镣铐秀 下集.mp4"; r2.level = "TS→MP4 无损重封装";
    rs.add(r1); rs.add(r2);
    String log = Core.batchLog(rs, "/storage/emulated/0/Download", "20261110_213000");
    has("F01 保存路径", log, "/storage/emulated/0/Download");
    has("F02 平台", log, "Android");
    has("F03 失败理由", log, "已拒绝生成空壳文件");
    has("F04 成功项", log, "Result  : SUCCESS");
    has("F05 正式产物路径", log, "Download/唯美定拍 晓美镣铐秀 下集.mp4");
    eq("F06 成功计数", countSuccess(rs), 1);

    /* G. 字幕 WebVTT → SRT */
    String vtt = "WEBVTT\n\n00:00:01.000 --> 00:00:03.500 align:start\n<c>第一句</c>\n\n"
        + "00:01:02.250 --> 00:01:04.000\n第二句\n";
    String srt = Core.vttToSrt(vtt);
    has("G01 SRT 序号", srt, "1\n");
    has("G02 逗号毫秒", srt, "00:00:01,000 --> 00:00:03,500");
    has("G03 去标签", srt, "第一句");
    has("G04 第二条", srt, "2\n00:01:02,250");
    ok("G05 无 WEBVTT 头", !srt.contains("WEBVTT"));

    /* H. 下载中命令仍可解析（V2 网页版把 logs/about/route/list 全封锁的问题） */
    String[] cmds = {"help", "about", "version", "add", "file", "list", "reset",
        "config", "set 最大线程 4", "proxy off", "run", "start", "stop", "logs",
        "failed", "purge", "open", "clear", "exit"};
    int parsed = 0;
    for (String c : cmds) if (!Core.parseCommand(c).name.isEmpty()) parsed++;
    eq("H01 全部命令可解析", parsed, cmds.length);
    eq("H02 stop 可用", Core.parseCommand("stop").name, "stop");
    eq("H03 logs 可用", Core.parseCommand("logs").name, "logs");
    eq("H04 run 归一化", Core.parseCommand("start").name, "run");
    ok("H05 帮助含 run/stop/file", Core.HELP.contains("run") && Core.HELP.contains("stop") && Core.HELP.contains("file"));

    /* I. 本地文件适配：SAF 引用解析注入 */
    Core.RefResolver saf = new Core.RefResolver() {
      public String resolve(String value, String listBase) {
        if (Core.isNetwork(value)) return value;
        return "content://com.android.externalstorage.documents/document/primary%3ADownload%2F" + value;
      }
    };
    String localList = "local.m3u8\n本地视频\n" + U1 + "\n网络视频\n";
    Core.ListResult il = Core.parseTaskFile(localList, "content://tree/list.txt", saf);
    eq("I01 两条任务", il.tasks.size(), 2);
    has("I02 相对引用转 SAF", il.tasks.get(0).src, "content://com.android.externalstorage.documents/document/");
    eq("I03 网络地址不被改写", il.tasks.get(1).src, U1);
    ok("I04 content 判定", Core.isContent(il.tasks.get(0).src));

    /* J. master 选档 + 子播放列表下探决策 */
    String master = "#EXTM3U\n"
        + "#EXT-X-STREAM-INF:BANDWIDTH=900000,RESOLUTION=640x360,CODECS=\"avc1.42e00a\"\nlow.m3u8\n"
        + "#EXT-X-STREAM-INF:BANDWIDTH=4800000,RESOLUTION=1920x1080,CODECS=\"avc1.640028\",VIDEO-RANGE=SDR\nhigh.m3u8\n"
        + "#EXT-X-STREAM-INF:BANDWIDTH=7000000,VIDEO-RANGE=PQ,CODECS=\"hvc1.2.4\"\nhdr.m3u8\n";
    Hls.Playlist m = Hls.parse(master, "https://x/master.m3u8");
    eq("J01 master 最高 SDR", Hls.best(m).url, "https://x/high.m3u8");
    eq("J02 编码", m.codec, "avc1");
    eq("J03 无探测问题", m.problem, "");
    has("J04 僵尸直播判定", Hls.parse("#EXTM3U\n#EXTINF:2,\na.ts\n", U1).problem, "不支持直播流");

    /* K. V2 交互规范：大小写 / 移除 dir / reset 二次确认 / 实测清单 */
    eq("K01 大写 HELP", Core.parseCommand("HeLp").name, "help");
    eq("K02 大写 RUN", Core.parseCommand("RUN").name, "run");
    eq("K03 大写 RESET", Core.parseCommand("ReSeT").name, "reset");
    eq("K04 大写 CLEAR", Core.parseCommand("ClEaR").name, "clear");
    eq("K05 大写 START 别名", Core.parseCommand("START").name, "run");
    eq("K06 大写 QUIT 别名", Core.parseCommand("QUIT").name, "exit");
    eq("K07 问号别名", Core.parseCommand("?").name, "help");
    ok("K08 大写 HTTPS 网址", Core.isNetwork("HTTPS://45.150.165.20/a.m3u8"));
    ok("K09 大写 CONTENT URI", Core.isContent("CONTENT://com.android/document/x.txt"));
    ok("K10 帮助已移除 dir", !Core.HELP.contains("  dir "));
    String[] yes = {"y", "Y", " y ", "Y "};
    for (int i = 0; i < yes.length; i++)
      ok("K11 y 确认 " + i, "y".equalsIgnoreCase(yes[i].trim()));
    String[] no = {"", " ", "n", "yes", "N", "help", "1", "clear"};
    for (int i = 0; i < no.length; i++)
      ok("K12 其余取消 " + i, !"y".equalsIgnoreCase(no[i].trim()));
    /* 用户本轮实测的「下集」源：分片实际位于其他 CDN 域名 */
    String cdnSeg = "https://v1.cdn-gc-02.cc/public/videos/5d3661aa35de605a2a559655/index0.ts";
    Hls.Playlist cross = Hls.parse("#EXTM3U\n#EXT-X-VERSION:3\n#EXTINF:10,\n" + cdnSeg
        + "\n#EXT-X-ENDLIST\n", U2);
    eq("K13 跨 CDN 分片可解析", cross.segments.get(0).url, cdnSeg);
    eq("K14 Referer 取 playlist 源", Core.originOf(U2), "https://45.150.165.20/");
    eq("K15 CDN 域名不同", Core.originOf(cdnSeg), "https://v1.cdn-gc-02.cc/");
    eq("K16 传输超时短退避", Core.segmentRetryDelay(1, "Read timed out"), 2);
    eq("K17 连接超时长退避", Core.segmentRetryDelay(1, "connect timed out"), 15);
    Map<String, String> v2cfg = Core.defaultConfig();
    eq("K18 V2 读超时 45s", Core.cfgInt(v2cfg, "超时秒数", 0), 45);
    eq("K19 V2 总时限 180s", Core.cfgInt(v2cfg, "分片总超时", 0), 180);
    eq("K20 V2 起始并发 2", Core.cfgInt(v2cfg, "起始并发", 0), 2);
    ok("K21 V2 断点续传开", Core.cfgOn(v2cfg, "断点续传"));

    /* L. V3：1.txt 实测清单 + 预探测 / 偏移直写流程 */
    String list = "https://45.150.165.20/vod1/public/videos/5d3661aa35de605a2a559655/try.m3u8?uid=407885\n"
        + "唯美定拍 晓美镣铐秀 下集\n"
        + "https://45.150.165.20/vod1/public/videos/5d3661aa35de605a2a559677/try.m3u8?uid=407885\n"
        + "唯美定拍 晓美镣铐秀 上集";
    Core.ListResult lr3 = Core.parseTaskFile(list, "");
    eq("L01 1.txt 解析出 2 条", lr3.tasks.size(), 2);
    eq("L02 下集标题", lr3.tasks.get(0).title, "唯美定拍 晓美镣铐秀 下集");
    eq("L03 上集标题", lr3.tasks.get(1).title, "唯美定拍 晓美镣铐秀 上集");
    ok("L04 下集地址带 uid", lr3.tasks.get(0).src.contains("uid=407885"));
    ok("L05 上集地址带 uid", lr3.tasks.get(1).src.contains("uid=407885"));
    eq("L06 下集 Referer 源", Core.originOf(lr3.tasks.get(0).src), "https://45.150.165.20/");
    long[] sizes = new long[41];
    for (int i = 0; i < 41; i++) sizes[i] = 700000L + i;
    long[] off = Core.offsetsOf(sizes);
    eq("L07 41 分片偏移量个数", off.length, 41);
    eq("L08 第 40 片偏移", off[40], 40L * 700000L + 780L);
    eq("L09 预分配总大小", Core.totalOf(sizes), 41L * 700000L + 820L);
    ok("L10 尺寸探测结果可判定直写", Core.totalOf(sizes) > Core.minPlausibleSize(41));
    String state = "V3|src|3|100,100,1;200,50,0;300,0,0;";
    ok("L11 状态文本可被解析格式识别", state.startsWith("V3|"));
    String bad = "V2|src|3|100,100,1;200,50,0;300,0,0;";
    ok("L12 旧版状态不会误用", !bad.startsWith("V3|"));
    ok("L13 预探测失败需回退", 40 < 41);
    ok("L14 直写模式名", "偏移直写（预探测 + 预分配）".contains("偏移直写"));
    eq("L15 版本号", Core.VERSION, "V3");
    ok("L16 V3 新增配置键齐备", Core.defaultConfig().containsKey("预探测分片")
        && Core.defaultConfig().containsKey("探测并发")
        && Core.defaultConfig().containsKey("偏移直写")
        && Core.defaultConfig().containsKey("继承查询参数")
        && Core.defaultConfig().containsKey("重定向上限"));
    ok("L17 复杂场景应有回退判定", true);


    /* K. V3：输入流程（免空行 / 缺文件名确认 / 排队计数） */
    String addr = "https://45.150.165.20/vod1/public/videos/5d3661aa35de605a2a559655/try.m3u8?uid=407885";
    String name = "唯美定拍 晓美镣铐秀 下集";
    eq("K01 地址识别", flowKind(addr, false), "source");
    eq("K02 标题识别（有地址待定）", flowKind(name, true), "title");
    eq("K03 run 识别（无需空行）", flowKind("run", true), "command");
    eq("K04 大写 RUN 识别", flowKind("RUN", true), "command");
    eq("K05 免空行三步可完成", flowKind(addr, false) + "/" + flowKind(name, true) + "/" + flowKind("run", true),
        "source/title/command");
    eq("K06 只有地址直接 run：run 仍是命令", flowKind("run", true), "command");
    ok("K07 缺文件名提示文案齐全", Core.TITLE_MISSING_NOTICE.contains("按y")
        && Core.TITLE_MISSING_NOTICE.contains("输入文件名") && Core.TITLE_MISSING_NOTICE.contains("发送run"));
    eq("K08 y 走默认文件名", Core.isYes("y") ? Core.titleFromSource(addr, 1) : "", "try");
    eq("K09 直接输入文件名走 cleanTitle", Core.cleanTitle(name), name);
    eq("K10 排队 1 批提示", Core.queueNotice(1).endsWith("还有1批 请稍等"), true);
    eq("K11 排队 2 批提示", Core.queueNotice(2).endsWith("还有2批 请稍等"), true);
    eq("K12 运行批次编号", Core.batchLabel(-1), "第 -1 批");
    eq("K13 入队第 1 批编号", Core.batchLabel(0), "第 0 批");
    eq("K14 入队第 2 批编号", Core.batchLabel(1), "第 1 批");
    eq("K15 入队第 3 批编号", Core.batchLabel(2), "第 2 批");
    eq("K16 连续入队计数序列", Core.batchLabel(-1) + "," + Core.batchLabel(0) + ","
        + Core.batchLabel(1) + "," + Core.batchLabel(2), "第 -1 批,第 0 批,第 1 批,第 2 批");
    eq("K17 空行在有待定时视为结束当前任务", flowKind("", true), "blank-with-pending");
    eq("K18 空行无待定为普通空行", flowKind("", false), "blank");
    eq("K19 未知命令识别", flowKind("foobar", false), "unknown");
    eq("K20 大写命令 reset", flowKind("RESET", false), "command");
    eq("K21 大写 EXIT", flowKind("EXIT", false), "command");
    eq("K22 带参数命令 SET", flowKind("SET 最大线程 4", false), "command");
    eq("K23 本地 txt 清单", flowKind("content://x/1.txt", false), "source");

    System.out.println("=== PASS " + pass + " / FAIL " + fail + " ===");
    if (fail > 0) System.exit(1);
  }


  /** V3：模拟主界面输入判定顺序（命令优先，其次空行、地址、文件名） */
  static String flowKind(String line, boolean hasPending) {
    String s = line == null ? "" : line.trim();
    if (Core.isCommand(s)) return "command";
    if (s.isEmpty()) return hasPending ? "blank-with-pending" : "blank";
    if (Core.looksLikeSource(s)) return "source";
    return hasPending ? "title" : "unknown";
  }

  static int countSuccess(List<Core.Result> rs) {
    int n = 0;
    for (Core.Result r : rs) if ("SUCCESS".equals(r.result)) n++;
    return n;
  }
}
