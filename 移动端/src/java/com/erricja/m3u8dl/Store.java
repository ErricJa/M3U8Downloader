package com.erricja.m3u8dl;

/* ===========================================================================
 * M3U8 批量下载器 · 安卓版  版本：V3  ——  本地文件适配 / 分片缓存 / 系统下载目录
 *
 * 移动端适配（相对桌面端 Windows 路径模型）：
 *   - 本地 m3u8 / TXT 清单改用 SAF(content://) + ContentResolver 读取，兼容 file:// 与绝对路径
 *   - 清单内相对引用按清单所在目录解析（content documentId 同级构造）
 *   - 支持 UTF-8 / UTF-16 BOM / GBK 记事本清单
 *   - ① 分片只写应用私有缓存 ffmpeg temp/；② 合并为私有临时文件；
 *     ③ 唯一正式产物通过 MediaStore.Downloads 复制到系统默认下载文件夹（不再询问）
 *   - 安卓 10+ 分区存储无需 WRITE_EXTERNAL_STORAGE；安卓 9- 走公共 Download 目录
 * ========================================================================= */
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.util.ArrayList;
import java.util.List;

public final class Store {
  private Store() {}
  private static final String TAG = "M3U8DL/Store";

  /* ------------------------------------------------------------ 路径与缓存 */

  public static String systemDownloadPath() {
    try {
      return Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
          .getAbsolutePath();
    } catch (Throwable t) { return "/storage/emulated/0/Download"; }
  }

  public static File cacheRoot(Context c) {
    File base = c.getExternalCacheDir();
    if (base == null) base = c.getCacheDir();
    File d = new File(base, Core.TEMP_DIR_NAME);
    if (!d.exists()) d.mkdirs();
    return d;
  }

  public static File taskDir(Context c, String taskId) {
    File d = new File(cacheRoot(c), taskId);
    if (!d.exists()) d.mkdirs();
    return d;
  }

  public static File segFile(Context c, String taskId, int index) {
    return new File(taskDir(c, taskId), String.format("seg_%05d.bin", index));
  }

  public static File mergedFile(Context c, String taskId, String ext) {
    return new File(taskDir(c, taskId), "merged" + ext);
  }

  /** 失败缓存归档：与桌面端「失败缓存_」命名一致，长期保留供排查 */
  public static File archiveFailed(Context c, String taskId, int idx, String title) {
    File src = taskDir(c, taskId);
    File dst = new File(cacheRoot(c), Core.FAILED_CACHE_PREFIX + Core.stamp()
        + "_" + (idx < 10 ? "0" + idx : String.valueOf(idx)) + "_" + Core.safeName(title, "task"));
    if (src.exists() && src.renameTo(dst)) return dst;
    return src;
  }

  public static List<String> listFailedCaches(Context c) {
    List<String> out = new ArrayList<String>();
    File[] fs = cacheRoot(c).listFiles();
    if (fs != null) for (File f : fs)
      if (f.isDirectory() && f.getName().startsWith(Core.FAILED_CACHE_PREFIX)) out.add(f.getName());
    return out;
  }

  /** 仅清理应用私有缓存，不触碰用户文件 */
  public static int purgeCache(Context c) {
    return deleteTree(cacheRoot(c), true) ? 1 : 0;
  }

  /* ------------------------------------------- V3 会话缓存（退出即清理） */

  public static final String TASK_CACHE = "task_queue.cache";
  public static final String CRASH_CACHE = "crash_last.log";

  /** 退出 / 启动清扫：分片缓存 + 失败缓存 + 任务列表缓存，全部清空 */
  public static int purgeSession(Context c) {
    int n = 0;
    try { if (purgeCache(c) > 0) n++; } catch (Throwable ignore) { }
    try { clearTaskCache(c); } catch (Throwable ignore) { }
    return n;
  }

  private static File privateFile(Context c, String name) {
    return new File(c.getFilesDir(), name);
  }

  public static void writeTaskCache(Context c, String text) {
    writePrivate(c, TASK_CACHE, text);
  }

  public static String readTaskCache(Context c) {
    return readPrivate(c, TASK_CACHE);
  }

  public static void clearTaskCache(Context c) {
    try { privateFile(c, TASK_CACHE).delete(); } catch (Throwable ignore) { }
  }

  public static void writePrivateLog(Context c, String name, String text) {
    writePrivate(c, name, text);
  }

  public static String readPrivateLog(Context c, String name) {
    return readPrivate(c, name);
  }

  private static void writePrivate(Context c, String name, String text) {
    FileOutputStream o = null;
    try {
      o = new FileOutputStream(privateFile(c, name));
      o.write(String.valueOf(text).getBytes("UTF-8"));
      o.flush();
    } catch (Throwable ignore) {
    } finally { try { if (o != null) o.close(); } catch (Throwable ignore) { } }
  }

  private static String readPrivate(Context c, String name) {
    InputStream in = null;
    try {
      File f = privateFile(c, name);
      if (!f.exists()) return "";
      in = new FileInputStream(f);
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buf = new byte[4096];
      int n;
      while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
      return new String(out.toByteArray(), "UTF-8");
    } catch (Throwable t) {
      return "";
    } finally { try { if (in != null) in.close(); } catch (Throwable ignore) { } }
  }

  private static boolean deleteTree(File f, boolean keepRoot) {
    if (f == null || !f.exists()) return false;
    if (f.isDirectory()) {
      File[] kids = f.listFiles();
      if (kids != null) for (File k : kids) deleteTree(k, false);
    }
    if (keepRoot) return true;
    return f.delete();
  }

  /* ------------------------------------------------------------- 本地读取 */

  public static boolean isLocalSource(String s) {
    return s != null && (s.startsWith("content://") || s.startsWith("file://") || s.startsWith("/"));
  }

  public static byte[] readAll(Context c, String src) throws IOException {
    if (src == null) throw new IOException("源为空");
    if (src.startsWith("content://")) return readUri(c, Uri.parse(src));
    if (src.startsWith("file://")) {
      Uri u = Uri.parse(src);
      String p = u.getPath();
      if (p == null) throw new IOException("file:// 缺少路径");
      return readFile(new File(p));
    }
    if (src.startsWith("/")) return readFile(new File(src));
    // 相对或 Windows 风格路径：尝试在 Download 目录下查找同名文件
    String name = src.replace('\\', '/');
    name = name.substring(name.lastIndexOf('/') + 1);
    File f = new File(systemDownloadPath(), name);
    if (!f.exists()) throw new IOException("找不到本地文件：" + src);
    return readFile(f);
  }

  private static byte[] readUri(Context c, Uri u) throws IOException {
    InputStream in = c.getContentResolver().openInputStream(u);
    if (in == null) throw new IOException("无法打开 content URI：" + u);
    return readStream(in);
  }

  private static byte[] readFile(File f) throws IOException {
    if (!f.exists()) throw new IOException("文件不存在：" + f.getAbsolutePath());
    FileInputStream in = new FileInputStream(f);
    return readStream(in);
  }

  private static byte[] readStream(InputStream in) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buf = new byte[16384];
    int n;
    try {
      while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
    } finally { try { in.close(); } catch (Exception ignore) {} }
    return out.toByteArray();
  }

  /** 记事本清单编码兼容：UTF-8/UTF-16 BOM → 严格 UTF-8 → GBK → 宽松 UTF-8 */
  public static String decodeText(byte[] raw) {
    if (raw == null) return "";
    try {
      if (raw.length >= 2 && (raw[0] & 0xFF) == 0xFF && (raw[1] & 0xFF) == 0xFE)
        return new String(raw, 2, raw.length - 2, "UTF-16LE");
      if (raw.length >= 2 && (raw[0] & 0xFF) == 0xFE && (raw[1] & 0xFF) == 0xFF)
        return new String(raw, 2, raw.length - 2, "UTF-16BE");
      int skip = (raw.length >= 3 && (raw[0] & 0xFF) == 0xEF
          && (raw[1] & 0xFF) == 0xBB && (raw[2] & 0xFF) == 0xBF) ? 3 : 0;
      String utf8 = strictDecode(raw, skip, "UTF-8");
      if (utf8 != null) return utf8;
      try { return new String(raw, skip, raw.length - skip, "GBK"); } catch (Exception ignore) {}
      return new String(raw, skip, raw.length - skip, Charset.forName("UTF-8"));
    } catch (Exception e) {
      return new String(raw, Charset.forName("UTF-8"));
    }
  }

  private static String strictDecode(byte[] raw, int skip, String enc) {
    try {
      CharsetDecoder d = Charset.forName(enc).newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT);
      return d.decode(ByteBuffer.wrap(raw, skip, raw.length - skip)).toString();
    } catch (CharacterCodingException e) { return null; }
    catch (Exception e) { return null; }
  }

  public static String readText(Context c, String src) throws IOException {
    return decodeText(readAll(c, src));
  }

  /** 清单内相对引用：content documentId 同级构造；普通路径直接拼接父目录 */
  public static String resolveLocalRef(String listSrc, String ref) {
    String r = Core.stripQuotes(ref);
    if (r.isEmpty() || Core.isNetwork(r) || r.startsWith("/") || r.startsWith("content://")) return r;
    if (listSrc != null && listSrc.startsWith("content://") && Build.VERSION.SDK_INT >= 19) {
      try {
        Uri u = Uri.parse(listSrc);
        String docId = DocumentsContract.getDocumentId(u);
        int cut = docId.lastIndexOf('/');
        String parent = cut > 0 ? docId.substring(0, cut) : docId;
        String childId = parent + "/" + r.replace('\\', '/');
        return DocumentsContract.buildDocumentUri(u.getAuthority(), childId).toString();
      } catch (Exception ignore) { }
    }
    String b = listSrc == null ? "" : listSrc.replace('\\', '/');
    int cut = b.lastIndexOf('/');
    return cut >= 0 ? b.substring(0, cut + 1) + r : r;
  }

  public static String displayName(Context c, String src) {
    if (src == null) return "";
    if (src.startsWith("content://")) {
      try {
        String[] proj = {DocumentsContract.Document.COLUMN_DISPLAY_NAME};
        android.database.Cursor cur = c.getContentResolver().query(Uri.parse(src), proj, null, null, null);
        if (cur != null) {
          String n = cur.moveToFirst() ? cur.getString(0) : "";
          cur.close();
          if (n != null && !n.isEmpty()) return n;
        }
      } catch (Exception ignore) { }
    }
    String p = src.replace('\\', '/');
    return p.substring(p.lastIndexOf('/') + 1);
  }

  /* --------------------------------------------- ③ 正式产物写入系统下载目录 */

  /** 唯一正式文件入口：合并后的正片 / 字幕 / 日志都从这里落到系统默认下载文件夹 */
  public static String saveToDownloads(Context c, File src, String name, String mime) throws IOException {
    String safe = Core.safeName(name, "video");
    if (Build.VERSION.SDK_INT >= 29) {
      ContentValues cv = new ContentValues();
      cv.put(MediaStore.MediaColumns.DISPLAY_NAME, safe);
      cv.put(MediaStore.MediaColumns.MIME_TYPE, mime);
      cv.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
      cv.put(MediaStore.MediaColumns.IS_PENDING, 1);
      ContentResolver cr = c.getContentResolver();
      Uri uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
      if (uri == null) throw new IOException("MediaStore 无法创建下载项：" + safe);
      OutputStream out = cr.openOutputStream(uri);
      if (out == null) throw new IOException("MediaStore 无法写入：" + safe);
      copy(src, out);
      cv.clear();
      cv.put(MediaStore.MediaColumns.IS_PENDING, 0);
      cv.put(MediaStore.MediaColumns.SIZE, src.length());
      cr.update(uri, cv, null, null);
      return Environment.DIRECTORY_DOWNLOADS + "/" + safe;
    }
    File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
    if (!dir.exists() && !dir.mkdirs()) throw new IOException("无法创建下载目录：" + dir);
    File dst = uniqueFile(new File(dir, safe));
    OutputStream out = new FileOutputStream(dst);
    try { copy(src, out); } finally { try { out.close(); } catch (Exception ignore) {} }
    return dst.getAbsolutePath();
  }

  public static File uniqueFile(File f) {
    if (!f.exists()) return f;
    String n = f.getName(), stem = n, ext = "";
    int dot = n.lastIndexOf('.');
    if (dot > 0) { stem = n.substring(0, dot); ext = n.substring(dot); }
    for (int i = 1; i < 1000; i++) {
      File g = new File(f.getParentFile(), stem + " (" + i + ")" + ext);
      if (!g.exists()) return g;
    }
    return f;
  }

  private static void copy(File src, OutputStream out) throws IOException {
    InputStream in = new FileInputStream(src);
    byte[] buf = new byte[65536];
    int n;
    try {
      while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
      out.flush();
    } finally {
      try { in.close(); } catch (Exception ignore) {}
      try { out.close(); } catch (Exception ignore) {}
    }
  }

  /** 日志同样落在系统下载目录（桌面端 ffmpeg temp/*.log 的安卓等价位置） */
  public static String writePublicLog(Context c, String name, String text) throws IOException {
    File tmp = new File(c.getCacheDir(), "log_" + Core.stamp() + "_" + System.nanoTime() + ".log");
    FileOutputStream f = new FileOutputStream(tmp);
    try { f.write(text.getBytes("UTF-8")); f.flush(); } finally { f.close(); }
    try { return saveToDownloads(c, tmp, name, "text/plain"); }
    finally { tmp.delete(); }
  }

  public static void appendPublicLog(Context c, String name, String text) {
    try { writePublicLog(c, Core.stamp() + "_" + name, text); }
    catch (Throwable ignore) { }
  }

  public static void openDownloads(Context c) {
    try {
      Intent i;
      if (Build.VERSION.SDK_INT >= 29) {
        i = new Intent(Intent.ACTION_VIEW);
        i.setDataAndType(MediaStore.Downloads.EXTERNAL_CONTENT_URI, "vnd.android.document/directory");
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
      } else {
        i = new Intent(Intent.ACTION_VIEW);
        i.setDataAndType(Uri.parse("file://" + systemDownloadPath()), "resource/folder");
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
      }
      c.startActivity(i);
    } catch (Exception e) {
      Intent fallback = new Intent(android.provider.Settings.ACTION_INTERNAL_STORAGE_SETTINGS);
      fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
      try { c.startActivity(fallback); } catch (Exception ignore) { }
    }
  }
}
