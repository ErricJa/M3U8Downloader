package com.erricja.m3u8dl;

/* ===========================================================================
 * M3U8 批量下载器 · 安卓版  版本：V3  ——  应用入口 / 保活重启
 *
 * 「自动重启」在桌面端是每批结束后回到输入界面；在安卓上叠加：
 *   1) 前台服务 DownloadService 让切后台 / 锁屏时下载不被系统回收（START_STICKY）
 *   2) 未捕获异常写入 Download 目录日志，并通过 AlarmManager 自动拉回主界面
 * 不依赖任何第三方库。
 * ========================================================================= */
import android.app.AlarmManager;
import android.app.Application;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

public class App extends Application {
  private static final String TAG = "M3U8DL";
  public static final String CRASH_LOG = "crash_V3.log";

  @Override
  public void onCreate() {
    super.onCreate();
    Thread.setDefaultUncaughtExceptionHandler(new RestartHandler(this));
    /* V3：启动清扫——上次运行（含被「最近任务」划掉、被强制结束）可能残留的
     * 分片缓存 / 失败缓存 / 全局任务列表缓存，在进程启动时一并清除，
     * 保证任何退出路径都不会留下本次运行的缓存。 */
    try { Store.purgeSession(this); } catch (Throwable ignore) { }
  }

  static class RestartHandler implements Thread.UncaughtExceptionHandler {
    private final Context ctx;
    private final Thread.UncaughtExceptionHandler previous;
    RestartHandler(Context c) {
      ctx = c.getApplicationContext();
      previous = Thread.getDefaultUncaughtExceptionHandler();
    }
    @Override
    public void uncaughtException(Thread t, Throwable e) {
      try {
        String msg = "[" + Core.fullDate() + "] 线程 " + t.getName() + " 异常："
            + Log.getStackTraceString(e) + "\n";
        // 固定名私有日志（下次启动直接读取提示）+ 下载目录副本（便于用户反馈）
        Store.writePrivateLog(ctx, Store.CRASH_CACHE, msg);
        Store.appendPublicLog(ctx, CRASH_LOG, msg);
        Intent i = new Intent(ctx, MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        i.putExtra("restarted", true);
        int flag = Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0;
        PendingIntent pi = PendingIntent.getActivity(ctx, 9001, i,
            flag | PendingIntent.FLAG_UPDATE_CURRENT);
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am != null) am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP,
            SystemClock.elapsedRealtime() + 1200, pi);
      } catch (Throwable ignore) { }
      if (previous != null) previous.uncaughtException(t, e);
      else android.os.Process.killProcess(android.os.Process.myPid());
    }
  }
}
