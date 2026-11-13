package com.erricja.m3u8dl;

/* ===========================================================================
 * M3U8 批量下载器 · 安卓版  版本：V3  ——  随机写出层 / 分片状态持久化
 *
 * 参考 M3U8Loader_1.3.177 的 FileWriter + writer/Writer + NativeFile + UriFile：
 *   - 先由预探测得到每个分片大小，累加算出各分片在最终文件里的绝对偏移；
 *   - resize(total) 一次性预分配最终文件（RandomAccessFile.setLength），
 *     使磁盘上从头到尾只有一份正片数据；
 *   - Worker 边下边 write(buffer, offset)，不再产生 N 个分片缓存文件，
 *     也取消「② 合并」阶段 —— 合并由偏移写入天然完成；
 *   - NativeFile 用 rwd + fd.sync 保证断电/杀进程后已写字节可靠落盘；
 *   - UriFile 用 SAF ParcelFileDescriptor 的 FileChannel.position(offset)，
 *     为「直接写入系统下载目录」提供可选零复制路径。
 *   - Saver/Loader 的 .lst 分片级状态：记录每个分片 size / loaded / done，
 *     中断后从 loaded 处 Range 续传，不重复下载。
 *
 * V3 在此之上加了：产物大小必须等于预分配总大小、TS 同步字节校验、
 * 空壳文件保护、状态文件原子替换。
 * ========================================================================= */
import android.content.Context;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class DirectWriter {
  private DirectWriter() {}

  /** 计算每个分片在最终文件中的绝对偏移（参考 FileWriter.write 的 off 累加） */
  public static long[] offsets(long[] sizes) {
    return Core.offsetsOf(sizes);
  }

  public static long totalOf(long[] sizes) {
    return Core.totalOf(sizes);
  }

  /** 随机写接口：参考 writer.Writer */
  public interface Writer {
    void write(byte[] buf, int len, long offset) throws IOException;
    void truncate(long size) throws IOException;
    long size() throws IOException;
    void sync() throws IOException;
    void close();
  }

  /** 私有文件实现：参考 writer.NativeFile（RandomAccessFile "rwd" + fd.sync） */
  public static final class NativeWriter implements Writer {
    private final RandomAccessFile raf;
    public NativeWriter(File f) throws IOException {
      raf = new RandomAccessFile(f, "rwd");
    }
    public synchronized void write(byte[] buf, int len, long offset) throws IOException {
      raf.seek(offset);
      raf.write(buf, 0, len);
    }
    public void truncate(long size) throws IOException { raf.setLength(size); }
    public long size() throws IOException { return raf.length(); }
    public void sync() throws IOException { raf.getFD().sync(); }
    public void close() { try { raf.close(); } catch (Exception ignore) {} }
  }

  /** SAF / MediaStore 实现：参考 writer.UriFile（FileChannel.position + truncate） */
  public static final class UriWriter implements Writer {
    private final ParcelFileDescriptor pfd;
    private final FileChannel ch;
    public UriWriter(Context c, Uri uri) throws IOException {
      pfd = c.getContentResolver().openFileDescriptor(uri, "rw");
      if (pfd == null) throw new IOException("无法以 rw 打开 " + uri);
      ch = new FileOutputStream(pfd.getFileDescriptor()).getChannel();
    }
    public synchronized void write(byte[] buf, int len, long offset) throws IOException {
      ch.position(offset);
      ByteBuffer bb = ByteBuffer.wrap(buf, 0, len);
      while (bb.hasRemaining()) ch.write(bb);
    }
    public void truncate(long size) throws IOException { ch.truncate(size); }
    public long size() throws IOException { return ch.size(); }
    public void sync() throws IOException { pfd.getFileDescriptor().sync(); }
    public void close() {
      try { ch.close(); } catch (Exception ignore) {}
      try { pfd.close(); } catch (Exception ignore) {}
    }
  }

  /* ---------------------------------------------------- 分片级状态（续传） */

  public static final class JobState {
    public final String src;
    public final int count;
    public final long[] sizes;
    public final long[] loaded;
    public final boolean[] done;

    public JobState(String src, long[] sizes) {
      this.src = src == null ? "" : src;
      this.count = sizes.length;
      this.sizes = sizes;
      this.loaded = new long[count];
      this.done = new boolean[count];
    }

    private JobState(String src, int count, long[] sizes, long[] loaded, boolean[] done) {
      this.src = src; this.count = count;
      this.sizes = sizes; this.loaded = loaded; this.done = done;
    }

    /** 单行格式：V3|src|n|size,loaded,done;size,loaded,done;... */
    public String serialize() {
      StringBuilder b = new StringBuilder();
      b.append("V3|").append(src.replace("|", "%7C")).append('|').append(count).append('|');
      for (int i = 0; i < count; i++) {
        b.append(sizes[i]).append(',').append(loaded[i]).append(',')
            .append(done[i] ? '1' : '0').append(';');
      }
      return b.toString();
    }

    public static JobState parse(String s) {
      if (s == null || !s.startsWith("V3|")) return null;
      String[] h = s.split("\\|", 4);
      if (h.length < 4) return null;
      try {
        int n = Integer.parseInt(h[2]);
        long[] sz = new long[n], ld = new long[n];
        boolean[] dn = new boolean[n];
        String[] items = h[3].split(";");
        for (int i = 0; i < n && i < items.length; i++) {
          String[] f = items[i].split(",");
          if (f.length < 3) return null;
          sz[i] = Long.parseLong(f[0]);
          ld[i] = Long.parseLong(f[1]);
          dn[i] = "1".equals(f[2]);
        }
        return new JobState(h[1].replace("%7C", "|"), n, sz, ld, dn);
      } catch (Exception e) { return null; }
    }

    public int pending() {
      int k = 0;
      for (int i = 0; i < count; i++) if (!done[i]) k++;
      return k;
    }

    public long writtenBytes() {
      long n = 0;
      for (int i = 0; i < count; i++) n += loaded[i];
      return n;
    }
  }

  public static JobState loadState(File f, String src, long[] sizes) {
    try {
      byte[] b = new byte[(int) f.length()];
      java.io.FileInputStream in = new java.io.FileInputStream(f);
      try { int n = in.read(b); if (n <= 0) return new JobState(src, sizes); }
      finally { in.close(); }
      JobState st = JobState.parse(new String(b, 0, b.length, "UTF-8"));
      if (st == null || st.count != sizes.length || !st.src.equals(src))
        return new JobState(src, sizes);
      for (int i = 0; i < sizes.length; i++) {
        if (st.sizes[i] != sizes[i]) return new JobState(src, sizes);
      }
      return st;
    } catch (Exception e) { return new JobState(src, sizes); }
  }

  /** 原子替换写状态，避免进程被杀时留下半截文件 */
  public static void saveState(File f, JobState st) {
    File tmp = new File(f.getAbsolutePath() + ".tmp");
    try {
      FileOutputStream out = new FileOutputStream(tmp);
      try {
        out.write(st.serialize().getBytes("UTF-8"));
        out.flush();
        out.getFD().sync();
      } finally { out.close(); }
      if (f.exists() && !f.delete()) return;
      tmp.renameTo(f);
    } catch (Exception ignore) {
      try { tmp.delete(); } catch (Exception ignore2) {}
    }
  }

  /** 产物校验：大小 / 空壳 / TS 同步字节或 fMP4 ftyp */
  public static String verify(File f, long expect, int segments, boolean hasMap) {
    if (!f.isFile()) return "正片文件不存在";
    long n = f.length();
    if (n != expect) return "产物大小 " + Core.humanSize(n) + " 与预分配 "
        + Core.humanSize(expect) + " 不符（分片可能未写满）";
    if (n < Core.minPlausibleSize(segments))
      return "产物异常过小 " + Core.humanSize(n) + "，已拒绝生成空壳文件";
    try {
      byte[] head = new byte[16];
      java.io.FileInputStream in = new java.io.FileInputStream(f);
      try { in.read(head); } finally { in.close(); }
      String kind = Core.detectKind(head, hasMap);
      if ("unknown".equals(kind))
        return "产物格式无法识别（既非 MPEG-TS 也非 fMP4）";
    } catch (Exception e) { return "产物校验失败：" + e.getMessage(); }
    return null;
  }
}
