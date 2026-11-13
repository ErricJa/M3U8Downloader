package com.erricja.m3u8dl;

/* ===========================================================================
 * M3U8 批量下载器 · 安卓版  版本：V3  ——  TS → MP4 无损重封装
 *
 * 桌面端用 ffmpeg 做 remux；Windows exe 无法在安卓运行，本模块改用系统自带的
 * MediaExtractor + MediaMuxer（API 18+，零第三方依赖、零重编码、不占内存），
 * 等价于 ffmpeg -i in.ts -c copy out.mp4。
 * 若设备不支持该编码或时间戳异常，返回失败原因，由上层保留原始 .ts 并如实记录。
 * ========================================================================= */
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import java.io.File;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;

public final class Remux {
  private Remux() {}
  private static final int BUFFER_MIN = 64 * 1024;
  private static final int BUFFER_MAX = 8 * 1024 * 1024;

  /** @return null 表示成功；否则返回失败原因（调用方保留 .ts 原始产物） */
  public static String remux(File src, File dst) {
    if (src == null || !src.exists() || src.length() == 0) return "源文件为空";
    MediaMuxer mux = null;
    try {
      MediaExtractor ex = new MediaExtractor();
      ex.setDataSource(src.getAbsolutePath());
      int trackCount = ex.getTrackCount();
      if (trackCount == 0) return "未检测到可封装的音视频轨";

      mux = new MediaMuxer(dst.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
      Map<Integer, Integer> indexMap = new HashMap<Integer, Integer>();
      for (int i = 0; i < trackCount; i++) {
        MediaFormat fmt = ex.getTrackFormat(i);
        String mime = fmt.containsKey(MediaFormat.KEY_MIME) ? fmt.getString(MediaFormat.KEY_MIME) : "";
        if (!mime.startsWith("video/") && !mime.startsWith("audio/")) continue;
        indexMap.put(i, mux.addTrack(fmt));
      }
      if (indexMap.isEmpty()) return "未检测到受支持的音视频编码";
      mux.start();

      for (Map.Entry<Integer, Integer> e : indexMap.entrySet()) {
        int track = e.getKey();
        int outIndex = e.getValue();
        MediaFormat fmt = ex.getTrackFormat(track);
        int size = BUFFER_MIN * 4;
        try {
          if (fmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE))
            size = fmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE);
        } catch (Exception ignore) { }
        size = Math.max(BUFFER_MIN, Math.min(size, BUFFER_MAX));
        ByteBuffer buf = ByteBuffer.allocateDirect(size);
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

        ex.selectTrack(track);
        int n;
        while ((n = ex.readSampleData(buf, 0)) >= 0) {
          if (n > 0) {
            buf.position(0);
            buf.limit(n);
            long pts = ex.getSampleTime();
            int flags = (ex.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
            info.set(0, n, Math.max(0, pts), flags);
            mux.writeSampleData(outIndex, buf, info);
          }
          if (!ex.advance()) break;
        }
        ex.unselectTrack(track);
      }
      mux.stop();
      mux.release();
      mux = null;
      ex.release();
      if (!dst.exists() || dst.length() < 1024) {
        dst.delete();
        return "封装产物过小（可能源流缺少可识别帧）";
      }
      return null;
    } catch (Throwable t) {
      String why = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
      try { if (mux != null) mux.release(); } catch (Exception ignore) { }
      if (dst != null && dst.exists()) dst.delete();
      return why;
    }
  }

  /** WebVTT → SRT 已归入纯逻辑层 Core.vttToSrt，供 DownloadService 与单元测试共用 */
  public static String vttToSrt(String vtt) { return Core.vttToSrt(vtt); }
}
