package com.erricja.m3u8dl;

/* ===========================================================================
 * M3U8 批量下载器 · 安卓版  版本：V3  ——  主下载链路（偏移直写模型）
 *
 * 参考 M3U8Loader_1.3.177 的 Downloader / Pool / Worker / FileWriter，重写
 * 原「① 缓存 N 个分片文件 → ② 合并 → ③ 复制」三段链路为：
 *
 *   ① 预探测：并发 HEAD 取每个分片 Content-Length（参考 preloadSize）
 *   ② 直写正片：累加算出各分片绝对偏移，预分配最终文件；Pool 里的 Worker
 *      各自 connect(loaded) 断点续传，边下边 writeAt(offset)（参考
 *      FileWriter.write / NativeFile），无分片缓存文件、无合并阶段
 *   ③ 发布：校验大小/TS 同步字节/空壳后，由 DownloadService 转封装并
 *      写入系统默认下载文件夹（用户要求：不再询问、直接保存）
 *
 * 相对 V2 的收益：
 *   - 磁盘只写一份数据（V2 需 N 个分片 + 1 个合并文件 + 1 份发布拷贝）
 *   - 正片大小在开工前即确定，杜绝上集 0.9 KB 空壳
 *   - 分片级状态持久化，中断后 Range 续传，不重复下载
 *   - 慢链路滑动窗口 + 短退避 + 串行补下全部保留
 *
 * 安全回退：加密分片 / EXT-X-BYTERANGE / 子播放列表 / fMP4 init 分片等
 * 非「一 URL 一完整分片」场景，或尺寸探测不全时，自动回退 V2 的
 * 缓存分片→合并路径（功能不丢失），并在日志中写明回退理由。
 * ========================================================================= */
import android.content.Context;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public final class DirectPath {
  private DirectPath() {}

  private static final int BUF = 32768;
  private static final int FLUSH = 65536;

  public interface Sink {
    void log(String line, int level);
    void progress(String stage, int percent, String text);
    boolean cancelled();
  }

  public static final class Outcome {
    public boolean ok = false;
    public boolean fallback = false;
    public String reason = "";
    public String mode = "";
    public File merged;
    public long size = 0;
    public int segments = 0;
    public int probed = 0;
    public long bytes = 0;
  }

  private static final class Stats {
    final AtomicInteger ok = new AtomicInteger(0);
    final AtomicInteger failed = new AtomicInteger(0);
    final AtomicInteger timeout = new AtomicInteger(0);
    final AtomicLong bytes = new AtomicLong(0);
    final List<String> errors = Collections.synchronizedList(new ArrayList<String>());
    String firstError() { return errors.isEmpty() ? "" : "（首因：" + errors.get(0) + "）"; }
  }

  /** 是否适用偏移直写：要求每个分片都是独立、完整、未加密的 URL */
  public static boolean applicable(Hls.Playlist pl, Map<String, String> cfg) {
    if (!Core.cfgOn(cfg, "预探测分片") || !Core.cfgOn(cfg, "偏移直写")) return false;
    if (pl == null || pl.segments.isEmpty() || pl.hasMap) return false;
    for (Hls.Segment s : pl.segments) {
      if (s == null || s.url == null || s.url.isEmpty()) return false;
      if (!s.range.isEmpty()) return false;                       // BYTE RANGE 共享 URL
      if (s.key != null && !"NONE".equalsIgnoreCase(s.key.method)) return false;
      String low = s.url.toLowerCase(java.util.Locale.US);
      if (low.contains(".m3u8") || low.contains(".m3u")) return false; // 子播放列表
    }
    return true;
  }

  public static Outcome run(Context c, Hls.Playlist pl, String taskId,
                            Map<String, String> cfg, String referer, Sink sink) {
    Outcome out = new Outcome();
    out.segments = pl.segments.size();
    if (!applicable(pl, cfg)) {
      out.fallback = true;
      out.reason = "当前播放列表含加密分片 / BYTERANGE / 子列表 / init 分片，或配置未开启直写";
      return out;
    }

    final int n = pl.segments.size();
    final String[] urls = new String[n];
    for (int i = 0; i < n; i++) urls[i] = pl.segments.get(i).url;

    /* ① 预探测分片尺寸（参考 Downloader.preloadSize） */
    int probeConc = Math.max(1, Math.min(12, Core.cfgInt(cfg, "探测并发", 8)));
    sink.log("[1/3 预探测] " + n + " 个分片，并发 " + probeConc
        + "；ClientBuilder 解析远程主机 + HEAD 取 Content-Length", 1);
    final long[] sizes = new long[n];
    ExecutorService probePool = Executors.newFixedThreadPool(Math.min(probeConc, n));
    List<Future<long[]>> pf = new ArrayList<Future<long[]>>();
    for (int i = 0; i < n; i++) {
      final int idx = i;
      pf.add(probePool.submit(new Callable<long[]>() {
        public long[] call() {
          long[] r = new long[]{idx, -1L};
          try { r[1] = Client.probe(c, urls[idx], cfg, referer); }
          catch (Exception e) { r[1] = -1L; }
          return r;
        }
      }));
    }
    int known = 0;
    for (Future<long[]> f : pf) {
      try {
        long[] r = f.get();
        sizes[(int) r[0]] = r[1];
        if (r[1] > 0) known++;
      } catch (Exception e) { /* 保持 -1 */ }
    }
    probePool.shutdownNow();
    out.probed = known;
    long total = DirectWriter.totalOf(sizes);
    sink.log("[1/3 预探测] 尺寸已知 " + known + "/" + n + " 个，合计 "
        + Core.humanSize(total) + "（含主机重定向后的最终地址）", 2);
    if (known != n || total <= 0) {
      out.fallback = true;
      out.reason = "分片尺寸探测不全（" + known + "/" + n + "），回退缓存分片→合并路径";
      sink.log("[回退] " + out.reason, 3);
      return out;
    }

    /* ② 预分配 + Worker 池按绝对偏移直写 */
    File dir = Store.taskDir(c, taskId);
    File outFile = new File(dir, "v3_direct.bin");
    File stateFile = new File(dir, "v3_state.txt");
    final long[] offsets = DirectWriter.offsets(sizes);
    DirectWriter.JobState state = DirectWriter.loadState(stateFile, pl.detail + "|" + n, sizes);
    DirectWriter.Writer w = null;
    try {
      w = new DirectWriter.NativeWriter(outFile);
      w.truncate(total);
    } catch (Exception e) {
      out.fallback = true;
      out.reason = "预分配正片失败：" + e.getMessage();
      if (w != null) w.close();
      return out;
    }
    sink.log("[2/3 直写正片] 预分配 " + Core.humanSize(total)
        + "；Worker 按绝对偏移并发写入最终文件（不生成分片缓存、无合并步骤）", 1);
    sink.log("  模型：ClientBuilder / 手工跨主机重定向 / gzip / Range 续传 / 半缓冲读"
        + " / 分片级状态持久化", 1);

    final Stats st = new Stats();
    final DirectWriter.Writer writer = w;
    final DirectWriter.JobState job = state;
    final Map<String, String> conf = cfg;
    final String ref = referer;
    final Context ctx = c;
    int hi = Math.max(1, Math.min(Core.cfgInt(cfg, "最大线程", 4), n));
    int lo = Math.max(1, Math.min(hi, Core.cfgInt(cfg, "最小线程", 1)));
    int start = Math.max(1, Core.cfgInt(cfg, "起始并发", 2));
    final Core.AdaptiveWindow win = new Core.AdaptiveWindow(Math.min(start, hi), lo, hi);

    List<Integer> queue = new ArrayList<Integer>();
    for (int i = 0; i < n; i++) if (!job.done[i]) queue.add(Integer.valueOf(i));
    int completed = n - queue.size();
    if (completed > 0)
      sink.log("  [续传] 检测到 " + completed + " 个已完成分片，跳过不重下", 2);

    final List<Integer> failedIdx = Collections.synchronizedList(new ArrayList<Integer>());
    while (!queue.isEmpty() && !sink.cancelled()) {
      int wsize = Math.min(win.current(), queue.size());
      final List<Integer> batch = new ArrayList<Integer>(queue.subList(0, wsize));
      queue.subList(0, wsize).clear();
      long t0 = System.currentTimeMillis();
      int to0 = st.timeout.get(), f0 = st.failed.get();
      long b0 = st.bytes.get();
      ExecutorService pool = Executors.newFixedThreadPool(batch.size());
      List<Future<?>> fs = new ArrayList<Future<?>>();
      for (Integer ii : batch) {
        final int i = ii.intValue();
        fs.add(pool.submit(new Callable<Void>() {
          public Void call() {
            boolean ok = worker(ctx, urls[i], sizes[i], offsets[i], i,
                writer, job, stateFile, conf, ref, sink, st, false);
            if (ok) {
              st.ok.incrementAndGet();
              int done = st.ok.get() + completed;
              sink.progress("write", Math.round(done * 100f / n),
                  "② 直写正片 " + done + "/" + n + " · " + Core.humanSize(st.bytes.get()));
            } else { st.failed.incrementAndGet(); failedIdx.add(Integer.valueOf(i)); }
            return null;
          }
        }));
      }
      for (Future<?> f : fs) {
        try { f.get(); } catch (Exception e) {
          if (!sink.cancelled()) st.failed.incrementAndGet();
        }
      }
      pool.shutdownNow();
      String adj = win.observe(st.timeout.get() - to0, st.failed.get() - f0,
          Math.max(0, batch.size() - (st.failed.get() - f0)),
          System.currentTimeMillis() - t0, Math.max(0, st.bytes.get() - b0));
      if (adj != null) sink.log("  [并发] " + adj, 3);
      sink.log("  进度 " + (st.ok.get() + completed) + "/" + n + " 分片 · 已写 "
          + Core.humanSize(job.writtenBytes()) + " · 并发 " + win.current(), 1);
    }

    /* 串行 + 续传补下（参考 V2 的二次补下，也对应 Pool 的 errorRepeat） */
    if (!failedIdx.isEmpty() && !sink.cancelled()) {
      sink.log("  [补下] " + failedIdx.size() + " 个分片改用串行 + Range 续传补齐", 3);
      for (Integer ii : new ArrayList<Integer>(failedIdx)) {
        boolean ok = worker(ctx, urls[ii], sizes[ii], offsets[ii], ii,
            writer, job, stateFile, conf, ref, sink, st, true);
        if (ok) {
          st.failed.decrementAndGet();
          failedIdx.remove(ii);
          sink.log("  [补下] 分片 " + ii + " 已完成", 2);
        }
      }
    }

    try { writer.sync(); } catch (Exception ignore) {}
    writer.close();
    out.bytes = st.bytes.get();
    out.size = outFile.length();
    out.mode = "偏移直写（预探测 + 预分配）";

    if (sink.cancelled()) { out.reason = "已停止"; return out; }
    if (st.failed.get() > 0) {
      out.reason = "分片下载失败 " + st.failed.get() + "/" + n + " 个" + st.firstError();
      return out;
    }

    /* ③ 校验（发布由 DownloadService 完成） */
    String bad = DirectWriter.verify(outFile, total, n, false);
    if (bad != null) { out.reason = bad; return out; }
    sink.log("[校验] " + Core.humanSize(out.size) + " · 大小与预分配一致"
        + " · MPEG-TS 同步字节正常 · 无空壳", 2);
    out.ok = true;
    out.merged = outFile;
    return out;
  }

  /** 单个分片 Worker：参考 Worker.run + FileWriter.write */
  private static boolean worker(Context c, String url, long expect, long offset,
                                int index, DirectWriter.Writer w,
                                DirectWriter.JobState st, File stateFile,
                                Map<String, String> cfg, String referer,
                                Sink sink, Stats stats, boolean rescue) {
    if (st.done[index]) return true;
    int tries = Math.max(1, Core.cfgInt(cfg, "重试次数", 4));
    long loaded = Math.max(0, st.loaded[index]);
    if (loaded >= expect && expect > 0) loaded = expect - 1;   // 参考 Worker 的边界处理

    for (int attempt = 1; attempt <= tries; attempt++) {
      if (sink.cancelled()) return false;
      long t0 = System.currentTimeMillis();
      Client.Source src = null;
      try {
        src = Client.open(c, url, cfg, referer);
        Client.Reply rep = src.connect(loaded);
        if (rep.code == 416) {                 // 已完整
          st.loaded[index] = expect; st.done[index] = true;
          DirectWriter.saveState(stateFile, st);
          src.close();
          return true;
        }
        if (rep.restarted) loaded = 0;        // 服务器忽略 Range，从头写
        long totalHint = rep.total > 0 ? rep.total : expect;
        long deadline = t0 + Math.max(30000L, Core.cfgInt(cfg, "分片总超时", 180) * 1000L);
        long pos = offset + loaded;
        byte[] buf = new byte[BUF];
        ByteArrayOutputStream acc = new ByteArrayOutputStream(FLUSH + BUF);
        long got = 0;
        int n;
        while ((n = src.read(buf)) > 0) {
          if (sink.cancelled()) throw new IOException("已停止");
          if (System.currentTimeMillis() > deadline)
            throw new IOException("分片总时限已到，已写 " + Core.humanSize(pos - offset) + " 字节");
          acc.write(buf, 0, n);
          got += n;
          if (acc.size() >= FLUSH) {
            byte[] chunk = acc.toByteArray();
            w.write(chunk, chunk.length, pos);
            pos += chunk.length;
            st.loaded[index] = pos - offset;
            stats.bytes.addAndGet(chunk.length);
            acc.reset();
          }
        }
        if (acc.size() > 0) {
          byte[] chunk = acc.toByteArray();
          w.write(chunk, chunk.length, pos);
          pos += chunk.length;
          st.loaded[index] = pos - offset;
          stats.bytes.addAndGet(chunk.length);
          acc.reset();
        }
        long written = pos - offset;
        if (expect > 0 && written != expect)
          throw new IOException("传输不完整（" + written + "/" + expect + " 字节）");
        if (totalHint > 0 && written != totalHint && expect <= 0)
          throw new IOException("传输不完整（" + written + "/" + totalHint + " 字节）");
        st.loaded[index] = written;
        st.done[index] = true;
        DirectWriter.saveState(stateFile, st);
        if (rescue && loaded > 0)
          sink.log("  [补下] 分片 " + index + " 从 " + Core.humanSize(loaded) + " 处续传完成", 2);
        return true;
      } catch (Exception e) {
        String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        String kind = Core.classifyError(msg);
        if ("transport".equals(kind)) stats.timeout.incrementAndGet();
        DirectWriter.saveState(stateFile, st);
        if (attempt >= tries) {
          String tail = "分片 " + index + "：" + msg;
          if (!rescue) stats.errors.add(tail);
          sink.log("[!!] " + (rescue ? "补下仍失败：" : "分片 " + index + " 失败：") + msg, 4);
          return false;
        }
        int d = Core.segmentRetryDelay(attempt, msg);
        sink.log((rescue ? "[补下]" : "[重试]") + " 分片 " + index + " " + kind
            + "（" + msg + "），" + d + " 秒后第 " + (attempt + 1) + " 次尝试"
            + (Core.cfgOn(cfg, "断点续传") ? "，已写字节续传" : ""), 3);
        long end = System.currentTimeMillis() + d * 1000L;
        while (System.currentTimeMillis() < end) {
          if (sink.cancelled()) return false;
          try { Thread.sleep(Math.min(200L, end - System.currentTimeMillis())); }
          catch (InterruptedException ie) { return false; }
        }
        loaded = Math.max(0, st.loaded[index]);   // 从已落盘处续传
      } finally {
        if (src != null) src.close();
      }
    }
    return false;
  }
}
