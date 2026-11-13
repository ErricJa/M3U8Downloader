package com.erricja.m3u8dl;

/* ===========================================================================
 * M3U8 批量下载器 · 安卓版  版本：V3  ——  前台服务 / 批次编排
 * V3：参考 M3U8Loader_1.3.177 的 ClientBuilder / 远程主机解析 / preloadSize /
 *      Pool + Worker + FileWriter，主链路改为「预探测分片尺寸 → 预分配正片 →
 *      Worker 按绝对偏移直写 → 校验 → 发布」，无分片缓存文件、无合并阶段；
 *      加密 / BYTERANGE / 子列表 / init 分片等复杂场景自动回退 V2 链路。
 *
 * 三段式（与桌面端、网页版一致）：
 *   ① 缓存分片：只写应用私有缓存 ffmpeg temp/，不生成下载文件、不触发系统下载器
 *   ② 合并：按序流式拼接，fMP4 前置 init，产物体积校验（拒绝 0.9KB 空壳）
 *   ③ 复制：唯一正式文件直接写入系统默认下载文件夹，全程不询问路径
 * 前台服务 + START_STICKY 保证切后台/锁屏/旋屏不被回收；stop 可即时中断重试等待。
 * ========================================================================= */
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

public class DownloadService extends Service {
  public static final String ACTION_RUN = "com.erricja.m3u8dl.RUN";
  public static final String ACTION_STOP = "com.erricja.m3u8dl.STOP";
  private static final String CHANNEL = "m3u8dl_v1";
  private static final int NOTIFY_ID = 1001;

  /* 单进程内用静态回调把日志/进度送回界面，避免广播与 targetSdk 限制 */
  public interface Listener {
    void onLog(String line, int level);      // 0 plain 1 dim 2 ok 3 warn 4 err 5 title
    void onProgress(String stage, int percent, String text);
    void onBatchDone(String summary);
  }
  private static Listener listener = null;
  public static void setListener(Listener l) { listener = l; }

  private static final AtomicBoolean cancelled = new AtomicBoolean(false);
  private static final AtomicBoolean running = new AtomicBoolean(false);
  private static List<Core.Task> pendingTasks = new ArrayList<Core.Task>();
  private static Map<String, String> pendingCfg = Core.defaultConfig();
  private static Core.Governor governor = null;
  /** V3：批次排队队列（运行中 run 的任务批次），由服务线程在同一循环内消费 */
  private static final Object queueLock = new Object();
  private static final java.util.ArrayDeque<List<Core.Task>> batchQueue =
      new java.util.ArrayDeque<List<Core.Task>>();

  public static boolean isRunning() { return running.get(); }
  public static void setCancelled(boolean v) { cancelled.set(v); }

  /** V3：把一批任务放入队列，返回排在其后的批数（含本批，不含正在运行的批次） */
  public static int enqueue(List<Core.Task> batch) {
    if (batch == null || batch.isEmpty()) return queueSize();
    synchronized (queueLock) {
      batchQueue.addLast(new ArrayList<Core.Task>(batch));
      return batchQueue.size();
    }
  }

  public static int queueSize() {
    synchronized (queueLock) { return batchQueue.size(); }
  }

  /** V3：队列摘要（供 list / queue 命令展示，运行中批次不计入） */
  public static List<String> queueSummary() {
    List<String> out = new ArrayList<String>();
    synchronized (queueLock) {
      int i = 0;
      for (List<Core.Task> b : batchQueue) {
        StringBuilder s = new StringBuilder();
        s.append("排队 ").append(Core.batchLabel(i)).append(" · ").append(b.size()).append(" 条：");
        for (int k = 0; k < b.size(); k++) {
          if (k > 0) s.append(" / ");
          s.append(b.get(k).title);
        }
        out.add(s.toString());
        i++;
      }
    }
    return out;
  }

  /** V3：取队首批次（用于「刚入队但服务恰好已结束」的竞态补偿） */
  public static List<Core.Task> pollQueue() {
    synchronized (queueLock) { return batchQueue.isEmpty() ? null : batchQueue.pollFirst(); }
  }

  public static void clearQueue() {
    synchronized (queueLock) { batchQueue.clear(); }
  }

  /** V3：退出时清空全局任务缓存（待下载任务、排队批次与配置快照），不触碰用户文件 */
  public static void clearStatics() {
    cancelled.set(true);
    pendingTasks.clear();
    pendingCfg = Core.defaultConfig();
    clearQueue();
    governor = null;
  }

  public static void resetGovernor(Map<String, String> cfg) {
    governor = new Core.Governor(Core.cfgInt(cfg, "最大线程", 4), Core.cfgInt(cfg, "最小线程", 1));
  }

  /** 主线程提交批次；返回是否成功启动 */
  public static boolean submit(Context c, List<Core.Task> tasks, Map<String, String> cfg) {
    if (running.get()) return false;
    pendingTasks = new ArrayList<Core.Task>(tasks);
    pendingCfg = new java.util.LinkedHashMap<String, String>(cfg);
    cancelled.set(false);
    Intent i = new Intent(c, DownloadService.class).setAction(ACTION_RUN);
    if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
    else c.startService(i);
    return true;
  }

  public static void stop(Context c) {
    cancelled.set(true);   // 不额外启动服务：避免后台启动限制；运行中的服务会在 200ms 内感知
  }

  @Override
  public void onCreate() {
    super.onCreate();
    createChannel();
    startForeground(NOTIFY_ID, buildNotify("准备中", 0));
  }

  @Override
  public int onStartCommand(Intent intent, int flags, int startId) {
    if (intent != null && ACTION_STOP.equals(intent.getAction())) {
      cancelled.set(true);
      log("[!!] 已收到停止指令，正在中断当前分片与重试等待…", 3);
      return START_STICKY;
    }
    if (intent != null && ACTION_RUN.equals(intent.getAction()) && !running.get()) {
      final List<Core.Task> tasks = new ArrayList<Core.Task>(pendingTasks);
      final Map<String, String> cfg = new java.util.LinkedHashMap<String, String>(pendingCfg);
      new Thread(new Runnable() { public void run() { runLoop(tasks, cfg); } }, "m3u8-batch").start();
    }
    return START_STICKY;
  }

  @Override public IBinder onBind(Intent i) { return null; }

  /** V3：用户把应用从「最近任务」划掉 —— 立即停止并清理本次运行缓存 */
  @Override public void onTaskRemoved(Intent rootIntent) {
    try {
      cancelled.set(true);
      clearStatics();
      Store.purgeSession(this);
      running.set(false);
      stopForeground(true);
      stopSelf();
    } catch (Throwable ignore) { }    super.onTaskRemoved(rootIntent);
  }

  @Override public void onDestroy() {
    try { stopForeground(true); } catch (Exception ignore) {}
    super.onDestroy();
  }

  /* ------------------------------------------------------------ 通知与日志 */

  private void createChannel() {
    if (Build.VERSION.SDK_INT >= 26) {
      NotificationChannel ch = new NotificationChannel(CHANNEL, "M3U8 下载", NotificationManager.IMPORTANCE_LOW);
      ch.setDescription("批次下载进度（前台服务保活）");
      NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
      if (nm != null) nm.createNotificationChannel(ch);
    }
  }

  private Notification buildNotify(String text, int percent) {
    Intent i = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
    int flag = Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0;
    PendingIntent pi = PendingIntent.getActivity(this, 0, i, flag | PendingIntent.FLAG_UPDATE_CURRENT);
    Notification.Builder b = Build.VERSION.SDK_INT >= 26
        ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
    b.setSmallIcon(R.mipmap.ic_launcher)
     .setContentTitle("M3U8 批量下载器 V3")
     .setContentText(text)
     .setContentIntent(pi)
     .setOngoing(running.get());
    if (percent > 0) b.setProgress(100, percent, false);
    return b.build();
  }

  private void notifyProgress(String stage, int percent, String text) {
    try {
      NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
      if (nm != null) nm.notify(NOTIFY_ID, buildNotify(text, percent));
    } catch (Exception ignore) { }
    Listener l = listener;
    if (l != null) l.onProgress(stage, percent, text);
  }

  private static StringBuilder sessionLog = new StringBuilder();
  public static String sessionText() { return sessionLog.toString(); }
  public static void clearSessionLog() { sessionLog.setLength(0); }

  private void log(String line, int level) {
    sessionLog.append(line).append('\n');
    Listener l = listener;
    if (l != null) l.onLog(line, level);
  }

  /* ---------------------------------------------------------------- 批次 */

  /**
   * V3：批次循环。运行中的批次计为「第 -1 批」，队列里第 1 批为「第 0 批」，
   * 之后每批 +1。循环在同一前台服务线程内完成，避免后台再次
   * startForegroundService 被 Android 12+ 限制。
   */
  private void runLoop(List<Core.Task> first, Map<String, String> cfg) {
    running.set(true);
    cancelled.set(false);
    if (governor == null) resetGovernor(cfg);
    List<Core.Task> current = first;
    int batchNo = -1;          // 当前运行批次编号
    boolean firstRound = true;
    try {
      while (current != null && !current.isEmpty()) {
        if (!firstRound) {
          log("", 0);
          log("[批间] 上一批已完成，自动开始排队中的下一批（队列剩余 " + queueSize() + " 批）", 5);
          log("[批间] 本批为" + Core.batchLabel(batchNo) + "（当前运行批次计第 -1 批），共 "
              + current.size() + " 条：" + titlesOf(current), 1);
        }
        firstRound = false;
        runOneBatch(current, cfg);
        if (cancelled.get()) {
          log("[批间] 已中断，后续排队批次不再执行（退出流程会清理缓存）", 3);
          break;
        }
        synchronized (queueLock) {
          current = batchQueue.isEmpty() ? null : batchQueue.pollFirst();
        }
        batchNo++;
      }
    } catch (Throwable t) {
      log("[!!] 批次循环异常: " + t, 4);
    } finally {
      Net.clearReferer();
      running.set(false);
      try { notifyProgress("done", 100, "本批完成"); } catch (Throwable ignore) { }
      try { stopForeground(false); } catch (Throwable ignore) { }
    }
  }

  private void runOneBatch(List<Core.Task> tasks, Map<String, String> cfg) {
    final String batchTs = Core.stamp();
    final String savePath = Store.systemDownloadPath();
    List<Core.Result> results = new ArrayList<Core.Result>();
    log("", 0);
    log("================================================================", 5);
    log("  M3U8 批量下载器 · 安卓版  " + Core.VERSION + "   " + Core.fullDate(), 5);
    log("  保存目录（固定）: " + savePath, 1);
    log("  缓存目录（私有）: " + Store.cacheRoot(this).getAbsolutePath(), 1);
    log("  本批任务: " + tasks.size() + " 条，开始执行…", 1);
    log("================================================================", 5);
    notifyProgress("start", 0, "本批 " + tasks.size() + " 条任务");

    try {
      for (int i = 0; i < tasks.size(); i++) {
        if (cancelled.get()) { log("[!!] 本批任务被用户中断", 3); break; }
        Core.Result r = runTask(tasks.get(i), i + 1, tasks.size(), cfg, batchTs);
        results.add(r);
        notifyProgress("task", Math.round((i + 1) * 100f / tasks.size()),
            "[" + (i + 1) + "/" + tasks.size() + "] " + r.title + " " + r.result);
      }
    } catch (Throwable t) {
      log("[!!] 批次异常: " + t, 4);
    } finally {
      Net.clearReferer();
      String summary = "";
      try { summary = finish(results, savePath, batchTs); }
      catch (Throwable t) { log("[!!] 收尾统计失败: " + t, 4); }
      try { notifyProgress("done", 100, "本批完成"); } catch (Throwable ignore) { }
      Listener l = listener;
      if (l != null) { try { l.onBatchDone(summary); } catch (Throwable ignore) { } }
    }
  }

  private static String titlesOf(List<Core.Task> batch) {
    StringBuilder b = new StringBuilder();
    for (int i = 0; i < batch.size(); i++) {
      if (i > 0) b.append(" / ");
      b.append(batch.get(i).title);
    }
    return b.toString();
  }

  private static String rule(char ch, int n) {
    StringBuilder b = new StringBuilder(n);
    for (int i = 0; i < n; i++) b.append(ch);
    return b.toString();
  }

  private String finish(List<Core.Result> results, String savePath, String batchTs) {
    int ok = 0;
    List<Core.Result> failed = new ArrayList<Core.Result>();
    for (Core.Result r : results) {
      if ("SUCCESS".equals(r.result)) ok++; else failed.add(r);
    }
    StringBuilder s = new StringBuilder();
    s.append('\n').append(rule('=', 64)).append('\n');
    s.append("  本批结果\n").append(rule('-', 64)).append('\n');
    for (Core.Result r : results) {
      s.append("  ").append("SUCCESS".equals(r.result) ? "[OK] " : "[!!] ")
       .append('[').append(r.idx).append('/').append(results.size()).append("] ")
       .append(r.title).append("  |  ").append(r.level.isEmpty() ? "未完成" : r.level)
       .append("  |  ").append(r.size > 0 ? Core.humanSize(r.size) : "-").append('\n');
      if (!"SUCCESS".equals(r.result) && !r.reason.isEmpty())
        s.append("        失败原因: ").append(r.reason).append('\n');
    }
    s.append("  成功 ").append(ok).append(" / 共 ").append(results.size()).append('\n');
    if (!failed.isEmpty()) {
      s.append(rule('-', 64)).append("\n  失败项目统计（含原因）\n");
      for (Core.Result r : failed)
        s.append("    [").append(r.idx).append('/').append(results.size()).append("] ")
         .append(r.title).append(" -> ").append(r.reason.isEmpty() ? "未知原因" : r.reason).append('\n');
      s.append("  失败 ").append(failed.size()).append(" 项的缓存保留于: ")
       .append(Store.cacheRoot(this).getAbsolutePath()).append('\n');
    }
    String batchText = Core.batchLog(results, savePath, batchTs);
    try {
      String p = Store.writePublicLog(this, batchTs + "_batch.log", batchText);
      s.append("  批次日志: ").append(p).append('\n');
    } catch (Exception e) { s.append("  [警告] 批次日志写入失败: ").append(e).append('\n'); }
    try {
      String p = Store.writePublicLog(this, batchTs + "_session.log", sessionLog.toString());
      s.append("  完整日志: ").append(p).append('\n');
    } catch (Exception e) { s.append("  [警告] 会话日志写入失败: ").append(e).append('\n'); }
    s.append("  全部正式文件（视频 / 字幕 / 日志）均在系统默认下载文件夹：").append(savePath).append('\n');
    s.append(rule('=', 64)).append('\n');
    s.append("程序已自动重启，可继续添加下一批任务（exit 退出）。\n");
    String out = s.toString();
    log(out, 5);
    return out;
  }

  /* ------------------------------------------------------------ 单个任务 */

  /** V3：把服务日志 / 进度 / 停止标志注入 DirectPath（UI 与命令层不受影响） */
  private DirectPath.Sink directSink() {
    return new DirectPath.Sink() {
      public void log(String line, int level) { DownloadService.this.log(line, level); }
      public void progress(String stage, int percent, String text) {
        notifyProgress(stage, percent, text);
      }
      public boolean cancelled() { return cancelled.get(); }
    };
  }

  private Core.Result runTask(Core.Task task, int idx, int total, Map<String, String> cfg, String batchTs) {
    Core.Result r = new Core.Result();
    r.idx = idx; r.title = task.title; r.src = task.src;
    String taskId = "t" + batchTs + "_" + idx;
    log("", 0);
    log("==== [" + idx + "/" + total + "] " + task.title + " ====", 5);
    log("源地址: " + task.src, 1);
    // V2：分片常位于其他 CDN 域名，带上 playlist 来源作为 Referer
    Net.setReferer(Core.originOf(task.src));
    Hls.Playlist pl;
    try {
      pl = analyze(task.src, cfg);
    } catch (Exception e) {
      r.reason = "读取/解析播放列表失败：" + e.getMessage();
      log("[!!] " + r.reason, 4);
      r.cache = failArchive(taskId, task, idx, cfg);
      return r;
    }
    r.codec = pl.codec;
    r.segments = pl.segments.size();
    if (Core.cfgOn(cfg, "仅解析模式")) {
      r.result = "SUCCESS"; r.level = "仅解析"; r.path = pl.detail;
      log("[OK] 仅解析模式：" + pl.detail, 2);
      return r;
    }

    /* ======= V3 主链路：① 预探测 → ② 预分配/偏移直写 → ③ 发布 =========
     * 参考 M3U8Loader_1.3.177 的 ClientBuilder（远程主机解析）、
     * Downloader.preloadSize、Pool/Worker、FileWriter/NativeFile。
     * 不适用或探测失败时 DirectPath 返回 fallback，继续走下方 V2 兼容链路。 */
    if (DirectPath.applicable(pl, cfg)) {
      DirectPath.Outcome oc = DirectPath.run(this, pl, taskId, cfg,
          Core.originOf(task.src), directSink());
      if (!oc.fallback) {
        if (!oc.ok) {
          r.segmentsOnDisk = oc.probed;
          r.reason = oc.reason;
          log("[!!] " + r.reason, 4);
          r.cache = failArchive(taskId, task, idx, cfg);
          return r;
        }
        r.segmentsOnDisk = pl.segments.size();
        r.size = oc.size;
        byte[] head3 = new byte[16];
        try {
          java.io.FileInputStream fis = new java.io.FileInputStream(oc.merged);
          try { fis.read(head3); } finally { fis.close(); }
        } catch (Exception ignore) {}
        String kind3 = Core.detectKind(head3, false);
        String ext3 = Core.planExt(kind3);
        String level3 = oc.mode;
        File final3 = oc.merged;
        if ("ts".equals(kind3) && Core.cfgOn(cfg, "TS转MP4")) {
          File mp4 = Store.mergedFile(this, taskId, ".mp4");
          String why = Remux.remux(oc.merged, mp4);
          if (why == null) {
            final3 = mp4; ext3 = ".mp4";
            level3 = "偏移直写 + TS→MP4 无损重封装";
            r.size = mp4.length();
            log("[封装] 已无损重封装为 MP4（系统 MediaMuxer，不重编码）", 2);
          } else {
            log("[警告] MP4 重封装不可用（" + why + "），保留原生 .ts 产物", 3);
            level3 = oc.mode + "（TS，MP4 重封装不可用）";
          }
        }
        log("[3/3 发布] 写入系统默认下载文件夹（不再询问、不弹下载器）…", 1);
        try {
          r.path = Store.saveToDownloads(this, final3, task.title + ext3, Net.mimeOf(ext3));
          log("[OK] 正式文件: " + r.path + "  (" + Core.humanSize(r.size) + ")", 2);
        } catch (Exception e) {
          r.reason = "写入系统下载目录失败：" + e.getMessage();
          log("[!!] " + r.reason, 4);
          r.cache = failArchive(taskId, task, idx, cfg);
          return r;
        }
        r.subtitles = saveSubtitles(pl, task, cfg);
        r.level = level3;
        r.result = "SUCCESS";
        if (Core.cfgOn(cfg, "删除临时文件")) deleteTree(Store.taskDir(this, taskId));
        return r;
      }
      log("[回退] " + oc.reason + "；改用 V2 缓存分片→合并链路（功能不变）", 3);
    }

    /* ① 缓存分片 */
    int limit = Math.min(governor.current(), Math.max(1, pl.segments.size()));
    log("[1/3 缓存分片] " + pl.detail + "；并发自适应 起始 " + Core.cfgInt(cfg, "起始并发", 2)
        + " / 上限 " + limit + " / 下限 " + Core.cfgInt(cfg, "最小线程", 1), 1);
    log("  读超时 " + Core.cfgInt(cfg, "超时秒数", 45) + "s · 分片总时限 "
        + Core.cfgInt(cfg, "分片总超时", 180) + "s · 断点续传 "
        + (Core.cfgOn(cfg, "断点续传") ? "开" : "关")
        + "；分片仅写入应用私有缓存，不生成下载文件", 1);
    if (pl.hasMap && !downloadInit(pl, taskId, cfg)) {
      r.reason = "fMP4 init 分片（#EXT-X-MAP）下载失败：" + pl.mapUrl;
      log("[!!] " + r.reason, 4);
      r.cache = failArchive(taskId, task, idx, cfg);
      return r;
    }
    Stats st = downloadSegments(pl, taskId, limit, cfg);
    r.segmentsOnDisk = st.ok.get();
    if (st.failed.get() > 0 || st.ok.get() < pl.segments.size()) {
      r.reason = "分片下载失败 " + st.failed.get() + "/" + pl.segments.size() + " 个" + st.firstError();
      log("[!!] " + r.reason, 4);
      r.cache = failArchive(taskId, task, idx, cfg);
      return r;
    }
    String adj = governor.observe(st.timeout.get(), pl.segments.size(), true);
    if (adj != null) log("[线程] " + adj, 3);

    /* ② 合并 */
    log("[2/3 合并] 按序拼接缓存分片…", 1);
    String kind;
    File merged;
    try {
      byte[] head = new byte[16];
      File first = pl.hasMap ? Store.segFile(this, taskId, -1) : Store.segFile(this, taskId, 0);
      java.io.FileInputStream fis = new java.io.FileInputStream(first);
      try { fis.read(head); } finally { fis.close(); }
      kind = Core.detectKind(head, pl.hasMap);
      if ("unknown".equals(kind)) { r.reason = "合并产物无法识别分片格式（既非 MPEG-TS 也非 fMP4）"; log("[!!] " + r.reason, 4); r.cache = failArchive(taskId, task, idx, cfg); return r; }
      String ext = Core.planExt(kind);
      merged = Store.mergedFile(this, taskId, ext);
      File init = pl.hasMap ? Store.segFile(this, taskId, -1) : null;
      long n = Net.mergeFiles(this, taskId, pl.segments.size(), pl.hasMap, init, merged, cancelInterface());
      if (n < Core.minPlausibleSize(pl.segments.size())) {
        r.reason = "合并产物异常过小（" + Core.humanSize(n) + "），已拒绝生成空壳文件";
        log("[!!] " + r.reason, 4);
        r.cache = failArchive(taskId, task, idx, cfg);
        return r;
      }
      log("[2/3 合并] 完成：" + Core.humanSize(n) + "（" + kind + "）", 2);
      r.size = n;
    } catch (Exception e) {
      r.reason = "合并失败：" + e.getMessage();
      log("[!!] " + r.reason, 4);
      r.cache = failArchive(taskId, task, idx, cfg);
      return r;
    }

    /* TS → MP4 无损重封装（安卓原生 MediaMuxer，等价 ffmpeg -c copy） */
    File finalFile = merged;
    String ext = Core.planExt(kind);
    String level = "二进制合并（" + kind + "）";
    if ("ts".equals(kind) && Core.cfgOn(cfg, "TS转MP4")) {
      File mp4 = Store.mergedFile(this, taskId, ".mp4");
      String why = Remux.remux(merged, mp4);
      if (why == null) {
        finalFile = mp4; ext = ".mp4"; level = "TS→MP4 无损重封装";
        r.size = mp4.length();
        log("[2/3 合并] 已无损重封装为 MP4（系统 MediaMuxer，不重编码）", 2);
      } else {
        log("[警告] MP4 重封装不可用（" + why + "），保留原生 .ts 产物", 3);
        level = "二进制合并（TS，MP4 重封装不可用）";
      }
    }

    /* ③ 复制到系统默认下载文件夹（唯一正式文件，不再询问） */
    log("[3/3 复制] 写入系统默认下载文件夹…", 1);
    try {
      r.path = Store.saveToDownloads(this, finalFile, task.title + ext, Net.mimeOf(ext));
      log("[OK] 正式文件: " + r.path + "  (" + Core.humanSize(r.size) + ")", 2);
    } catch (Exception e) {
      r.reason = "写入系统下载目录失败：" + e.getMessage();
      log("[!!] " + r.reason, 4);
      r.cache = failArchive(taskId, task, idx, cfg);
      return r;
    }
    r.subtitles = saveSubtitles(pl, task, cfg);
    r.level = level;
    r.result = "SUCCESS";
    if (Core.cfgOn(cfg, "删除临时文件")) deleteTree(Store.taskDir(this, taskId));
    return r;
  }

  private String failArchive(String taskId, Core.Task task, int idx, Map<String, String> cfg) {
    if (Core.cfgOn(cfg, "失败缓存保留")) {
      File f = Store.archiveFailed(this, taskId, idx, task.title);
      log("[失败缓存] 该任务全部分片与日志已保留：" + f.getName() + "（failed 可查看）", 3);
      return f.getName();
    }
    deleteTree(Store.taskDir(this, taskId));
    return "";
  }

  private static void deleteTree(File f) {
    if (f == null || !f.exists()) return;
    if (f.isDirectory()) { File[] k = f.listFiles(); if (k != null) for (File x : k) deleteTree(x); }
    f.delete();
  }

  /* -------------------------------------------------------------- 探测层 */

  private Hls.Playlist analyze(String src, Map<String, String> cfg) throws IOException {
    String text = Net.readSourceText(this, src, cfg, cancelInterface());
    Hls.Playlist p = Hls.parse(text, src);
    if (p.isMaster) {
      Hls.Variant best = Hls.best(p);
      if (best == null) throw new IOException("master 无可用子播放列表");
      log("[探测] master 自动选择最高 SDR 配置：" + best.bandwidth + " bps "
          + best.width + "x" + best.height + " → " + best.url, 1);
      String child = Net.fetchText(this, best.url, cfg, cancelInterface());
      Hls.Playlist sub = Hls.parse(child, best.url);
      if (!sub.valid || sub.segments.isEmpty())
        throw new IOException("子播放列表下探失败（无分片）：" + best.url);
      sub.variants.addAll(p.variants);
      sub.subtitles.addAll(p.subtitles);
      sub.codec = p.codec;
      if (sub.problem.isEmpty()) sub.problem = Hls.problem(sub);
      p = sub;
    }
    if (!p.problem.isEmpty()) throw new IOException(p.problem);
    return p;
  }

  /* ------------------------------------------------------------ 分片下载 */

  /** fMP4/CMAF 的 #EXT-X-MAP init 分片单独缓存为 seg_-0001.bin，合并时前置 */
  private boolean downloadInit(Hls.Playlist pl, String taskId, Map<String, String> cfg) {
    File dest = Store.segFile(this, taskId, -1);
    String header = null;
    if (!pl.mapRange.isEmpty()) {
      long[] rr = Hls.rangeOf(pl.mapRange, 0);
      header = rr[0] + "-" + (rr[0] + Math.max(0, rr[1]) - 1);
    }
    for (int attempt = 1; attempt <= Core.CONNECT_TRIES; attempt++) {
      try {
        Net.fetchToFile(this, pl.mapUrl, cfg, header, dest, cancelInterface());
        if (dest.length() > 0) {
          log("[1/3 缓存分片] init 分片已缓存：" + Core.humanSize(dest.length()), 1);
          return true;
        }
      } catch (Exception e) {
        String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        if (attempt < Core.CONNECT_TRIES) {
          int d = Core.segmentRetryDelay(attempt, msg);
          log("[重试] init 分片失败（" + msg + "），" + d + " 秒后第 " + (attempt + 1) + " 次尝试", 3);
          if (!sleepInterruptible(d * 1000L)) return false;
        } else log("[!!] init 分片失败：" + msg, 4);
      }
    }
    return false;
  }

  private static class Stats {
    final AtomicInteger ok = new AtomicInteger(0);
    final AtomicInteger failed = new AtomicInteger(0);
    final AtomicInteger timeout = new AtomicInteger(0);
    final AtomicLong bytes = new AtomicLong(0);
    final List<String> errors = java.util.Collections.synchronizedList(new ArrayList<String>());
    String firstError() {
      if (errors.isEmpty()) return "";
      StringBuilder b = new StringBuilder("：");
      for (int i = 0; i < Math.min(3, errors.size()); i++) b.append(errors.get(i)).append("；");
      return b.toString();
    }
  }

  private Net.Cancel cancelInterface() {
    return new Net.Cancel() { public boolean isCancelled() { return cancelled.get(); } };
  }

  /* ---------------------------------------------------------------- V2 分片调度
   * 慢链路（实测 Cloudflare 分片 0.5~0.8MB，单连接 8~11s）下不再一次性开满并发：
   *   - 滑动窗口：每批只下发 window 个分片，批后按超时/失败实时降档，连续顺利再升档
   *   - 断点续传：Net.fetchSegment 失败时保留已写字节，下一轮 Range 续传，不从头重下
   *   - 串行补下：仍失败的分片改用 window=1 再跑一轮，彻底避开并发争抢
   * -------------------------------------------------------------------------- */

  private Stats downloadSegments(final Hls.Playlist pl, final String taskId,
                                 int limit, final Map<String, String> cfg) {
    final Stats st = new Stats();
    final int total = pl.segments.size();
    final Map<String, byte[]> keyCache = java.util.Collections.synchronizedMap(new HashMap<String, byte[]>());
    final Map<String, Long> rangeEnd = java.util.Collections.synchronizedMap(new HashMap<String, Long>());
    final Net.Cancel cancel = cancelInterface();
    final List<Integer> failedIdx = java.util.Collections.synchronizedList(new ArrayList<Integer>());

    int hi = Math.max(1, Math.min(limit, Core.cfgInt(cfg, "最大线程", 4)));
    int lo = Math.max(1, Math.min(hi, Core.cfgInt(cfg, "最小线程", 1)));
    int start = Core.cfgInt(cfg, "起始并发", 2);
    if (start <= 0) start = 2;
    final Core.AdaptiveWindow win = new Core.AdaptiveWindow(Math.min(start, hi), lo, hi);

    List<Integer> queue = new ArrayList<Integer>();
    for (int i = 0; i < total; i++) queue.add(Integer.valueOf(i));

    while (!queue.isEmpty() && !cancelled.get()) {
      final int w = Math.min(win.current(), queue.size());
      final List<Integer> batch = new ArrayList<Integer>(queue.subList(0, w));
      queue.subList(0, w).clear();
      final long t0 = System.currentTimeMillis();
      final long bytesBefore = st.bytes.get();
      final int timeoutBefore = st.timeout.get();
      final AtomicInteger wFail = new AtomicInteger(0);
      final AtomicInteger wOk = new AtomicInteger(0);
      ExecutorService pool = Executors.newFixedThreadPool(w);
      List<Future<?>> futures = new ArrayList<Future<?>>();

      for (int k = 0; k < batch.size(); k++) {
        final int i = batch.get(k).intValue();
        futures.add(pool.submit(new Callable<Void>() {
          public Void call() {
            if (cancelled.get()) return null;
            Hls.Segment seg = pl.segments.get(i);
            long prevEnd = 0;
            Long v = rangeEnd.get(seg.url);
            if (v != null) prevEnd = v.longValue();
            long[] rr = Hls.rangeOf(seg.range, prevEnd);
            if (!seg.range.isEmpty()) rangeEnd.put(seg.url, Long.valueOf(rr[0] + Math.max(0, rr[1])));
            boolean done = oneSegment(seg, taskId, cfg, keyCache, rr, st, cancel, false);
            if (done) {
              wOk.incrementAndGet();
              int n = st.ok.incrementAndGet();
              notifyProgress("cache", Math.round(n * 100f / total),
                  "① 缓存分片 " + n + "/" + total + " · " + Core.humanSize(st.bytes.get()));
            } else {
              wFail.incrementAndGet();
              st.failed.incrementAndGet();
              failedIdx.add(Integer.valueOf(i));
            }
            return null;
          }
        }));
      }
      for (Future<?> f : futures) {
        try { f.get(); } catch (Exception e) {
          if (!cancelled.get()) { wFail.incrementAndGet(); st.failed.incrementAndGet(); }
        }
      }
      pool.shutdownNow();
      long elapsed = System.currentTimeMillis() - t0;
      long bytes = st.bytes.get() - bytesBefore;
      String adj = win.observe(st.timeout.get() - timeoutBefore, wFail.get(),
                               wOk.get(), elapsed, Math.max(0, bytes));
      if (adj != null) log("[并发] " + adj, 3);
    }

    /* 串行 + 断点续传补下：把仍失败的分片逐条补齐，不再并发争抢带宽 */
    if (!failedIdx.isEmpty() && !cancelled.get()) {
      log("[补下] " + failedIdx.size() + " 个分片改用串行 + Range 断点续传补齐"
          + "（已缓存字节不重下）", 3);
      List<Integer> retry = new ArrayList<Integer>(failedIdx);
      for (int k = 0; k < retry.size() && !cancelled.get(); k++) {
        int i = retry.get(k).intValue();
        Hls.Segment seg = pl.segments.get(i);
        long prevEnd = 0;
        Long v = rangeEnd.get(seg.url);
        if (v != null) prevEnd = v.longValue();
        long[] rr = Hls.rangeOf(seg.range, prevEnd);
        boolean done = oneSegment(seg, taskId, cfg, keyCache, rr, st, cancel, true);
        if (done) {
          st.failed.decrementAndGet();
          int n = st.ok.incrementAndGet();
          notifyProgress("cache", Math.round(n * 100f / total),
              "① 缓存分片 " + n + "/" + total + " · " + Core.humanSize(st.bytes.get()));
        }
      }
    }
    return st;
  }

  private boolean oneSegment(Hls.Segment seg, String taskId, Map<String, String> cfg,
                             Map<String, byte[]> keyCache, long[] rr,
                             Stats st, Net.Cancel cancel, boolean rescue) {
    int tries = Math.max(1, Core.cfgInt(cfg, "重试次数", 4));
    for (int attempt = 1; attempt <= tries; attempt++) {
      if (cancelled.get()) return false;
      try {
        File dest = Store.segFile(this, taskId, seg.index);
        long before = dest.exists() ? dest.length() : 0;
        byte[] plain;
        if (!seg.range.isEmpty()) {
          String header = rr[0] + "-" + (rr[0] + Math.max(0, rr[1]) - 1);
          byte[] all = Net.fetchBytes(this, seg.url, cfg, header, cancel);
          if (rr[1] > 0 && all.length > rr[1]) {
            byte[] cut = new byte[(int) rr[1]];
            System.arraycopy(all, 0, cut, 0, (int) rr[1]);
            all = cut;
          }
          plain = all;
        } else {
          Net.SegmentResult got = Net.fetchSegment(this, seg.url, cfg, null, dest, cancel);
          if (rescue && got.resumed)
            log("[补下] 分片 " + seg.index + " 从 " + Core.humanSize(before) + " 处续传完成", 2);
          plain = null;
        }
        if (seg.key != null) {
          if (plain == null) plain = Store.readAll(this, dest.getAbsolutePath());
          byte[] key = keyCache.get(seg.key.uri);
          if (key == null) {
            key = seg.key.uri.startsWith("content://") || seg.key.uri.startsWith("/")
                ? Store.readAll(this, seg.key.uri)
                : Net.fetchBytes(this, seg.key.uri, cfg, null, cancel);
            keyCache.put(seg.key.uri, key);
          }
          Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
          cipher.init(Cipher.DECRYPT_MODE,
              new SecretKeySpec(key, "AES"),
              new IvParameterSpec(Hls.aesIv(seg.key.iv, seg.seq)));
          plain = cipher.doFinal(plain);
        }
        if (plain != null) {
          FileOutputStream fo = new FileOutputStream(dest);
          try { fo.write(plain); fo.flush(); } finally { fo.close(); }
        }
        st.bytes.addAndGet(dest.length());
        return true;
      } catch (Exception e) {
        String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        if (Core.classifyError(msg).equals("transport")) st.timeout.incrementAndGet();
        if (attempt < tries) {
          int d = Core.segmentRetryDelay(attempt, msg);
          String tag = rescue ? "[补下]" : "[重试]";
          log(tag + " 分片 " + seg.index + " " + Core.classifyError(msg)
              + "（" + msg + "），" + d + " 秒后第 " + (attempt + 1) + " 次尝试"
              + (Core.cfgOn(cfg, "断点续传") ? "，已缓存字节将续传" : ""), 3);
          if (!sleepInterruptible(d * 1000L)) return false;
          continue;
        }
        String tail = "分片 " + seg.index + "：" + msg;
        if (!rescue) st.errors.add(tail);
        log("[!!] " + (rescue ? "补下仍失败：" : "分片 " + seg.index + " 失败：") + msg, 4);
        return false;
      }
    }
    return false;
  }

  /** 可中断睡眠：stop 立即生效，不会像网页版那样卡死在 15/30 秒退避里 */
  private boolean sleepInterruptible(long ms) {
    long end = System.currentTimeMillis() + ms;
    while (System.currentTimeMillis() < end) {
      if (cancelled.get()) return false;
      try { Thread.sleep(Math.min(200L, end - System.currentTimeMillis())); }
      catch (InterruptedException e) { return false; }
    }
    return !cancelled.get();
  }

  /* ---------------------------------------------------------------- 字幕 */

  private List<String> saveSubtitles(Hls.Playlist pl, Core.Task task, Map<String, String> cfg) {
    List<String> made = new ArrayList<String>();
    for (int i = 0; i < pl.subtitles.size(); i++) {
      Hls.Subtitle tr = pl.subtitles.get(i);
      try {
        String text = Net.fetchText(this, tr.url, cfg, cancelInterface());
        String content = text;
        if (text.contains("#EXTM3U") || text.contains("#EXTINF")) {
          Hls.Playlist sub = Hls.parse(text, tr.url);
          StringBuilder b = new StringBuilder();
          for (Hls.Segment s : sub.segments)
            b.append(Net.fetchText(this, s.url, cfg, cancelInterface())).append('\n');
          content = b.toString();
        }
        String srt = Core.vttToSrt(content);
        if (srt.trim().isEmpty()) throw new IOException("字幕内容为空");
        String suffix = pl.subtitles.size() > 1 ? "." + (tr.lang.isEmpty() ? String.valueOf(i + 1) : tr.lang) : "";
        File tmp = new File(getCacheDir(), "sub_" + System.nanoTime() + ".srt");
        FileOutputStream f = new FileOutputStream(tmp);
        try { f.write(srt.getBytes("UTF-8")); } finally { f.close(); }
        String p = Store.saveToDownloads(this, tmp, task.title + suffix + ".srt", "text/plain");
        tmp.delete();
        made.add(p);
        log("[字幕] 轨 [" + tr.lang + "] 转为 SRT（独立输出，不内嵌）：" + p, 1);
      } catch (Exception e) {
        log("[警告] 字幕轨 [" + tr.lang + "] 失败（不影响视频）：" + e, 3);
      }
    }
    return made;
  }
}
