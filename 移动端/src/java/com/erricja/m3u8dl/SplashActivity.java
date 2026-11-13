package com.erricja.m3u8dl;

/* ===========================================================================
 * M3U8 批量下载器 · 安卓版  版本：V3  ——  移动端启动画面
 *
 * 相对桌面端启动横幅的适应性改变：
 *   - 竖屏、沉浸式深色渐变、触控友好字号、刘海/状态栏安全区内边距
 *   - 直接显示固定保存位置（系统默认下载文件夹），不再出现任何路径询问
 *   - 识别小米 / 澎湃 HyperOS / MIUI 并显示设备系统信息
 *   - 2 秒自动进入，或点击任意位置跳过
 * ========================================================================= */
import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

public class SplashActivity extends Activity {
  private boolean entered = false;
  private final Handler h = new Handler(Looper.getMainLooper());
  private final Runnable go = new Runnable() {
    public void run() { enter(); }
  };

  @Override protected void onCreate(Bundle b) {
    super.onCreate(b);
    if (Build.VERSION.SDK_INT >= 21) {
      getWindow().setStatusBarColor(0xFF0B1020);
      getWindow().setNavigationBarColor(0xFF08121E);
    }
    GradientDrawable bg = new GradientDrawable(
        GradientDrawable.Orientation.TL_BR,
        new int[]{0xFF122046, 0xFF2A1550, 0xFF063044});
    LinearLayout root = new LinearLayout(this);
    root.setOrientation(LinearLayout.VERTICAL);
    root.setBackground(bg);
    root.setGravity(Gravity.CENTER_HORIZONTAL);
    root.setPadding(dp(26), dp(88), dp(26), dp(56));
    root.setOnClickListener(new View.OnClickListener() {
      public void onClick(View v) { enter(); }
    });
    root.setLayoutParams(new ViewGroup.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

    ImageView icon = new ImageView(this);
    icon.setImageResource(R.mipmap.ic_launcher);
    LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(dp(96), dp(96));
    ip.bottomMargin = dp(26);
    root.addView(icon, ip);

    root.addView(text("M3U8 批量下载器", 26, Color.WHITE, Typeface.BOLD, dp(2)));
    root.addView(text("安卓原生版  ·  " + Core.VERSION, 15, 0xFF8FB7FF, Typeface.NORMAL, dp(8)));
    root.addView(text("命令式交互  /  批量清单  /  三段式保存", 13, 0xFFB9C8E0, Typeface.NORMAL, dp(30)));

    GradientDrawable badge = new GradientDrawable();
    badge.setCornerRadius(dp(14));
    badge.setColor(0x3320D0A0);
    TextView save = text("保存位置：系统默认下载文件夹", 14, 0xFF7FF0C8, Typeface.BOLD, dp(24));
    save.setBackground(badge);
    save.setPadding(dp(18), dp(12), dp(18), dp(12));
    root.addView(save);
    root.addView(text("无需选择目录 · 不再询问 · 不触发第三方下载器", 12,
        0xFF9FB4CC, Typeface.NORMAL, dp(10)));

    View spacer = new View(this);
    root.addView(spacer, new LinearLayout.LayoutParams(1, dp(48)));

    root.addView(text(systemLabel(), 13, 0xFFCBD8EC, Typeface.NORMAL, dp(0)));
    root.addView(text("内核：原生 HLS 下载 + MediaMuxer 无损封装（无 FFmpeg / 无 exe）",
        12, 0xFF90A6C0, Typeface.NORMAL, dp(8)));

    ProgressBar pb = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
    pb.setIndeterminate(true);
    LinearLayout.LayoutParams pp = new LinearLayout.LayoutParams(dp(180), dp(6));
    pp.topMargin = dp(34);
    root.addView(pb, pp);
    root.addView(text("点击进入 / 2 秒后自动进入", 12, 0xFF8EA4C0, Typeface.NORMAL, dp(18)));

    setContentView(root);
    h.postDelayed(go, 2200);
  }

  private TextView text(String s, int sizeSp, int color, int style, int topMargin) {
    TextView t = new TextView(this);
    t.setText(s);
    t.setTextSize(sizeSp);
    t.setTextColor(color);
    t.setTypeface(Typeface.MONOSPACE, style);
    t.setGravity(Gravity.CENTER);
    LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
    p.topMargin = topMargin;
    t.setLayoutParams(p);
    return t;
  }

  private int dp(int v) {
    return Math.round(v * getResources().getDisplayMetrics().density);
  }

  private void enter() {
    if (entered) return;
    entered = true;
    h.removeCallbacks(go);
    startActivity(new Intent(this, MainActivity.class));
    finish();
  }

  @Override protected void onDestroy() { h.removeCallbacks(go); super.onDestroy(); }

  private static String systemLabel() {
    String hyper = sysProp("ro.mi.os.version.name");
    String miui = sysProp("ro.miui.ui.version.name");
    String brand = Build.MANUFACTURER + " " + Build.MODEL;
    if (hyper != null && !hyper.isEmpty()) return brand + "  ·  小米澎湃 HyperOS " + hyper;
    if (miui != null && !miui.isEmpty()) return brand + "  ·  MIUI " + miui;
    String man = Build.MANUFACTURER;
    if ("Xiaomi".equalsIgnoreCase(man) || "Redmi".equalsIgnoreCase(man) || "POCO".equalsIgnoreCase(man))
      return brand + "  ·  小米 / 澎湃系统";
    return brand + "  ·  Android " + Build.VERSION.RELEASE;
  }

  private static String sysProp(String key) {
    try {
      Class<?> c = Class.forName("android.os.SystemProperties");
      return (String) c.getMethod("get", String.class).invoke(null, key);
    } catch (Throwable t) { return ""; }
  }
}
