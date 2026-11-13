package com.erricja.m3u8dl;

/* ===========================================================================
 * M3U8 批量下载器 · 安卓版  版本：V3  ——  主界面（命令式终端）
 *
 * 交互逻辑与网页版 / 桌面端保持一致：命令式输入、逐条添加任务、TXT 清单格式不变；
 * 差异（移动端适配）：
 *   - 本地文件通过 SAF(content://) / 分享 ACTION_SEND / ACTION_VIEW 读取
 *   - 下载过程中所有命令仍可执行（不再出现「正在下载中」全局封锁）
 *   - 保存目录固定为系统默认下载文件夹，不询问、不弹下载器、不读网页路径
 *   - 触摸友好快捷命令条、软键盘适配、竖屏、深色终端、自动滚动
 *
 * V3（本次）：
 *   1) 免空行：输入「地址 → 文件名」后可直接 run / start，无需再敲空行；
 *      只有地址、没填文件名却直接 run 时，按约定提示 y 用默认名或直接输入文件名。
 *   2) 多批排队：一批正在运行时再次 run，本批自动入队；当批结束后自动接续执行，
 *      队列计数以「当前运行批次 = 第 -1 批」为基准，入队每批 +1。
 *   3) 退出清理：exit / 手动退出 / 最近任务划掉 / 进程被杀后重启，均清理本次运行
 *      的分片缓存、失败缓存与全局任务列表缓存。
 *   4) 全部命令忽略大小写（run / RUN / Run 等价；y / Y 等价）。
 *   5) 输入处理全程异常兜底：任何意外都只打印错误、不闪退。
 * ========================================================================= */
import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.Spannable;
import android.text.SpannableString;
import android.text.style.ForegroundColorSpan;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public class MainActivity extends Activity {
  private static final int REQ_FILE = 1001;
  private static final int REQ_NOTIFY = 1002;
  private static final int C_PLAIN = 0xFFD8E4F5, C_DIM = 0xFF8AA0BC, C_OK = 0xFF61E8A8,
      C_WARN = 0xFFFFC46B, C_ERR = 0xFFFF7B7B, C_TITLE = 0xFF8FB7FF;

  private TextView screen;
  private ScrollView scroll;
  private EditText input;
  private ProgressBar progress;
  private TextView progressText;
  private final List<Core.Task> tasks = new ArrayList<Core.Task>();
  private final Set<String> seen = new HashSet<String>();
  private Map<String, String> cfg;
  /** V3：已输入地址、尚未确定文件名（免空行的核心状态） */
  private String pendingSrc = "";
  /** V3：只有地址没文件名却直接 run —— 等待 y（默认名）或直接输入文件名 */
  private boolean askDefaultTitle = false;
  private int lineCount = 0;
  private boolean intentHandled = false;
  private boolean autoScroll = true;        // 默认跟随最新进度
  private boolean userTouching = false;     // 用户手指在屏幕上
  private boolean flingPending = false;     // 惯性滑动尚未结束
  private boolean confirmReset = false;     // reset 二次确认态
  private boolean shuttingDown = false;     // 正在退出（避免重复清理）

  @Override protected void onCreate(Bundle b) {
    super.onCreate(b);
    cfg = loadCfg();
    buildUi();
    DownloadService.setListener(new DownloadService.Listener() {
      public void onLog(final String line, final int level) {
        runOnUiThread(new Runnable() { public void run() { say(line, colorOf(level)); } });
      }
      public void onProgress(final String stage, final int percent, final String text) {
        runOnUiThread(new Runnable() {
          public void run() {
            progress.setProgress(percent);
            progressText.setText(text);
          }
        });
      }
      public void onBatchDone(final String summary) {
        runOnUiThread(new Runnable() {
          public void run() { afterBatch(); }
        });
      }
    });
    requestNotifyPermission();
    defaultScreen();
    reportLastCrash();
    handleIntent(getIntent());
  }

  @Override protected void onNewIntent(Intent i) {
    super.onNewIntent(i);
    intentHandled = false;
    handleIntent(i);
  }

  /** V3：退出（含被系统销毁）时清理本次运行的缓存与任务队列 */
  @Override protected void onDestroy() {
    DownloadService.setListener(null);
    if (isFinishing() || shuttingDown) cleanupSession();
    super.onDestroy();
  }

  private void cleanupSession() {
    if (shuttingDown) {
      // 已在 shutdown() 里清理过，这里只做幂等兜底
    }
    shuttingDown = true;
    try { DownloadService.setCancelled(true); } catch (Throwable ignore) { }
    try { DownloadService.clearStatics(); } catch (Throwable ignore) { }
    try { Store.purgeSession(this); } catch (Throwable ignore) { }
    tasks.clear(); seen.clear(); pendingSrc = "";
  }

  private static int colorOf(int level) {
    switch (level) {
      case 1: return C_DIM;
      case 2: return C_OK;
      case 3: return C_WARN;
      case 4: return C_ERR;
      case 5: return C_TITLE;
      default: return C_PLAIN;
    }
  }

  /* ------------------------------------------------------------------ UI */

  private void buildUi() {
    GradientDrawable bg = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
        new int[]{0xFF0B1020, 0xFF0D1628});
    LinearLayout root = new LinearLayout(this);
    root.setOrientation(LinearLayout.VERTICAL);
    root.setBackground(bg);
    root.setPadding(dp(12), dp(16), dp(12), dp(10));
    root.setLayoutParams(new ViewGroup.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

    LinearLayout head = new LinearLayout(this);
    head.setOrientation(LinearLayout.HORIZONTAL);
    head.setGravity(Gravity.CENTER_VERTICAL);
    TextView title = new TextView(this);
    title.setText("M3U8 批量下载器  V3");
    title.setTextColor(C_TITLE);
    title.setTextSize(17);
    title.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
    head.addView(title, new LinearLayout.LayoutParams(0,
        LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
    TextView badge = new TextView(this);
    badge.setText("系统下载目录");
    badge.setTextColor(C_OK);
    badge.setTextSize(11);
    badge.setPadding(dp(10), dp(5), dp(10), dp(5));
    GradientDrawable bd = new GradientDrawable();
    bd.setCornerRadius(dp(10)); bd.setColor(0x2220D0A0);
    badge.setBackground(bd);
    head.addView(badge);
    root.addView(head);

    progressText = new TextView(this);
    progressText.setText("就绪 · 输入 help 查看命令");
    progressText.setTextColor(C_DIM);
    progressText.setTextSize(12);
    progressText.setTypeface(Typeface.MONOSPACE);
    progressText.setPadding(0, dp(6), 0, dp(4));
    root.addView(progressText);

    progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
    progress.setMax(100);
    progress.setProgress(0);
    root.addView(progress, new LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, dp(5)));

    screen = new TextView(this);
    screen.setTextColor(C_PLAIN);
    screen.setTextSize(12.5f);
    screen.setTypeface(Typeface.MONOSPACE);
    screen.setTextIsSelectable(true);
    screen.setPadding(dp(4), dp(8), dp(4), dp(8));
    scroll = new ScrollView(this);
    scroll.setBackgroundColor(0xFF080E1A);
    GradientDrawable sb = new GradientDrawable();
    sb.setCornerRadius(dp(8)); sb.setColor(0xFF080E1A);
    scroll.setBackground(sb);
    LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
    sp.topMargin = dp(8);
    scroll.addView(screen, new ScrollView.LayoutParams(
        ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
    root.addView(scroll, sp);
    setupScrollBehavior();

    HorizontalScrollView hs = new HorizontalScrollView(this);
    hs.setHorizontalScrollBarEnabled(false);
    LinearLayout bar = new LinearLayout(this);
    bar.setOrientation(LinearLayout.HORIZONTAL);
    String[] quick = {"clear", "help", "add", "file", "list", "run",
                      "stop", "logs", "about", "reset"};
    for (int i = 0; i < quick.length; i++) bar.addView(quickButton(quick[i]));
    hs.addView(bar);
    LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
    hp.topMargin = dp(8);
    root.addView(hs, hp);

    LinearLayout entry = new LinearLayout(this);
    entry.setOrientation(LinearLayout.HORIZONTAL);
    entry.setGravity(Gravity.CENTER_VERTICAL);
    input = new EditText(this);
    input.setHint("输入命令 / 视频地址…");
    input.setTextColor(C_PLAIN);
    input.setHintTextColor(0xFF637A96);
    input.setTextSize(14);
    input.setTypeface(Typeface.MONOSPACE);
    input.setSingleLine(true);
    input.setImeOptions(EditorInfo.IME_ACTION_SEND);
    input.setBackgroundColor(0xFF131F35);
    input.setPadding(dp(12), dp(10), dp(12), dp(10));
    input.setOnEditorActionListener(new TextView.OnEditorActionListener() {
      public boolean onEditorAction(TextView v, int action, android.view.KeyEvent e) {
        if (action == EditorInfo.IME_ACTION_SEND) { submit(); return true; }
        return false;
      }
    });
    entry.addView(input, new LinearLayout.LayoutParams(0,
        LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
    entry.addView(button("发送", new View.OnClickListener() {
      public void onClick(View v) { submit(); }
    }));
    LinearLayout.LayoutParams ep = new LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
    ep.topMargin = dp(8);
    root.addView(entry, ep);

    setContentView(root);
  }

  private Button quickButton(final String cmd) {
    return button(cmd, new View.OnClickListener() {
      public void onClick(View v) { execute(cmd); }
    });
  }

  private Button button(String label, View.OnClickListener l) {
    Button b = new Button(this);
    b.setText(label);
    b.setTextColor(0xFFCFE0FA);
    b.setTextSize(12);
    b.setAllCaps(false);
    b.setPadding(dp(14), dp(6), dp(14), dp(6));
    GradientDrawable g = new GradientDrawable();
    g.setCornerRadius(dp(10));
    g.setColor(0xFF1B2B48);
    b.setBackground(g);
    b.setOnClickListener(l);
    LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
    p.setMargins(dp(3), 0, dp(3), 0);
    b.setLayoutParams(p);
    return b;
  }

  private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

  private void say(String line, int color) {
    if (line == null) return;
    String[] parts = line.split("\n", -1);
    for (int i = 0; i < parts.length; i++) {
      SpannableString s = new SpannableString(parts[i] + "\n");
      s.setSpan(new ForegroundColorSpan(color), 0, s.length(), Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
      screen.append(s);
      lineCount++;
    }
    if (lineCount > 1400) {
      CharSequence all = screen.getText();
      int keep = all.length() / 2;
      screen.setText(all.subSequence(all.length() - keep, all.length()));
      lineCount = 700;
    }
    if (autoScroll) {
      scroll.post(new Runnable() { public void run() { scroll.fullScroll(View.FOCUS_DOWN); } });
    }
  }

  /* ---------------------------------------------- 自动滚动控制 --------- *
   * 默认跟随下载进度；用户手动上滑回看时暂停自动滚动（日志仍持续追加到
   * 下方），只有用户再次手动划到最底部才恢复跟随。
   * ------------------------------------------------------------------- */

  private void setupScrollBehavior() {
    scroll.setOnTouchListener(new View.OnTouchListener() {
      public boolean onTouch(View v, android.view.MotionEvent e) {
        int act = e.getActionMasked();
        if (act == android.view.MotionEvent.ACTION_DOWN
            || act == android.view.MotionEvent.ACTION_MOVE) userTouching = true;
        if (act == android.view.MotionEvent.ACTION_UP
            || act == android.view.MotionEvent.ACTION_CANCEL) {
          userTouching = false;
          flingPending = true;
          scroll.postDelayed(new Runnable() {
            public void run() { flingPending = false; evaluateAutoScroll(); }
          }, 350);
        }
        return false;   // 不消费事件，保留系统滚动与惯性
      }
    });
    if (Build.VERSION.SDK_INT >= 23) {
      scroll.setOnScrollChangeListener(new View.OnScrollChangeListener() {
        public void onScrollChange(View v, int sx, int sy, int ox, int oy) {
          if (userTouching || flingPending) evaluateAutoScroll();
        }
      });
    }
  }

  private boolean atBottom() {
    if (scroll.getChildCount() == 0) return true;
    View child = scroll.getChildAt(0);
    int diff = child.getBottom() - (scroll.getHeight() + scroll.getScrollY());
    return diff <= dp(12);
  }

  private void evaluateAutoScroll() {
    boolean should = atBottom();
    if (should == autoScroll) return;
    autoScroll = should;
    if (autoScroll) progressText.setText("已回到最底部 · 恢复自动滚动");
    else progressText.setText("回看模式 · 自动滚动已暂停（划到最底部恢复）");
  }

  private void submit() {
    String s = input.getText().toString();
    input.setText("");
    say("> " + s, C_DIM);
    execute(s);
  }

  /* --------------------------------------------------------------- 横幅 */

  /** 默认显示内容：about 为主，启动与 clear 后都重新显示 */
  private void defaultScreen() {
    say("================================================================", C_TITLE);
    say("  " + Core.fullDate() + "  ·  默认内容（about）", C_DIM);
    say("================================================================", C_TITLE);
    about();
    say("----------------------------------------------------------------", C_DIM);
    say("  保存目录: " + Store.systemDownloadPath() + "（固定，不再询问）", C_OK);
    say("  TXT 清单: 奇数行地址、偶数行文件名、空行隔断、下一行保存目录可空缺", C_DIM);
    say("  输入方式: 地址 → 文件名（可省略）→ 直接 run，无需再敲空行", C_OK);
    say("  输入 help 查看命令；命令不区分大小写；直接粘贴网址即可添加任务", C_OK);
    say("================================================================", C_TITLE);
    autoScroll = true;
    scroll.post(new Runnable() { public void run() { scroll.fullScroll(View.FOCUS_DOWN); } });
  }

  /** V3：若上次运行留下崩溃日志，启动时提示（不自动清屏，便于用户反馈） */
  private void reportLastCrash() {
    try {
      String t = Store.readPrivateLog(this, Store.CRASH_CACHE);
      if (t != null && t.trim().length() > 0) {
        String[] lines = t.trim().split("\n");
        String last = lines[lines.length - 1];
        say("[提示] 上次运行记录到异常（已写入下载目录 " + App.CRASH_LOG + "）：", C_WARN);
        say("        " + (last.length() > 90 ? last.substring(0, 90) + "…" : last), C_DIM);
        say("        本版已对输入、批次接续、退出清理全链路加保护，如仍出现请把该日志反馈。", C_DIM);
      }
    } catch (Throwable ignore) { }
  }

  /* --------------------------------------------------------------- 配置 */

  private Map<String, String> loadCfg() {
    String text = "";
    try {
      InputStream in = getAssets().open("config.txt");
      java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
      byte[] buf = new byte[4096]; int n;
      while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
      in.close();
      text = new String(out.toByteArray(), "UTF-8");
    } catch (Exception ignore) { }
    Map<String, String> m = Core.parseConfig(text);
    SharedPreferences sp = getSharedPreferences("m3u8dl_v1", Context.MODE_PRIVATE);
    for (String k : Core.CONFIG_KEYS) {
      String v = sp.getString(k, null);
      if (v != null) m.put(k, v);
    }
    m.put("保存路径", "系统默认下载目录");   // 安卓版固定，忽略任何外部设定
    return m;
  }

  private void saveCfg() {
    SharedPreferences.Editor e = getSharedPreferences("m3u8dl_v1", Context.MODE_PRIVATE).edit();
    for (String k : Core.CONFIG_KEYS) e.putString(k, Core.cfg(cfg, k, ""));
    e.apply();
  }

  private void requestNotifyPermission() {
    if (Build.VERSION.SDK_INT >= 33
        && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
      requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFY);
    }
  }

  /* --------------------------------------------------------------- 命令 */

  /** V3：输入处理全程兜底——任何异常只打印，不让程序闪退 */
  private void execute(String line) {
    try {
      executeInner(line);
    } catch (Throwable t) {
      say("[!!] 输入处理异常：" + t + "（已记录日志，程序继续运行）", C_ERR);
      try {
        Store.appendPublicLog(this, App.CRASH_LOG,
            "[" + Core.fullDate() + "] execute(" + line + ") 异常："
                + android.util.Log.getStackTraceString(t) + "\n");
      } catch (Throwable ignore) { }
    }
  }

  private void executeInner(String line) {
    String raw = line == null ? "" : line;
    String s = raw.trim();

    /* 1) 缺文件名确认态：y = 默认文件名；其它文本 = 文件名；空输入 = 重复提示 */
    if (askDefaultTitle) {
      if (s.isEmpty()) { say(Core.TITLE_MISSING_NOTICE, C_WARN); return; }
      askDefaultTitle = false;
      String title = Core.isYes(s) ? Core.titleFromSource(pendingSrc, tasks.size() + 1)
                                   : Core.cleanTitle(s);
      if (title.isEmpty()) title = Core.titleFromSource(pendingSrc, tasks.size() + 1);
      addTask(pendingSrc, title);
      pendingSrc = "";
      persistTaskCache();
      say("[提示] 已建立任务；需要开始请点击 run 或发送 run。", C_OK);
      return;
    }

    /* 2) reset 二次确认：y 确认；其它字符或空输入取消 */
    if (confirmReset) {
      confirmReset = false;
      if (Core.isYes(s)) {
        int n = tasks.size(), q = DownloadService.queueSize();
        tasks.clear(); seen.clear(); pendingSrc = "";
        DownloadService.clearQueue();
        persistTaskCache();
        say("[OK] 已清空当前批次 " + n + " 条任务与 " + q + " 个排队批次", C_OK);
        return;
      }
      say("[取消] 已取消 reset，批次任务保持不变。", C_DIM);
      if (s.isEmpty()) return;
      // 其余字符视为取消，并继续按普通输入处理（help / 网址等仍可用）
    }

    String first = Core.firstWord(s);
    boolean isCmd = Core.isCommand(s);

    /* 3) 命令：先把「只有地址、没填文件名」的待定项按默认名落单，命令立即执行 */
    if (isCmd) {
      flushPending();
      dispatch(Core.parseCommand(s));
      return;
    }

    /* 4) 空行：等同于「用默认文件名结束当前任务」，不再作为批次结束标志 */
    if (s.isEmpty()) {
      if (!pendingSrc.isEmpty()) {
        flushPending();
        say("[OK] 已按默认文件名建立任务，可直接 run 开始。", C_OK);
      } else {
        say("[提示] 输入网址、TXT 清单路径或命令（help 查看帮助）。", C_DIM);
      }
      return;
    }

    /* 5) 网址 / 本地文件 / 清单 */
    if (looksLikeSource(s)) { addSourceLine(s); return; }

    /* 6) 纯文本：有地址待定则当文件名；否则提示未知命令 */
    if (!pendingSrc.isEmpty()) {
      String title = Core.cleanTitle(s);
      if (title.isEmpty()) title = Core.titleFromSource(pendingSrc, tasks.size() + 1);
      addTask(pendingSrc, title);
      pendingSrc = "";
      persistTaskCache();
      say("[提示] 可继续输入地址，或点击 run / 发送 run 开始下载。", C_DIM);
      return;
    }
    say("未知命令: " + first + "（输入 help 查看命令；直接粘贴网址即可添加任务）", C_ERR);
  }

  /** 把命令分发到各处理函数（命令名已小写化，全部忽略大小写） */
  private void dispatch(Core.Cmd c) {
    String n = c.name, a = c.arg;
    if (n.isEmpty()) return;
    if ("help".equals(n)) { say(Core.HELP, C_DIM); return; }
    if ("about".equals(n) || "version".equals(n)) { about(); return; }
    if ("clear".equals(n)) {
      screen.setText(""); lineCount = 0;
      defaultScreen();
      say("[OK] 屏幕已清空并重新显示默认 about 内容（日志仍在，可用 logs 导出）。", C_DIM);
      return;
    }
    if ("exit".equals(n)) { shutdown(); return; }
    if ("config".equals(n)) {
      say("隐藏配置（config / set，与桌面端键名一致，移动端默认值已适配）:", C_TITLE);
      for (String k : Core.CONFIG_KEYS) say("  " + k + " = " + Core.cfg(cfg, k, ""), C_PLAIN);
      return;
    }
    if ("set".equals(n)) {
      String[] p = a.split("\\s+", 2);
      if (p.length < 2) { say("用法: set <键> <值>   例: set 最大线程 4", C_WARN); return; }
      if (Arrays.asList(Core.CONFIG_KEYS).indexOf(p[0]) < 0) {
        say("[!!] 未知配置键：" + p[0], C_ERR); return;
      }
      if ("保存路径".equals(p[0])) { say("[提示] 安卓版保存路径固定为系统默认下载目录，不可修改。", C_WARN); return; }
      cfg.put(p[0], p[1]); saveCfg();
      say("[OK] " + p[0] + " = " + p[1], C_OK);
      return;
    }
    if ("proxy".equals(n)) {
      if (a.isEmpty() || "off".equalsIgnoreCase(a)) { cfg.put("代理", ""); saveCfg(); say("[OK] 代理已关闭", C_OK); }
      else { cfg.put("代理", a); saveCfg(); say("[OK] 代理 = " + a, C_OK); }
      return;
    }
    if ("add".equals(n)) {
      say("直接粘贴地址即可添加任务：地址 → 文件名（可省略）→ run，无需空行。", C_TITLE);
      return;
    }
    if ("file".equals(n)) { pickFile(); return; }
    if ("list".equals(n)) {
      List<String> qs = DownloadService.queueSummary();
      if (tasks.isEmpty() && qs.isEmpty() && pendingSrc.isEmpty()) { say("当前批次为空。", C_DIM); return; }
      say("当前批次 " + tasks.size() + " 条:", C_TITLE);
      for (int i = 0; i < tasks.size(); i++)
        say("  [" + (i + 1) + "] " + tasks.get(i).title + "  <-  " + tasks.get(i).src, C_PLAIN);
      if (!pendingSrc.isEmpty())
        say("  [待定] " + pendingSrc + "（未填文件名，run 时按 y 或输入文件名确认）", C_WARN);
      for (String q : qs) say("  " + q, C_WARN);
      if (DownloadService.isRunning()) say("  当前有批次正在运行（计第 -1 批）", C_OK);
      return;
    }
    if ("queue".equals(n)) {
      int qn = DownloadService.queueSize();
      say("运行状态: " + (DownloadService.isRunning() ? "运行中（当前批次计第 -1 批）" : "空闲"), C_OK);
      say("排队批次: " + qn + " 批" + (qn == 0 ? "" : "（" + Core.batchLabel(0) + " 起）"), C_DIM);
      List<String> qs = DownloadService.queueSummary();
      for (String q : qs) say("  " + q, C_DIM);
      say("待运行任务: " + tasks.size() + " 条" + (pendingSrc.isEmpty() ? "" : " + 1 条待定"), C_DIM);
      return;
    }
    if ("reset".equals(n)) {
      confirmReset = true;
      say("[确认] 即将清空当前批次 " + tasks.size() + " 条任务与 " + DownloadService.queueSize()
          + " 个排队批次。输入 y 确认；其他任意字符或直接回车取消。", C_WARN);
      return;
    }
    if ("stop".equals(n)) {
      DownloadService.stop(this);
      say("[!!] 已发出停止指令；当前分片与重试等待会在 200ms 内中断。", C_WARN);
      return;
    }
    if ("run".equals(n)) { runBatch(); return; }
    if ("logs".equals(n)) {
      try {
        String p = Store.writePublicLog(this, Core.stamp() + "_logs.log", DownloadService.sessionText());
        say("[OK] 日志已导出到系统下载目录: " + p, C_OK);
      } catch (Exception e) { say("[!!] 导出失败: " + e, C_ERR); }
      return;
    }
    if ("failed".equals(n)) {
      List<String> fs = Store.listFailedCaches(this);
      if (fs.isEmpty()) { say("暂无失败缓存。", C_DIM); return; }
      say("失败缓存 " + fs.size() + " 个（位于应用私有缓存）:", C_WARN);
      for (String f : fs) say("  " + f, C_PLAIN);
      return;
    }
    if ("purge".equals(n)) {
      Store.purgeCache(this);
      say("[OK] 已清空应用私有分片缓存（失败缓存一并清除）", C_OK);
      return;
    }
    if ("open".equals(n)) { Store.openDownloads(this); say("[OK] 正在打开系统下载目录", C_OK); return; }
  }

  private void about() {
    say("================================================================", C_TITLE);
    say("  " + Core.APP_NAME + "  " + Core.VERSION, C_TITLE);
    say("  平台: Android " + Build.VERSION.RELEASE + " / " + Build.MANUFACTURER + " " + Build.MODEL, C_PLAIN);
    say("  保存: " + Store.systemDownloadPath() + "（系统默认下载文件夹，固定）", C_OK);
    say("  流程: ① 缓存分片(私有) → ② 合并(私有) → ③ 复制(系统下载目录)", C_PLAIN);
    say("  输入: 网络 m3u8 / 本地 m3u8 / 本地 TXT 清单（V10 格式不变）", C_PLAIN);
    say("  本地: SAF content:// + 分享/打开入口，UTF-8/UTF-16/GBK 清单兼容", C_PLAIN);
    say("  网络: 原生 HTTP、无 CORS、允许自签证书、并发/超时/退避自适应", C_PLAIN);
    say("  内核: ClientBuilder/主机解析、预探测分片、预分配正片、偏移直写、分片级续传", C_OK);
    say("  交互: 命令忽略大小写；地址+文件名后直接 run；reset 需 y 二次确认", C_OK);
    say("        一批下载中再 run 会排队，本批结束自动接续；当前批次计第 -1 批", C_OK);
    say("  合并: TS 顺序拼接 / fMP4 init+fragments；TS 经系统 MediaMuxer 无损转 MP4", C_PLAIN);
    say("  保活: 前台服务 + START_STICKY；异常自动写日志并重启主界面", C_PLAIN);
    say("  退出: exit / 返回 / 最近任务划掉 均清理本次分片缓存与任务队列", C_PLAIN);
    say("  注意: 桌面端 Windows exe（RE / CLI / ffmpeg）无法在安卓运行，已由原生内核替代；", C_WARN);
    say("        本版不打包 exe、不调用浏览器、不依赖第三方下载器。", C_WARN);
    say("  限制: 不支持 DRM / SAMPLE-AES / 直播流；无重编码、无字幕内嵌。", C_DIM);
    say("================================================================", C_TITLE);
  }

  /* ------------------------------------------------------- 批次：启动 / 排队 */

  private void runBatch() {
    if (askDefaultTitle) { say(Core.TITLE_MISSING_NOTICE, C_WARN); return; }
    /* 只有地址、没填文件名：先按约定确认，不直接启动 */
    if (!pendingSrc.isEmpty()) {
      askDefaultTitle = true;
      say(Core.TITLE_MISSING_NOTICE, C_WARN);
      return;
    }
    if (tasks.isEmpty()) { say("[!!] 当前批次为空，请先添加任务或导入 TXT 清单。", C_ERR); return; }

    List<Core.Task> snap = new ArrayList<Core.Task>(tasks);
    if (DownloadService.isRunning()) {
      /* 运行中再 run：本批整体入队，当前批次结束后由服务线程自动接续 */
      int n = DownloadService.enqueue(snap);
      tasks.clear(); seen.clear();
      persistTaskCache();
      say(Core.queueNotice(n), C_WARN);
      say("[排队] 本批为" + Core.batchLabel(n - 1) + "（当前运行批次计为第 -1 批），共 "
          + snap.size() + " 条：" + titles(snap), C_DIM);
      say("      当前批次结束后自动开始排队批次，无需再次 run；queue 可查看队列。", C_DIM);
      /* 竞态补偿：入队瞬间服务可能刚好结束，此时直接接管启动 */
      if (!DownloadService.isRunning()) {
        List<Core.Task> takeover = DownloadService.pollQueue();
        if (takeover != null) {
          say("[批间] 服务刚结束，直接启动排队批次。", C_DIM);
          startBatch(takeover, "排队批次");
        }
      }
      return;
    }
    tasks.clear(); seen.clear();
    persistTaskCache();
    startBatch(snap, "本批");
  }

  private void startBatch(List<Core.Task> batch, String label) {
    if (batch == null || batch.isEmpty()) { say("[!!] 待启动批次为空，已跳过。", C_WARN); return; }
    try {
      DownloadService.clearSessionLog();
      DownloadService.resetGovernor(cfg);
      Net.configure(cfg);
    } catch (Throwable t) {
      say("[警告] 初始化网络参数异常（继续尝试下载）：" + t, C_WARN);
    }
    boolean ok;
    try {
      ok = DownloadService.submit(this, batch, cfg);
    } catch (Throwable t) {
      say("[!!] 启动服务失败：" + t, C_ERR);
      ok = false;
    }
    if (!ok) {
      DownloadService.enqueue(batch);
      persistTaskCache();
      say("[!!] 启动失败（上一批可能仍在收尾），本批已放回队列，稍后自动接续。", C_ERR);
      return;
    }
    say("[OK] " + label + "已启动：" + batch.size() + " 条任务（前台服务保活，命令仍可输入）。", C_OK);
  }

  /** 批次结束后调用：服务端会自动接续排队批次，这里负责提示与展示待运行任务 */
  private void afterBatch() {
    try {
      int qn = DownloadService.queueSize();
      if (DownloadService.isRunning() && qn > 0) {
        say("[批间] 上一批已完成，自动开始排队中的下一批（队列剩余 " + (qn - 1) + " 批）。", C_OK);
        progressText.setText("排队接续中 · 剩余 " + (qn - 1) + " 批");
        return;
      }
      int pendingCount = tasks.size() + (pendingSrc.isEmpty() ? 0 : 1);
      if (pendingCount > 0) {
        say("", C_DIM);
        say("[批间] 上一批已完成。检测到待运行任务 " + pendingCount + " 条（尚未发送 run）：", C_OK);
        for (int i = 0; i < tasks.size(); i++)
          say("      [" + (i + 1) + "] " + tasks.get(i).title + "  <-  " + tasks.get(i).src, C_PLAIN);
        if (!pendingSrc.isEmpty())
          say("      [待定] " + pendingSrc + "（未填文件名，run 时按 y 或输入文件名确认）", C_WARN);
        say("      发送 run / 点击 run 即可开始本批；也可继续添加任务。", C_DIM);
        progressText.setText("本批完成 · 待运行 " + pendingCount + " 条 · run 开始");
        return;
      }
      progressText.setText("本批完成 · 可继续添加下一批");
      say("[批间] 队列已空，可继续添加任务（run 开始下载）。", C_DIM);
    } catch (Throwable t) {
      say("[!!] 批间接续异常：" + t + "（已记录，程序继续运行）", C_ERR);
    }
  }

  private String titles(List<Core.Task> batch) {
    StringBuilder b = new StringBuilder();
    for (int i = 0; i < batch.size(); i++) {
      if (i > 0) b.append(" / ");
      b.append(batch.get(i).title);
    }
    return b.toString();
  }

  /* --------------------------------------------------- 退出：清理本次运行缓存 */

  private void shutdown() {
    shuttingDown = true;
    int purged = 0;
    try { DownloadService.setCancelled(true); } catch (Throwable ignore) { }
    try { DownloadService.clearStatics(); } catch (Throwable ignore) { }
    try { purged = Store.purgeSession(this); } catch (Throwable ignore) { }
    tasks.clear(); seen.clear(); pendingSrc = "";
    say("[OK] 已停止下载并清理本次运行的分片缓存、失败缓存与任务队列" +
        (purged > 0 ? "" : "（缓存目录已空）") + "，程序退出。", C_OK);
    try { finishAndRemoveTask(); } catch (Throwable t) { finish(); }
  }

  /** V3：把当前队列与待运行任务写入应用私有任务列表缓存，退出/启动即清除 */
  private void persistTaskCache() {
    try {
      StringBuilder b = new StringBuilder();
      b.append("# 任务列表缓存（仅本次运行有效，exit / 退出 / 划掉任务时删除）\n");
      b.append("pending=").append(tasks.size()).append('\n');
      b.append("queued=").append(DownloadService.queueSize()).append('\n');
      b.append("draft=").append(pendingSrc).append('\n');
      for (String q : DownloadService.queueSummary()) b.append(q).append('\n');
      for (Core.Task t : tasks) b.append("task=").append(t.title).append(" | ").append(t.src).append('\n');
      Store.writeTaskCache(this, b.toString());
    } catch (Throwable ignore) { }
  }

  /* ------------------------------------------------------ 逐条添加 / 清单 */

  /** 仅地址、尚未确定文件名 —— 按默认文件名落单（保证可以立即 run） */
  private void flushPending() {
    if (pendingSrc.isEmpty()) return;
    String title = Core.titleFromSource(pendingSrc, tasks.size() + 1);
    String src = pendingSrc;
    pendingSrc = "";
    addTask(src, title);
    say("[提示] 上一个地址未填写文件名，已按默认文件名建立任务：" + title, C_DIM);
    persistTaskCache();
  }

  /** 接收一行地址（网络 m3u8 / 本地 m3u8 / 本地 TXT 清单） */
  private void addSourceLine(String s) {
    flushPending();
    if (looksLikeTxtList(s)) { importSource(s); return; }
    try {
      pendingSrc = Core.normalizeSource(s);
    } catch (Exception e) {
      say("[!!] " + e.getMessage() + "，请重新输入", C_ERR);
      return;
    }
    say("[地址] " + pendingSrc, C_DIM);
    say("      继续输入文件名后回车即可命名；也可直接 run（使用默认文件名），无需空行。", C_DIM);
    persistTaskCache();
  }

  /** V3：地址类输入判定（逻辑集中在 Core，便于单测） */
  private boolean looksLikeSource(String s) {
    return Core.looksLikeSource(s);
  }

  private boolean looksLikeTxtList(String s) {
    if (s.startsWith("content://") || s.startsWith("file://")) {
      String n = Store.displayName(this, s).toLowerCase();
      return n.endsWith(".txt");
    }
    String v = Core.stripQuotes(s).toLowerCase();
    return v.endsWith(".txt") && !v.startsWith("http");
  }

  private void addTask(String src, String title) {
    if (seen.contains(src)) { say("[提示] 该地址已在本批中，自动去重跳过: " + title, C_WARN); return; }
    seen.add(src);
    tasks.add(new Core.Task(src, title));
    say("      已添加: " + title, C_OK);
  }

  private void importSource(String src) {
    try {
      String text = Store.readText(this, src);
      Core.ListResult lr = Core.parseTaskFile(text, src, new Core.RefResolver() {
        public String resolve(String value, String listBase) {
          return Store.resolveLocalRef(listBase, value);
        }
      });
      for (String note : lr.notes) say("      [提示] " + note, C_WARN);
      for (Core.Task t : lr.tasks) addTask(t.src, t.title);
      if (lr.saveDir != null && !lr.saveDir.isEmpty())
        say("      [提示] 清单指定保存目录 " + lr.saveDir + "；安卓版按设定忽略，一律写入系统默认下载文件夹。", C_WARN);
      say("      清单导入完成：" + lr.tasks.size() + " 条任务（" + Store.displayName(this, src) + "），可直接 run。", C_OK);
      pendingSrc = "";
      persistTaskCache();
    } catch (Exception e) {
      say("[!!] 清单读取失败: " + e, C_ERR);
    }
  }

  private void pickFile() {
    try {
      Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
      i.addCategory(Intent.CATEGORY_OPENABLE);
      i.setType("*/*");
      i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
          "text/plain", "application/vnd.apple.mpegurl", "application/x-mpegurl",
          "audio/x-mpegurl", "application/octet-stream"});
      i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
          | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
      startActivityForResult(i, REQ_FILE);
      say("[提示] 已打开系统文件选择器，可选本地 .txt 清单或 .m3u8 文件。", C_DIM);
    } catch (Exception e) { say("[!!] 无法打开文件选择器: " + e, C_ERR); }
  }

  @Override protected void onActivityResult(int req, int res, Intent data) {
    super.onActivityResult(req, res, data);
    if (req != REQ_FILE || res != RESULT_OK || data == null || data.getData() == null) return;
    Uri u = data.getData();
    try {
      int take = data.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION
          | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
      getContentResolver().takePersistableUriPermission(u, take);
    } catch (Exception ignore) { }
    importUri(u, Store.displayName(this, u.toString()));
  }

  private void importUri(Uri u, String name) {
    String src = u.toString();
    String low = name.toLowerCase();
    say("[文件] 已接收: " + name + "  (" + src + ")", C_DIM);
    if (low.endsWith(".txt")) { importSource(src); return; }
    if (low.endsWith(".m3u8") || low.contains("m3u8")) {
      flushPending();
      try { pendingSrc = Core.normalizeSource(src); } catch (Exception e) { say("[!!] " + e.getMessage(), C_ERR); return; }
      say("[地址] " + pendingSrc, C_DIM);
      say("      可输入文件名后回车，或直接 run（默认文件名），无需空行。", C_DIM);
      return;
    }
    // 未知扩展名：按内容判断
    try {
      String text = Store.readText(this, src);
      if (text.contains("#EXTM3U")) {
        flushPending();
        pendingSrc = Core.normalizeSource(src);
        say("      （识别为 m3u8）可输入文件名，或直接 run。", C_DIM);
      } else importSource(src);
    } catch (Exception e) { say("[!!] 无法读取文件: " + e, C_ERR); }
  }

  /** 处理从微信/QQ/浏览器/文件管理器分享或打开的链接与文件 */
  private void handleIntent(Intent i) {
    if (i == null || intentHandled) return;
    intentHandled = true;
    try {
      String action = i.getAction();
      if (Intent.ACTION_SEND.equals(action)) {
        String txt = i.getStringExtra(Intent.EXTRA_TEXT);
        Uri stream = Build.VERSION.SDK_INT >= 16
            ? (Uri) i.getParcelableExtra(Intent.EXTRA_STREAM) : null;
        if (stream != null) { importUri(stream, Store.displayName(this, stream.toString())); return; }
        if (txt != null && !txt.trim().isEmpty()) {
          String t = txt.trim();
          if (t.contains("\n")) {
            Core.ListResult lr = Core.parseTaskFile(t, "");
            for (Core.Task task : lr.tasks) addTask(task.src, task.title);
            say("[分享] 已按 TXT 清单导入 " + lr.tasks.size() + " 条任务，可直接 run。", C_OK);
            persistTaskCache();
          } else {
            addSourceLine(t);
            say("[分享] 已接收分享的链接。", C_OK);
          }
        }
        return;
      }
      if (Intent.ACTION_VIEW.equals(action) && i.getData() != null) {
        Uri u = i.getData();
        importUri(u, Store.displayName(this, u.toString()));
      }
    } catch (Throwable t) {
      say("[!!] 分享内容处理异常：" + t, C_ERR);
    }
  }
}
