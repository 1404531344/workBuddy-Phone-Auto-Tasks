package com.fz.autotask;

import android.Manifest;
import android.app.Activity;
import android.app.AlarmManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

import com.fz.autotask.core.AlarmScheduler;
import com.fz.autotask.core.Config;
import com.fz.autotask.core.Module;
import com.fz.autotask.core.ModuleRegistry;
import com.fz.autotask.core.Runner;
import com.fz.autotask.core.SlotGuard;

import org.json.JSONArray;
import org.json.JSONObject;

public class MainActivity extends Activity {

    private Config cfg;

    private EditText timeEdit;
    private TextView statusText;
    private TextView lastText;
    private TextView accountInfo;
    private TextView wbOverview;
    private TextView loginStatus;
    private Button selAllBtn;
    private Button sortBtn;
    private boolean onHome = true;
    private boolean sortByCredit = true;
    private final java.util.Set<String> selected = new java.util.HashSet<>();
    private EditText searchEdit;
    /** uid -> {可用余额, 今日签到分, 是否已签, 更新时间文案, 连登天数, 签到活动累计} */
    private final java.util.Map<String, String[]> statCache = new java.util.concurrent.ConcurrentHashMap<>();
    /** uid -> 上次取到积分的时间戳：超过 2 分钟或跨天就重拉，避免月初发额度后卡片还是旧数 */
    private final java.util.Map<String, Long> statAt = new java.util.concurrent.ConcurrentHashMap<>();
    /** uid -> {state, 展示文案}（旅行任务） */
    private final java.util.Map<String, String[]> travelCache = new java.util.concurrent.ConcurrentHashMap<>();
    /** uid -> {今日活跃分, 本月活跃天数}（火焰图标用；今日分只用于取数，界面不展示） */
    private final java.util.Map<String, int[]> actCache = new java.util.concurrent.ConcurrentHashMap<>();
    /** uid -> {能量余额, 开一次消耗, 抽奖次数}（火焰右边那两颗角标用） */
    private final java.util.Map<String, int[]> growthCache = new java.util.concurrent.ConcurrentHashMap<>();
    /** 正在跑的模块 id / 账号 uid：对应卡片上转圈，跑完清掉。 */
    private final java.util.Set<String> runningModules = new java.util.HashSet<>();
    private final java.util.Set<String> runningAccounts = new java.util.HashSet<>();
    private boolean refreshingHome = false;
    private EditText homeSearch;
    private Button homeSelAll;
    private final java.util.Set<String> modSelected = new java.util.HashSet<>();
    private LinearLayout accountsBox;
    /** 调试入口（runmod / runall）在一次进程里只执行一次。 */
    private static boolean debugHookConsumed = false;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        cfg = new Config(this);
        // 调试入口（排障用，不影响正常使用）：
        //   adb shell am start -n com.fz.autotask/.MainActivity --es settime 0410   → 加一个时段并重排
        //   adb shell am start -n com.fz.autotask/.MainActivity --es runmod workbuddy-activity → 只跑这个模块
        try {
            String st = getIntent() == null ? null : getIntent().getStringExtra("settime");
            if (st != null && AlarmScheduler.parse(st) != null) {
                java.util.List<String> list = cfg.times();
                int[] t = AlarmScheduler.parse(st);
                String norm = String.format("%02d:%02d", t[0], t[1]);
                if (!list.contains(norm)) {
                    list.add(norm);
                    java.util.Collections.sort(list);
                    cfg.setTimes(list);
                }
                cfg.setAutoOn(true);
                AlarmScheduler.schedule(this, cfg.times());
            }
        } catch (Throwable ignored) {
        }
        try {
            final String only = getIntent() == null ? null : getIntent().getStringExtra("runmod");
            final boolean runAll = getIntent() != null && getIntent().hasExtra("runall");
            // 一次性：抽掉 extra，避免 Activity 被重建（旋转 / 从最近任务恢复）时又跑一遍
            if (getIntent() != null) {
                getIntent().removeExtra("runmod");
                getIntent().removeExtra("runall");
            }
            if (!debugHookConsumed && (runAll || (only != null && only.length() > 0))) {
                debugHookConsumed = true;
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        if (runAll) {
                            com.fz.autotask.core.Runner.runAll(MainActivity.this);
                        } else {
                            com.fz.autotask.core.Runner.runModules(MainActivity.this,
                                    java.util.Collections.singletonList(only));
                        }
                    }
                }, "autotask-debug-run").start();
            }
        } catch (Throwable ignored) {
        }
        ensurePermissions();
        autoImportIfChanged();
        migrateTimesOnce();
        // 看门狗（JobScheduler 周期任务）：闹钟被 ROM 抹掉后能自己补回来
        com.fz.autotask.core.WatchdogJob.ensure(this);
        if (cfg.autoOn() && !AlarmScheduler.timesValid(cfg.times())) {
            AlarmScheduler.cancel(this);
            AlarmScheduler.cancelTravel(this);
        } else if (cfg.autoOn()) {
            AlarmScheduler.schedule(this, cfg.times());
        } else {
            AlarmScheduler.cancel(this);
            AlarmScheduler.cancelTravel(this);
        }
        showHome();
    }

    /**
     * 一次性把老的单个时间扩成「对齐 BuddySwitch」的三个时段：
     * 保留用户原来的点，再补上桌面端签到 / 旅行用的 09:00 与 21:00。
     * 只跑一次；之后用户在界面上改成什么就是什么。
     */
    private void migrateTimesOnce() {
        if (cfg.timesMigrated()) {
            return;
        }
        cfg.setTimesMigrated(true);
        java.util.List<String> cur = cfg.times();
        if (cur.size() != 1) {
            return;   // 已经是多时段，说明配过了
        }
        java.util.List<String> next = new java.util.ArrayList<>(cur);
        for (String s : new String[]{"09:00", "21:00"}) {
            if (!next.contains(s)) {
                next.add(s);
            }
        }
        java.util.Collections.sort(next);
        cfg.setTimes(next);
    }

    /** 首页：标题 + 时间 + 一键签到 + 模块卡片（对应手绘稿）。 */
    private void showHome() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(0xFFF5F7FB);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(14), dp(20), dp(20));

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        TextView title = new TextView(this);
        title.setText("自动任务");
        title.setTextSize(22);
        title.setTextColor(0xFF182230);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        head.addView(title, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        TextView dot = new TextView(this);
        boolean on = cfg.autoOn();
        dot.setText("● " + (on ? "已开启" : "已关闭"));
        dot.setTextSize(11);
        dot.setTextColor(on ? 0xFF16AA5A : 0xFFB0B4BB);
        dot.setPadding(dp(6), dp(10), 0, 0);
        head.addView(dot);

        View gap2 = new View(this);
        head.addView(gap2, new LinearLayout.LayoutParams(0, 1, 1f));

        TextView timeTop = new TextView(this);
        timeTop.setText("时间 " + AlarmScheduler.display(cfg.times()));
        timeTop.setTextSize(12);
        timeTop.setTextColor(0xFF175CD3);
        timeTop.setBackground(roundedBg(0xFFEAF2FF, 18));
        timeTop.setPadding(dp(10), dp(7), dp(10), dp(7));
        timeTop.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                editTime();
            }
        });
        head.addView(timeTop);


        root.addView(head);

        TextView sub = new TextView(this);
        sub.setText(cfg.autoOn()
                ? ("每天 " + AlarmScheduler.display(cfg.times()) + " 按各模块签到点跑；当天签过或连续失败 3 次的模块后面不再重试，结束后只发一条通知")
                : "已关闭自动运行：点右上角齿轮开启，也可以自己点「一键签到」");
        sub.setTextSize(12);
        sub.setTextColor(0xFF667085);
        sub.setPadding(0, dp(4), 0, dp(2));
        root.addView(sub);

        // 最近运行卡片：时间、结果状态和模块摘要分区展示，点击可查看完整明细。
        root.addView(buildLastRunCard());

        // 漏跑检测：计划时间过了 10 分钟还没跑过 —— 基本就是被系统拦了
        long nextAt = cfg.nextRunAt();
        long lastAt = com.fz.autotask.core.RunLog.lastRunAt(this);
        if (nextAt > 0 && System.currentTimeMillis() > nextAt + 10 * 60 * 1000L && lastAt < nextAt) {
            TextView warn = new TextView(this);
            warn.setText("⚠ 定时任务被系统拦了："
                    + com.fz.autotask.core.AlarmScheduler.fmt(nextAt)
                    + " 那次没跑成。点这里开「自启动 / 允许后台运行」"
                    + "（设置 → 电池 → 应用耗电管理 → 自动任务）");
            warn.setTextColor(0xFFB42318);
            warn.setTextSize(12);
            warn.setPadding(dp(10), dp(8), dp(10), dp(8));
            android.graphics.drawable.GradientDrawable bgw = new android.graphics.drawable.GradientDrawable();
            bgw.setColor(0xFFFFF1F0);
            bgw.setCornerRadius(dp(8));
            warn.setBackground(bgw);
            warn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    // 先自己救一次：重排闹钟（顺便刷新 nextRunAt），再去设置页开权限
                    long w = AlarmScheduler.schedule(MainActivity.this, cfg.times());
                    toast(w > 0 ? ("已重新排上，下次 " + AlarmScheduler.fmt(w))
                            : "重排失败，去设置里允许「自启动 / 后台运行」");
                    try {
                        android.content.Intent ai = new android.content.Intent(
                                android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                        ai.setData(android.net.Uri.parse("package:" + getPackageName()));
                        startActivity(ai);
                    } catch (Exception ignored) {
                    }
                }
            });
            root.addView(warn);
        }

        // 首页两个入口：添加模块 / 一键签到（暂不绑定功能）
        LinearLayout homeActions = new LinearLayout(this);
        homeActions.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams halp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        halp.bottomMargin = dp(16);
        homeActions.setLayoutParams(halp);

        Button addModuleBtn = new Button(this);
        addModuleBtn.setText("＋  添加模块");
        styleButton(addModuleBtn, 0xFF067647, 0xFFECFDF3, true);
        LinearLayout.LayoutParams bmlp = new LinearLayout.LayoutParams(0, dp(46), 1f);
        bmlp.rightMargin = dp(10);
        addModuleBtn.setLayoutParams(bmlp);
        homeActions.addView(addModuleBtn);

        Button signBtn = new Button(this);
        signBtn.setText("✓  一键签到");
        styleButton(signBtn, 0xFFFFFFFF, 0xFF3977F6, false);
        signBtn.setLayoutParams(new LinearLayout.LayoutParams(0, dp(46), 1f));
        homeActions.addView(signBtn);

        root.addView(homeActions);
        addModuleBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                addModuleDialog();
            }
        });

        // 首页「一键签到」= 跑所有模块里的签到/领奖动作（等同长按模块卡）
        signBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (modSelected.isEmpty()) {
                    toast("先在下面勾选要跑的模块（或者勾「全选」）");
                    return;
                }
                final java.util.ArrayList<String> picked = new java.util.ArrayList<>(modSelected);
                // 先把转圈挂上，再开线程
                runningModules.clear();
                runningModules.addAll(picked);
                refreshingHome = true;
                showHome();
                refreshingHome = false;
                toast("已开始跑选中的 " + picked.size() + " 个模块");
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        com.fz.autotask.core.Runner.runModules(MainActivity.this, picked);
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                runningModules.clear();
                                if (onHome) {
                                    refreshingHome = true;
                                    showHome();
                                    refreshingHome = false;
                                }
                                toast("签到成功");
                                loadStats(true);   // 跑完必须强制刷新，否则卡片上的签到/积分还是旧值
                            }
                        });
                    }
                }).start();
            }
        });

        // 模块搜索与批量操作：和账号页使用同一套圆角表单、列表工具栏。
        homeSearch = new EditText(this);
        homeSearch.setHint("搜索模块名称或功能");
        homeSearch.setHintTextColor(0xFF98A2B3);
        homeSearch.setTextSize(14);
        homeSearch.setTextColor(0xFF182230);
        homeSearch.setSingleLine(true);
        homeSearch.setPadding(dp(14), 0, dp(14), 0);
        android.graphics.drawable.GradientDrawable homeSearchBg = roundedBg(0xFFFFFFFF, 12);
        homeSearchBg.setStroke(dp(1), 0xFFE4E7EC);
        homeSearch.setBackground(homeSearchBg);
        LinearLayout.LayoutParams homeSearchParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(44));
        homeSearchParams.bottomMargin = dp(10);
        root.addView(homeSearch, homeSearchParams);
        homeSearch.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(android.text.Editable s) {
                if (!refreshingHome) {
                    refreshingHome = true;
                    String keep = s.toString();
                    showHome();
                    refreshingHome = false;
                    if (homeSearch != null) {
                        homeSearch.setText(keep);
                        homeSearch.setSelection(keep.length());
                    }
                }
            }
        });

        LinearLayout tools = new LinearLayout(this);
        tools.setOrientation(LinearLayout.HORIZONTAL);
        tools.setGravity(android.view.Gravity.CENTER_VERTICAL);
        tools.setPadding(0, dp(4), 0, dp(8));
        TextView moduleTitle = textView("我的模块", 16, 0xFF344054);
        moduleTitle.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        tools.addView(moduleTitle, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Button sortM = new Button(this);
        sortM.setText("名称排序 ▾");
        sortM.setTextSize(12);
        sortM.setTextColor(0xFF475467);
        sortM.setBackground(null);
        sortM.setMinWidth(0);
        sortM.setMinimumWidth(0);
        sortM.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toast("模块已按名称排序"); }
        });
        tools.addView(sortM);

        homeSelAll = new Button(this);
        homeSelAll.setText("全选");
        homeSelAll.setTextSize(12);
        homeSelAll.setTextColor(0xFF475467);
        homeSelAll.setBackground(null);
        homeSelAll.setMinWidth(0);
        homeSelAll.setMinimumWidth(0);
        homeSelAll.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                java.util.List<String> ids = visibleModuleIds();
                if (modSelected.containsAll(ids) && !ids.isEmpty()) {
                    modSelected.clear();
                } else {
                    modSelected.clear();
                    modSelected.addAll(ids);
                }
                refreshingHome = true;
                showHome();
                refreshingHome = false;
            }
        });
        tools.addView(homeSelAll);

        Button delM = new Button(this);
        delM.setText("删除");
        delM.setTextSize(12);
        delM.setTextColor(0xFFD92D20);
        delM.setBackground(null);
        delM.setMinWidth(0);
        delM.setMinimumWidth(0);
        delM.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (modSelected.isEmpty()) { toast("先勾选要删除的模块"); return; }
                final int n = modSelected.size();
                new android.app.AlertDialog.Builder(MainActivity.this)
                        .setTitle("从首页删除 " + n + " 个模块？")
                        .setMessage("只是不在首页显示，账号与数据不会删除；之后可通过「添加模块」恢复。")
                        .setPositiveButton("删除", new android.content.DialogInterface.OnClickListener() {
                            @Override public void onClick(android.content.DialogInterface d, int w) {
                                java.util.Set<String> hid = cfg.hiddenModules();
                                hid.addAll(modSelected);
                                cfg.setHiddenModules(hid);
                                modSelected.clear();
                                refreshingHome = true;
                                showHome();
                                refreshingHome = false;
                                toast("已删除 " + n + " 个模块");
                            }
                        })
                        .setNegativeButton("取消", null)
                        .show();
            }
        });
        tools.addView(delM);
        root.addView(tools);

        String q = homeSearch.getText().toString().trim();
        java.util.Set<String> hidden = cfg.hiddenModules();
        java.util.List<String> shown = visibleModuleIds();
        if (shown.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText(q.isEmpty() ? "还没有模块，点上面「+ 添加模块」" : "没有匹配的模块");
            empty.setTextSize(12);
            empty.setTextColor(0xFF8A8F98);
            empty.setPadding(0, dp(6), 0, dp(6));
            root.addView(empty);
        }
        for (final Module m : ModuleRegistry.all()) {
            if ("demo".equals(m.id()) || isSubModule(m.id()) || hidden.contains(m.id())) {
                continue;
            }
            if (!q.isEmpty() && !m.name().contains(q) && !m.description().contains(q)) {
                continue;
            }
            View card = buildModuleCard(m);
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            clp.bottomMargin = dp(12);
            root.addView(card, clp);
        }
        if (homeSelAll != null) {
            java.util.List<String> vis = visibleModuleIds();
            homeSelAll.setText(!vis.isEmpty() && modSelected.containsAll(vis) ? "取消全选" : "全选");
        }
        scroll.addView(root);
        setContentView(scroll);
        onHome = true;
        setTitle("自动任务");
        loadStats();
    }

    /** 上次运行摘要：成功/失败、时间和模块结果分区，点卡片看完整明细。 */
    private View buildLastRunCard() {
        final String raw = cfg.lastResult();
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(16), dp(14), dp(16), dp(12));
        card.setBackground(roundedBg(0xFFFFFFFF, 16));
        card.setElevation(dp(1));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(10);
        params.bottomMargin = dp(16);
        card.setLayoutParams(params);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(android.view.Gravity.CENTER_VERTICAL);
        TextView title = textView("上次运行", 15, 0xFF344054);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        header.addView(title, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(header);

        if (raw == null || raw.trim().isEmpty()) {
            TextView empty = textView("暂无运行记录", 14, 0xFF667085);
            empty.setPadding(0, dp(14), 0, dp(4));
            card.addView(empty);
            TextView hint = textView("完成首次运行后，这里会展示各模块结果", 11, 0xFF98A2B3);
            hint.setPadding(0, dp(5), 0, dp(4));
            card.addView(hint);
            return card;
        }

        final String[] lines = raw.split("\\n");
        String head = lines.length > 0 ? lines[0] : "";
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile(
                "^(\\d{2}-\\d{2}\\s+\\d{2}:\\d{2})\\s+(\\d+)\\s+成功(?:\\s+/\\s+(\\d+)\\s+失败)?")
                .matcher(head);
        int okCount = 0;
        int failCount = 0;
        String time = "";
        if (matcher.find()) {
            time = matcher.group(1);
            try { okCount = Integer.parseInt(matcher.group(2)); } catch (Exception ignored) {}
            try { failCount = matcher.group(3) == null ? 0 : Integer.parseInt(matcher.group(3)); }
            catch (Exception ignored) {}
        } else {
            long at = cfg.lastAt();
            if (at > 0) {
                time = new java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA)
                        .format(new java.util.Date(at));
            }
            for (int i = 1; i < lines.length; i++) {
                if (lines[i].startsWith("✗")) failCount++;
                else okCount++;
            }
        }
        TextView status = textView(failCount > 0 ? failCount + " 个失败" : "全部完成", 11,
                failCount > 0 ? 0xFFD92D20 : 0xFF067647);
        status.setPadding(dp(9), dp(5), dp(9), dp(5));
        status.setBackground(roundedBg(failCount > 0 ? 0xFFFEF3F2 : 0xFFECFDF3, 20));
        header.addView(status);

        TextView meta = textView(time + (okCount > 0 ? "  ·  " + okCount + " 个模块成功" : ""),
                11, 0xFF98A2B3);
        meta.setPadding(0, dp(9), 0, dp(7));
        card.addView(meta);

        int shown = Math.min(lines.length - 1, 3);
        for (int i = 1; i <= shown; i++) {
            boolean failed = lines[i].startsWith("✗");
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(android.view.Gravity.TOP);
            row.setPadding(0, dp(5), 0, dp(5));
            TextView dot = textView("●", 9, failed ? 0xFFF04438 : 0xFF12B76A);
            dot.setPadding(0, dp(4), dp(9), 0);
            row.addView(dot);
            TextView result = textView(homeResultBrief(lines[i]), 13, 0xFF475467);
            row.addView(result, new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            card.addView(row);
        }
        if (lines.length - 1 > shown) {
            TextView more = textView("还有 " + (lines.length - 1 - shown) + " 个模块", 11, 0xFF98A2B3);
            more.setPadding(dp(19), dp(3), 0, dp(3));
            card.addView(more);
        }

        long next = cfg.nextRunAt();
        if (cfg.autoOn() && next > System.currentTimeMillis()) {
            TextView nextView = textView("下次计划  "
                    + com.fz.autotask.core.AlarmScheduler.fmt(next), 11, 0xFF667085);
            nextView.setPadding(0, dp(9), 0, dp(2));
            card.addView(nextView);
        }
        TextView detail = textView("查看完整结果  ›", 12, 0xFF175CD3);
        detail.setGravity(android.view.Gravity.END);
        detail.setPadding(0, dp(9), 0, dp(2));
        card.addView(detail);
        card.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                new android.app.AlertDialog.Builder(MainActivity.this)
                        .setTitle("最近运行详情")
                        .setMessage(raw)
                        .setPositiveButton("知道了", null)
                        .show();
            }
        });
        return card;
    }

    private String homeResultBrief(String line) {
        String s = line == null ? "" : line.trim();
        if (s.startsWith("✓") || s.startsWith("✗")) s = s.substring(1).trim();
        int semi = s.indexOf('；');
        if (semi > 0) s = s.substring(0, semi);
        int paren = s.indexOf('（');
        if (paren > 0) s = s.substring(0, paren).trim();
        return s.length() > 68 ? s.substring(0, 68) + "…" : s;
    }

    @Override
    public void onBackPressed() {
        if (!onHome) {
            showHome();
            return;
        }
        super.onBackPressed();
    }

    /** 改时间（首页右上角「时间」）。 */
    /** 改运行时刻：支持多个，用逗号隔开（对齐 BuddySwitch 的 09:00 / 21:00 双时段）。 */
    private void editTime() {
        final EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_DATETIME);
        input.setText(android.text.TextUtils.join(",", cfg.times()));
        input.setHint("01:40,09:00,21:00");
        new android.app.AlertDialog.Builder(this)
                .setTitle("每天几点执行（可写多个）")
                .setMessage("多个时间用逗号隔开，例如：\n00:00,09:00,21:00\n每个模块只在它自己的签到点跑（卡片右上角可改），当天签过或连续失败 3 次的模块后面不再重试，跑完只发一条通知。")
                .setView(input)
                .setPositiveButton("保存", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int which) {
                        String raw = input.getText().toString();
                        java.util.List<String> list = new java.util.ArrayList<>();
                        for (String p : raw.split("[,，;；\\s]+")) {
                            if (p.trim().isEmpty()) {
                                continue;
                            }
                            int[] t = AlarmScheduler.parse(p);
                            if (t == null) {
                                toast("「" + p.trim() + "」不是合法时间，写成 04:00 这样");
                                return;
                            }
                            String norm = String.format("%02d:%02d", t[0], t[1]);
                            if (!list.contains(norm)) {
                                list.add(norm);
                            }
                        }
                        if (list.isEmpty()) {
                            toast("至少写一个时间");
                            return;
                        }
                        java.util.Collections.sort(list);
                        cfg.setTimes(list);
                        String joined = android.text.TextUtils.join(" · ", list);
                        if (!cfg.autoOn()) {
                            toast("已保存 " + joined + "（自动任务未开启，不会自动跑）");
                            showHome();
                            return;
                        }
                        long when = AlarmScheduler.schedule(MainActivity.this, list);
                        if (when < 0) {
                            toast("注册失败，请检查「闹钟和提醒」权限");
                        } else {
                            toast("已保存 " + joined + "，下次 " + AlarmScheduler.fmt(when));
                        }
                        showHome();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showDetail() {
        onHome = false;
        setTitle("WorkBuddy · 自动任务");
        setContentView(buildDetailView());
        renderAccounts();
        refreshAccountInfo();
        loadStats();
    }

    // ==================== 豆包模块页 ====================

    private EditText doubaoSearch;
    private LinearLayout doubaoBox;
    private Button doubaoSelAll;
    private TextView doubaoOverview;
    private TextView doubaoRefreshState;
    private final java.util.Set<String> doubaoSelected = new java.util.HashSet<>();
    /** 豆包签到结果缓存：index -> {连登天数, 当前可用额度, 签到日期, 是否已签, 本次奖励} */
    private final java.util.Map<String, String[]> doubaoStatCache =
            new java.util.concurrent.ConcurrentHashMap<>();

    private void showDoubaoDetail() {
        onHome = false;
        setTitle("豆包 · 天天领额度");
        seedDoubaoStat();
        setContentView(buildDoubaoView());
        refreshDoubaoAccountInfo();
    }

    /** 进页先把上次签到结果（连登天数等）从 prefs 灌回内存缓存，否则重启后一律显示「—」。 */
    private void seedDoubaoStat() {
        try {
            org.json.JSONArray arr = cfg.doubaoAccounts();
            for (int i = 0; i < arr.length(); i++) {
                org.json.JSONObject o = arr.optJSONObject(i);
                if (o == null) {
                    continue;
                }
                String[] st = cfg.doubaoStat(doubaoKeyOf(i));
                if (st != null) {
                    doubaoStatCache.put(String.valueOf(i), st);
                }
            }
        } catch (Exception ignored) {
        }
    }

    /** 第 idx 个豆包账号的持久化键：优先 sessionid，没 Cookie 时退回下标。 */
    private String doubaoKeyOf(int idx) {
        try {
            org.json.JSONArray arr = cfg.doubaoAccounts();
            org.json.JSONObject o = arr.optJSONObject(idx);
            String sid = o == null ? "" : com.fz.autotask.modules.doubao.DoubaoClient.extractSessionId(o.optString("cookie", ""));
            return sid.isEmpty() ? "idx" + idx : sid;
        } catch (Exception e) {
            return "idx" + idx;
        }
    }

    /** 内存缓存 → prefs，让连登天数在重启后还在。 */
    private void persistDoubaoStat(int idx) {
        String[] st = doubaoStatCache.get(String.valueOf(idx));
        if (st != null) {
            cfg.saveDoubaoStat(doubaoKeyOf(idx), st);
        }
    }

    private View buildDoubaoView() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(0xFFF5F7FB);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(10), dp(16), dp(28));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(android.view.Gravity.CENTER_VERTICAL);
        TextView back = textView("‹", 32, 0xFF667085);
        back.setGravity(android.view.Gravity.CENTER);
        back.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showHome(); }
        });
        header.addView(back, new LinearLayout.LayoutParams(dp(40), dp(48)));
        LinearLayout heading = new LinearLayout(this);
        heading.setOrientation(LinearLayout.VERTICAL);
        TextView title = textView("账号管理", 21, 0xFF182230);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        heading.addView(title);
        heading.addView(textView("扫码登录，每天自动领取额度", 12, 0xFF98A2B3));
        header.addView(heading, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(header);

        LinearLayout overview = new LinearLayout(this);
        overview.setOrientation(LinearLayout.VERTICAL);
        overview.setPadding(dp(18), dp(16), dp(18), dp(14));
        android.graphics.drawable.GradientDrawable overviewBg = new android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                new int[]{0xFFE8F1FF, 0xFFF1EBFF});
        overviewBg.setCornerRadius(dp(18));
        overview.setBackground(overviewBg);
        LinearLayout.LayoutParams overviewParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        overviewParams.topMargin = dp(14);
        overviewParams.bottomMargin = dp(16);
        overview.setLayoutParams(overviewParams);
        TextView overviewTitle = textView("豆包 · 天天领额度", 13, 0xFF475467);
        overviewTitle.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        overview.addView(overviewTitle);
        doubaoOverview = textView("0 个账号", 24, 0xFF175CD3);
        doubaoOverview.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        doubaoOverview.setPadding(0, dp(7), 0, dp(4));
        overview.addView(doubaoOverview);
        doubaoRefreshState = textView("正在同步账号信息…", 12, 0xFF667085);
        overview.addView(doubaoRefreshState);
        root.addView(overview);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        Button signAll = new Button(this);
        signAll.setText("✓  一键签到");
        styleButton(signAll, 0xFFFFFFFF, 0xFF3977F6, false);
        LinearLayout.LayoutParams signParams = new LinearLayout.LayoutParams(0, dp(46), 1.15f);
        signParams.rightMargin = dp(10);
        actions.addView(signAll, signParams);
        signAll.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { doubaoSignAll(); }
        });
        Button addBtn = new Button(this);
        addBtn.setText("＋  添加账号");
        styleButton(addBtn, 0xFF175CD3, 0xFFFFFFFF, true);
        actions.addView(addBtn, new LinearLayout.LayoutParams(0, dp(46), 1f));
        addBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { startDoubaoLogin(); }
        });
        root.addView(actions);

        doubaoSearch = new EditText(this);
        doubaoSearch.setSingleLine(true);
        doubaoSearch.setHint("搜索账号昵称");
        doubaoSearch.setHintTextColor(0xFF98A2B3);
        doubaoSearch.setTextSize(14);
        doubaoSearch.setTextColor(0xFF182230);
        doubaoSearch.setPadding(dp(14), 0, dp(14), 0);
        android.graphics.drawable.GradientDrawable searchBg = roundedBg(0xFFFFFFFF, 12);
        searchBg.setStroke(dp(1), 0xFFE4E7EC);
        doubaoSearch.setBackground(searchBg);
        LinearLayout.LayoutParams searchParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(44));
        searchParams.topMargin = dp(16);
        root.addView(doubaoSearch, searchParams);

        LinearLayout listTools = new LinearLayout(this);
        listTools.setOrientation(LinearLayout.HORIZONTAL);
        listTools.setGravity(android.view.Gravity.CENTER_VERTICAL);
        listTools.setPadding(0, dp(14), 0, dp(8));
        TextView listTitle = textView("账号列表", 15, 0xFF344054);
        listTitle.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        listTools.addView(listTitle, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        doubaoSelAll = new Button(this);
        doubaoSelAll.setText("全选");
        doubaoSelAll.setTextSize(12);
        doubaoSelAll.setTextColor(0xFF475467);
        doubaoSelAll.setBackground(null);
        doubaoSelAll.setMinWidth(0);
        doubaoSelAll.setMinimumWidth(0);
        listTools.addView(doubaoSelAll);
        Button delBtn = new Button(this);
        delBtn.setText("删除");
        delBtn.setTextSize(12);
        delBtn.setTextColor(0xFFD92D20);
        delBtn.setBackground(null);
        delBtn.setMinWidth(0);
        delBtn.setMinimumWidth(0);
        listTools.addView(delBtn);
        root.addView(listTools);

        doubaoBox = new LinearLayout(this);
        doubaoBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(doubaoBox);
        TextView tip = textView("额度为实时查询结果 · Cookie 失效后请重新添加账号", 11, 0xFF98A2B3);
        tip.setGravity(android.view.Gravity.CENTER);
        tip.setPadding(0, dp(10), 0, 0);
        root.addView(tip);

        doubaoSearch.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int st, int c, int a) {}
            @Override public void onTextChanged(CharSequence s, int st, int b, int c) {}
            @Override public void afterTextChanged(android.text.Editable s) { renderDoubaoAccounts(); }
        });
        doubaoSelAll.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                org.json.JSONArray arr = cfg.doubaoAccounts();
                boolean all = arr.length() > 0;
                for (int i = 0; i < arr.length(); i++) {
                    if (!doubaoSelected.contains(String.valueOf(i))) { all = false; break; }
                }
                doubaoSelected.clear();
                if (!all) {
                    for (int i = 0; i < arr.length(); i++) doubaoSelected.add(String.valueOf(i));
                }
                renderDoubaoAccounts();
            }
        });
        delBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (doubaoSelected.isEmpty()) { toast("先勾选要删除的账号"); return; }
                final int n = doubaoSelected.size();
                new android.app.AlertDialog.Builder(MainActivity.this)
                        .setTitle("删除账号")
                        .setMessage("确定删除选中的 " + n + " 个账号吗？此操作只移除本机登录信息。")
                        .setPositiveButton("删除", new android.content.DialogInterface.OnClickListener() {
                            @Override public void onClick(android.content.DialogInterface d, int w) {
                                org.json.JSONArray arr = cfg.doubaoAccounts();
                                org.json.JSONArray out = new org.json.JSONArray();
                                for (int i = 0; i < arr.length(); i++) {
                                    if (!doubaoSelected.contains(String.valueOf(i))) out.put(arr.optJSONObject(i));
                                }
                                doubaoSelected.clear();
                                cfg.saveDoubaoAccounts(out);
                                renderDoubaoAccounts();
                                toast("已删除 " + n + " 个账号");
                            }
                        })
                        .setNegativeButton("取消", null)
                        .show();
            }
        });
        renderDoubaoAccounts();
        scroll.addView(root);
        return scroll;
    }

    private void renderDoubaoAccounts() {
        if (doubaoBox == null) return;
        doubaoBox.removeAllViews();
        org.json.JSONArray arr = cfg.doubaoAccounts();
        String q = doubaoSearch == null ? "" : doubaoSearch.getText().toString().trim().toLowerCase();
        if (doubaoOverview != null) {
            int known = 0;
            int signed = 0;
            for (int i = 0; i < arr.length(); i++) {
                String[] stat = doubaoStatCache.get(String.valueOf(i));
                if (stat != null && stat.length > 3 && stat[3] != null && !stat[3].isEmpty()) {
                    known++;
                    if ("1".equals(stat[3])) signed++;
                }
            }
            doubaoOverview.setText(arr.length() + " 个账号"
                    + (known > 0 ? "  ·  " + signed + " 个今日已签" : ""));
        }

        // 清理已删除账号的勾选
        java.util.Set<String> alive = new java.util.HashSet<>();
        for (int i = 0; i < arr.length(); i++) {
            alive.add(String.valueOf(i));
        }
        doubaoSelected.retainAll(alive);

        int shown = 0;
        for (int i = 0; i < arr.length(); i++) {
            org.json.JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String name = o.optString("name", "豆包 " + (i + 1));
            if (!q.isEmpty() && !name.toLowerCase().contains(q)) continue;
            doubaoBox.addView(buildDoubaoCard(i, o));
            shown++;
        }

        // 更新全选按钮文字
        boolean all = arr.length() > 0;
        for (int i = 0; i < arr.length(); i++) {
            if (!doubaoSelected.contains(String.valueOf(i))) { all = false; break; }
        }
        doubaoSelAll.setText(all ? "取消全选" : "全选");

        if (shown == 0) {
            TextView t = textView(arr.length() == 0 ? "还没有账号\n点击上方「添加账号」扫码登录" : "没有匹配的账号",
                    14, 0xFF98A2B3);
            t.setGravity(android.view.Gravity.CENTER);
            t.setPadding(dp(20), dp(36), dp(20), dp(36));
            t.setBackground(roundedBg(0xFFFFFFFF, 16));
            doubaoBox.addView(t);
        }
    }

    /** 豆包账号卡片：突出实时额度，签到状态、连续天数和操作分区展示。 */
    private View buildDoubaoCard(final int idx, final org.json.JSONObject o) {
        String name = o.optString("name", "豆包 " + (idx + 1));
        String cookie = o.optString("cookie", "");
        long savedAt = o.optLong("savedAt", 0);
        boolean valid = com.fz.autotask.modules.doubao.DoubaoClient.isValidCookie(cookie);
        String key = String.valueOf(idx);
        String[] stat = doubaoStatCache.get(key);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(14), dp(14), dp(12));
        android.graphics.drawable.GradientDrawable bg = roundedBg(0xFFFFFFFF, 16);
        bg.setStroke(dp(1), doubaoSelected.contains(key) ? 0xFF84ADFF : 0xFFE9EDF3);
        card.setBackground(bg);
        card.setElevation(dp(1));
        LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cp.bottomMargin = dp(12);
        card.setLayoutParams(cp);

        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(android.view.Gravity.CENTER_VERTICAL);
        android.widget.CheckBox cb = new android.widget.CheckBox(this);
        cb.setChecked(doubaoSelected.contains(key));
        cb.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(android.widget.CompoundButton b, boolean checked) {
                if (checked) doubaoSelected.add(key); else doubaoSelected.remove(key);
                renderDoubaoAccounts();
            }
        });
        topRow.addView(cb, new LinearLayout.LayoutParams(dp(36), dp(44)));

        TextView avatar = textView(name.isEmpty() ? "豆" : name.substring(0, 1), 18, 0xFFFFFFFF);
        avatar.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        avatar.setGravity(android.view.Gravity.CENTER);
        android.graphics.drawable.GradientDrawable ab = roundedBg(avatarColor(name), 22);
        avatar.setBackground(ab);
        LinearLayout.LayoutParams avp = new LinearLayout.LayoutParams(dp(44), dp(44));
        avp.rightMargin = dp(12);
        topRow.addView(avatar, avp);

        TextView nameView = textView(name, 16, 0xFF182230);
        nameView.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        nameView.setSingleLine(true);
        nameView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        nameView.setPadding(0, 0, dp(8), 0);
        nameView.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { doubaoRename(idx, o.optString("name", "")); }
        });
        // 名称 + 登录时间竖排：省掉底部那行，卡片更扁
        String time = "登录时间未记录";
        if (savedAt > 0) {
            java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA);
            time = "登录于 " + sdf.format(new java.util.Date(savedAt));
        }
        LinearLayout nameCol = new LinearLayout(this);
        nameCol.setOrientation(LinearLayout.VERTICAL);
        nameCol.addView(nameView);
        TextView timeView = textView(time, 10, 0xFF98A2B3);
        timeView.setSingleLine(true);
        nameCol.addView(timeView);
        topRow.addView(nameCol, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        String badgeText;
        int badgeColor, badgeBg;
        if (!valid) {
            badgeText = "Cookie 失效"; badgeColor = 0xFFD92D20; badgeBg = 0xFFFEF3F2;
        } else if (stat != null && stat.length > 3 && "1".equals(stat[3])) {
            badgeText = "今日已签"; badgeColor = 0xFF067647; badgeBg = 0xFFECFDF3;
        } else if (stat != null && stat.length > 3 && "0".equals(stat[3])) {
            badgeText = "待签到"; badgeColor = 0xFFB54708; badgeBg = 0xFFFFFAEB;
        } else {
            badgeText = "已登录"; badgeColor = 0xFF175CD3; badgeBg = 0xFFEFF4FF;
        }
        TextView badge = textView(badgeText, 11, badgeColor);
        badge.setGravity(android.view.Gravity.CENTER);
        badge.setPadding(dp(9), dp(5), dp(9), dp(5));
        badge.setBackground(roundedBg(badgeBg, 20));
        topRow.addView(badge);
        card.addView(topRow);

        LinearLayout metrics = new LinearLayout(this);
        metrics.setOrientation(LinearLayout.HORIZONTAL);
        metrics.setGravity(android.view.Gravity.CENTER_VERTICAL);
        metrics.setPadding(dp(12), dp(9), dp(12), dp(9));
        metrics.setBackground(roundedBg(0xFFF7F9FC, 12));
        LinearLayout.LayoutParams metricParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        metricParams.topMargin = dp(10);
        card.addView(metrics, metricParams);

        LinearLayout creditBox = new LinearLayout(this);
        creditBox.setOrientation(LinearLayout.VERTICAL);
        creditBox.addView(textView("可用额度", 11, 0xFF667085));
        String credit = stat == null || stat.length < 2 || stat[1] == null || stat[1].isEmpty()
                ? "—" : formatAmount(stat[1]);
        TextView creditValue = textView(credit, 22, valid ? 0xFF175CD3 : 0xFF98A2B3);
        creditValue.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        creditValue.setPadding(0, dp(3), 0, 0);
        creditBox.addView(creditValue);
        metrics.addView(creditBox, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout streakBox = new LinearLayout(this);
        streakBox.setOrientation(LinearLayout.VERTICAL);
        streakBox.setGravity(android.view.Gravity.END);
        streakBox.addView(textView("连续签到", 11, 0xFF667085));
        String days = stat == null || stat.length < 1 || stat[0] == null || stat[0].isEmpty()
                || "0".equals(stat[0]) ? "—" : stat[0] + " 天";
        TextView streakValue = textView(days, 16, 0xFF344054);
        streakValue.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        streakValue.setGravity(android.view.Gravity.END);
        streakValue.setPadding(0, dp(6), 0, 0);
        streakBox.addView(streakValue);
        metrics.addView(streakBox);

        // 签到按钮和额度/连签同一行，省一行高度
        Button signOne = new Button(this);
        signOne.setText("签到");
        signOne.setTextSize(12);
        signOne.setTextColor(valid ? 0xFF175CD3 : 0xFF98A2B3);
        signOne.setBackground(roundedBg(valid ? 0xFFEFF4FF : 0xFFF2F4F7, 10));
        signOne.setEnabled(valid);
        signOne.setMinWidth(0);
        signOne.setMinimumWidth(0);
        signOne.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { doubaoSignOne(idx); }
        });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(dp(64), dp(34));
        slp.leftMargin = dp(10);
        metrics.addView(signOne, slp);

        if (stat != null && stat.length > 4 && stat[4] != null
                && !stat[4].isEmpty() && !"0".equals(stat[4])) {
            TextView reward = textView("本次签到  +" + stat[4] + " 额度", 11, 0xFF067647);
            reward.setPadding(dp(10), dp(5), dp(10), dp(5));
            reward.setBackground(roundedBg(0xFFECFDF3, 8));
            LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            rp.topMargin = dp(6);
            card.addView(reward, rp);
        }

        return card;
    }

    /** 打开豆包页即刷新真实昵称和可用额度；昵称失败时保留原值，额度失败时保留旧值。 */
    private void refreshDoubaoAccountInfo() {
        final org.json.JSONArray accounts = cfg.doubaoAccounts();
        if (accounts.length() == 0) {
            if (doubaoRefreshState != null) doubaoRefreshState.setText("添加账号后即可自动签到");
            return;
        }
        new Thread(new Runnable() {
            @Override public void run() {
                boolean namesChanged = false;
                int updated = 0;
                int failed = 0;
                for (int i = 0; i < accounts.length(); i++) {
                    org.json.JSONObject o = accounts.optJSONObject(i);
                    if (o == null) continue;
                    String cookie = o.optString("cookie", "");
                    if (!com.fz.autotask.modules.doubao.DoubaoClient.isValidCookie(cookie)) {
                        failed++;
                        continue;
                    }
                    String nickname = com.fz.autotask.modules.doubao.DoubaoClient.fetchNickname(cookie);
                    if (!nickname.isEmpty() && !o.optBoolean("name_customized", false)
                            && !nickname.equals(o.optString("name", ""))) {
                        try { o.put("name", nickname); } catch (Exception ignored) {}
                        namesChanged = true;
                    }
                    long credit = com.fz.autotask.modules.doubao.DoubaoClient.availableCredit(cookie);
                    if (credit >= 0) {
                        updated++;
                        String key = String.valueOf(i);
                        String[] old = doubaoStatCache.get(key);
                        String[] next = new String[]{"", "", "", "", ""};
                        if (old != null) System.arraycopy(old, 0, next, 0, Math.min(old.length, next.length));
                        next[1] = String.valueOf(credit);
                        doubaoStatCache.put(key, next);
                        try {
                            persistDoubaoStat(Integer.parseInt(key));
                        } catch (Exception ignored) {
                        }
                    } else {
                        failed++;
                    }
                }
                final boolean changed = namesChanged;
                final int updateCount = updated;
                final int failCount = failed;
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        if (changed) cfg.saveDoubaoAccounts(accounts);
                        if (!onHome && doubaoBox != null && doubaoBox.isShown()) {
                            renderDoubaoAccounts();
                            String now = new java.text.SimpleDateFormat("HH:mm", java.util.Locale.CHINA)
                                    .format(new java.util.Date());
                            doubaoRefreshState.setText(failCount == 0
                                    ? "昵称与额度已更新 · " + now
                                    : "已更新 " + updateCount + " 个账号，其余可点签到重试");
                        }
                    }
                });
            }
        }, "doubao-account-info").start();
    }

    /** 改豆包账号显示名。 */
    private void doubaoRename(final int idx, final String oldName) {
        final EditText input = new EditText(this);
        input.setText(oldName);
        input.setSelection(input.getText().length());
        new android.app.AlertDialog.Builder(this)
                .setTitle("修改账号名")
                .setView(input)
                .setPositiveButton("保存", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        String newName = input.getText().toString().trim();
                        if (newName.isEmpty()) return;
                        org.json.JSONArray arr = cfg.doubaoAccounts();
                        org.json.JSONObject o = arr.optJSONObject(idx);
                        if (o != null) {
                            try {
                                o.put("name", newName);
                                o.put("name_customized", true);
                            } catch (Exception ignored) {}
                            cfg.saveDoubaoAccounts(arr);
                            renderDoubaoAccounts();
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 签到单个豆包账号。 */
    private void doubaoSignOne(final int idx) {
        org.json.JSONArray arr = cfg.doubaoAccounts();
        org.json.JSONObject o = arr.optJSONObject(idx);
        if (o == null) return;
        String cookie = o.optString("cookie", "");
        String name = o.optString("name", "豆包 " + (idx + 1));
        toast("正在签到 " + name + "…");
        if (doubaoRefreshState != null) doubaoRefreshState.setText("正在签到并刷新可用额度…");
        final String fCookie = cookie;
        final String fKey = String.valueOf(idx);
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    final com.fz.autotask.modules.doubao.DoubaoClient.Result r =
                            com.fz.autotask.modules.doubao.DoubaoClient.checkin(fCookie);
                    final long credit = com.fz.autotask.modules.doubao.DoubaoClient.availableCredit(fCookie);
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            if (r.code == 0) {
                                String[] old = doubaoStatCache.get(fKey);
                                String creditText = credit >= 0 ? String.valueOf(credit)
                                        : old != null && old.length > 1 ? old[1] : "";
                                doubaoStatCache.put(fKey, new String[]{
                                        String.valueOf(r.continuousDays),
                                        creditText,
                                        r.checkinDate,
                                        r.checkedIn ? "1" : "0",
                                        String.valueOf(r.rewardAmount)
                                });
                                persistDoubaoStat(idx);
                                toast(credit >= 0
                                        ? "已签到，连登 " + r.continuousDays + " 天，可用额度 " + credit
                                        : "已签到，连登 " + r.continuousDays + " 天，本次奖励 " + r.rewardAmount);
                            } else {
                                toast("签到失败: " + r.msg);
                            }
                            renderDoubaoAccounts();
                            if (doubaoRefreshState != null) {
                                doubaoRefreshState.setText((r.code == 0 ? "签到完成，额度已刷新" : "签到未完成 · " + r.msg)
                                        + " · " + new java.text.SimpleDateFormat("HH:mm", java.util.Locale.CHINA)
                                        .format(new java.util.Date()));
                            }
                        }
                    });
                } catch (final Exception e) {
                    runOnUiThread(new Runnable() {
                        @Override public void run() { toast("签到异常: " + e.getMessage()); }
                    });
                }
            }
        }, "doubao-sign-one").start();
    }

    /** 一键签到所有豆包账号。 */
    private void doubaoSignAll() {
        org.json.JSONArray arr = cfg.doubaoAccounts();
        if (arr.length() == 0) { toast("还没有豆包账号，请先添加"); return; }
        toast("正在签到所有豆包账号…");
        if (doubaoRefreshState != null) doubaoRefreshState.setText("正在批量签到，请稍候…");
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    // 用 Module.run() 跑，结果写缓存
                    org.json.JSONArray accounts = cfg.doubaoAccounts();
                    for (int i = 0; i < accounts.length(); i++) {
                        org.json.JSONObject o = accounts.optJSONObject(i);
                        if (o == null) continue;
                        String cookie = o.optString("cookie", "");
                        if (!com.fz.autotask.modules.doubao.DoubaoClient.isValidCookie(cookie)) continue;
                        try {
                            com.fz.autotask.modules.doubao.DoubaoClient.Result r =
                                    com.fz.autotask.modules.doubao.DoubaoClient.checkin(cookie);
                            if (r.code == 0) {
                                long credit = com.fz.autotask.modules.doubao.DoubaoClient.availableCredit(cookie);
                                String[] old = doubaoStatCache.get(String.valueOf(i));
                                String creditText = credit >= 0 ? String.valueOf(credit)
                                        : old != null && old.length > 1 ? old[1] : "";
                                doubaoStatCache.put(String.valueOf(i), new String[]{
                                        String.valueOf(r.continuousDays),
                                        creditText,
                                        r.checkinDate,
                                        r.checkedIn ? "1" : "0",
                                        String.valueOf(r.rewardAmount)
                                });
                                persistDoubaoStat(i);
                            }
                        } catch (Exception ignored) {}
                    }
                    // 用 Module.run() 拿汇总文案
                    final String result = new com.fz.autotask.modules.doubao.DoubaoModule().run(cfg);
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            toast(result);
                            renderDoubaoAccounts();
                            if (doubaoRefreshState != null) {
                                doubaoRefreshState.setText("批量签到完成 · " + new java.text.SimpleDateFormat(
                                        "HH:mm", java.util.Locale.CHINA).format(new java.util.Date()));
                            }
                        }
                    });
                } catch (final Exception e) {
                    runOnUiThread(new Runnable() {
                        @Override public void run() { toast("签到失败: " + e.getMessage()); }
                    });
                }
            }
        }, "doubao-sign-all").start();
    }

    private void startDoubaoLogin() {
        try {
            android.content.Intent i = new android.content.Intent(this, DoubaoLoginActivity.class);
            startActivityForResult(i, 4711);
        } catch (Throwable e) {
            toast("打不开登录页：" + e.getMessage());
        }
    }

    @Override
    protected void onActivityResult(int req, int res, android.content.Intent data) {
        super.onActivityResult(req, res, data);
        if (req == 4711 && res == RESULT_OK && data != null) {
            String cookie = com.fz.autotask.modules.doubao.DoubaoClient.normalizeCookie(
                    data.getStringExtra("cookie"));
            if (cookie.isEmpty()) return;
            org.json.JSONArray arr = cfg.doubaoAccounts();
            org.json.JSONObject o = new org.json.JSONObject();
            try {
                String nick = data.getStringExtra("nickname");
                if (nick == null || nick.trim().isEmpty()) {
                    nick = "豆包 " + (arr.length() + 1);
                }
                o.put("name", nick.trim());
                o.put("cookie", cookie);
                o.put("savedAt", data.getLongExtra("savedAt", System.currentTimeMillis()));
                // 同一个 sessionid 只留一条：重新登录同一个号是「更新」，不是「再加一个」
                String sid = com.fz.autotask.core.Config.doubaoSessionId(cookie);
                int exist = -1;
                for (int i = 0; i < arr.length(); i++) {
                    org.json.JSONObject x = arr.optJSONObject(i);
                    if (x != null && !sid.isEmpty()
                            && sid.equals(com.fz.autotask.core.Config.doubaoSessionId(x.optString("cookie", "")))) {
                        exist = i;
                        break;
                    }
                }
                boolean wasUpdate = exist >= 0;
                if (wasUpdate) {
                    arr.put(exist, o);
                } else {
                    arr.put(o);
                    exist = arr.length() - 1;
                }
                cfg.saveDoubaoAccounts(arr);
                toast((wasUpdate ? "已更新 " : "已添加 ") + nick.trim());
                // 添加后立即签到
                doubaoSignOne(exist);
            } catch (Throwable ignored) {}
            if (!onHome) {
                showDoubaoDetail();
            }
        }
    }

    /** WorkBuddy 模块页：概览、批量操作、搜索和账号卡片。 */
    private View buildDetailView() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(0xFFF5F7FB);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(10), dp(16), dp(28));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(android.view.Gravity.CENTER_VERTICAL);
        TextView back = textView("‹", 32, 0xFF667085);
        back.setGravity(android.view.Gravity.CENTER);
        back.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showHome(); }
        });
        header.addView(back, new LinearLayout.LayoutParams(dp(40), dp(48)));
        LinearLayout heading = new LinearLayout(this);
        heading.setOrientation(LinearLayout.VERTICAL);
        TextView title = textView("WorkBuddy 账号", 21, 0xFF182230);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        heading.addView(title);
        heading.addView(textView("签到、旅行与活跃任务集中管理", 12, 0xFF98A2B3));
        header.addView(heading, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(header);

        LinearLayout overview = new LinearLayout(this);
        overview.setOrientation(LinearLayout.VERTICAL);
        overview.setPadding(dp(18), dp(16), dp(18), dp(14));
        android.graphics.drawable.GradientDrawable overviewBg = new android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                new int[]{0xFFE7F8F0, 0xFFEAF2FF});
        overviewBg.setCornerRadius(dp(18));
        overview.setBackground(overviewBg);
        LinearLayout.LayoutParams overviewParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        overviewParams.topMargin = dp(14);
        overviewParams.bottomMargin = dp(16);
        overview.setLayoutParams(overviewParams);
        TextView overviewTitle = textView("自动化工作台", 13, 0xFF475467);
        overviewTitle.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        overview.addView(overviewTitle);
        wbOverview = textView("0 个账号", 24, 0xFF067647);
        wbOverview.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        wbOverview.setPadding(0, dp(7), 0, dp(5));
        overview.addView(wbOverview);
        accountInfo = textView("正在读取账号状态…", 12, 0xFF667085);
        overview.addView(accountInfo);
        root.addView(overview);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        Button signAll = new Button(this);
        signAll.setText("✓  一键签到");
        styleButton(signAll, 0xFFFFFFFF, 0xFF3977F6, false);
        LinearLayout.LayoutParams signParams = new LinearLayout.LayoutParams(0, dp(46), 1.15f);
        signParams.rightMargin = dp(10);
        actions.addView(signAll, signParams);
        Button addTop = new Button(this);
        addTop.setText("＋  添加账号");
        styleButton(addTop, 0xFF175CD3, 0xFFFFFFFF, true);
        actions.addView(addTop, new LinearLayout.LayoutParams(0, dp(46), 1f));
        root.addView(actions);

        searchEdit = new EditText(this);
        searchEdit.setSingleLine(true);
        searchEdit.setHint("搜索昵称、UID 或备注");
        searchEdit.setHintTextColor(0xFF98A2B3);
        searchEdit.setTextSize(14);
        searchEdit.setTextColor(0xFF182230);
        searchEdit.setPadding(dp(14), 0, dp(14), 0);
        android.graphics.drawable.GradientDrawable searchBg = roundedBg(0xFFFFFFFF, 12);
        searchBg.setStroke(dp(1), 0xFFE4E7EC);
        searchEdit.setBackground(searchBg);
        LinearLayout.LayoutParams searchParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(44));
        searchParams.topMargin = dp(16);
        root.addView(searchEdit, searchParams);

        LinearLayout tools = new LinearLayout(this);
        tools.setOrientation(LinearLayout.HORIZONTAL);
        tools.setGravity(android.view.Gravity.CENTER_VERTICAL);
        tools.setPadding(0, dp(14), 0, dp(8));
        TextView listTitle = textView("账号列表", 15, 0xFF344054);
        listTitle.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        tools.addView(listTitle, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        sortBtn = new Button(this);
        sortBtn.setText("积分排序 ▾");
        sortBtn.setTextSize(12);
        sortBtn.setTextColor(0xFF475467);
        sortBtn.setBackground(null);
        sortBtn.setMinWidth(0);
        sortBtn.setMinimumWidth(0);
        sortBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                new android.app.AlertDialog.Builder(MainActivity.this)
                        .setTitle("账号排序")
                        .setItems(new String[]{"积分从高到低"}, new android.content.DialogInterface.OnClickListener() {
                            @Override public void onClick(android.content.DialogInterface d, int which) {
                                sortByCredit = true;
                                renderAccounts();
                            }
                        }).show();
            }
        });
        tools.addView(sortBtn);
        selAllBtn = new Button(this);
        selAllBtn.setText("全选");
        selAllBtn.setTextSize(12);
        selAllBtn.setTextColor(0xFF475467);
        selAllBtn.setBackground(null);
        selAllBtn.setMinWidth(0);
        selAllBtn.setMinimumWidth(0);
        tools.addView(selAllBtn);
        Button delBtn = new Button(this);
        delBtn.setText("删除");
        delBtn.setTextSize(12);
        delBtn.setTextColor(0xFFD92D20);
        delBtn.setBackground(null);
        delBtn.setMinWidth(0);
        delBtn.setMinimumWidth(0);
        tools.addView(delBtn);
        root.addView(tools);

        signAll.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                signAllNow();
            }
        });

        accountsBox = new LinearLayout(this);
        accountsBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(accountsBox);


        loginStatus = textView("", 12, 0xFF667085);
        loginStatus.setPadding(dp(2), dp(12), dp(2), dp(4));
        root.addView(loginStatus);

        searchEdit.addTextChangedListener(new android.text.TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int st, int c, int a) {
            }

            @Override
            public void onTextChanged(CharSequence s, int st, int b, int c) {
            }

            @Override
            public void afterTextChanged(android.text.Editable s) {
                renderAccounts();
            }
        });

        selAllBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                JSONArray arr = cfg.wbAccounts();
                boolean all = arr.length() > 0;
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) {
                        continue;
                    }
                    if (!selected.contains(str(o, "uid"))) {
                        all = false;
                        break;
                    }
                }
                selected.clear();
                if (!all) {
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject o = arr.optJSONObject(i);
                        if (o != null) {
                            selected.add(str(o, "uid"));
                        }
                    }
                }
                renderAccounts();
            }
        });

        delBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (selected.isEmpty()) {
                    toast("先勾选要删的账号");
                    return;
                }
                final int n = selected.size();
                new android.app.AlertDialog.Builder(MainActivity.this)
                        .setMessage("删除选中的 " + n + " 个账号？")
                        .setPositiveButton("删除", new android.content.DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(android.content.DialogInterface d, int w) {
                                // 精确删除：不能走 saveWbAccounts（它会按 uid 把库里的旧账号并回来）
                                int removed = cfg.removeWbAccounts(new java.util.ArrayList<String>(selected));
                                for (String u : selected) {
                                    statCache.remove(u);
                                    travelCache.remove(u);
                                    growthCache.remove(u);
                                }
                                selected.clear();
                                renderAccounts();
                                refreshAccountInfo();
                                toast(removed > 0 ? ("已删除 " + removed + " 个") : "没找到要删的账号，刷新一下列表再试");
                            }
                        })
                        .setNegativeButton("取消", null)
                        .show();
            }
        });

        addTop.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                // 只支持手机号 + 验证码登录：先给一次明确提醒，再开浏览器
                new android.app.AlertDialog.Builder(MainActivity.this)
                        .setTitle("添加 WorkBuddy 账号")
                        .setMessage("登录页会列出「微信登录 / 手机号 / SSO / QQ / 邮箱」几种方式。\n\n"
                                + "请务必选「手机号 + 验证码」——其他方式（微信、QQ、邮箱、SSO）即使显示登录成功，"
                                + "也常常拿不到账号信息，列表里不会出现新账号。\n\n"
                                + "登录完成后按返回键回到本 App，账号会自动补上（不需要在网页里点任何额外的按钮）。")
                        .setPositiveButton("去登录", new android.content.DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(android.content.DialogInterface d, int w) {
                                // 应用内 WebView 授权：每次先清 cookie，避免把浏览器里的旧（已失效）登录态换回来
                                startActivity(new Intent(MainActivity.this,
                                        WorkBuddyLoginActivity.class));
                            }
                        })
                        .setNegativeButton("取消", null)
                        .show();
            }
        });

        scroll.addView(root);
        return scroll;
    }
    private void renderAccounts() {
        if (accountsBox == null) {
            return;
        }
        accountsBox.removeAllViews();
        JSONArray arr = cfg.wbAccounts();
        if (wbOverview != null) wbOverview.setText(arr.length() + " 个账号");
        String q = searchEdit == null ? "" : searchEdit.getText().toString().trim().toLowerCase();

        // 勾选集合只保留仍然存在的账号，避免导入/删除后残留
        java.util.Set<String> alive = new java.util.HashSet<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null) {
                alive.add(str(o, "uid"));
            }
        }
        selected.retainAll(alive);

        java.util.ArrayList<JSONObject> list = new java.util.ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) {
                continue;
            }
            String uid = str(o, "uid");
            String lb = str(o, "label");
            String name = lb.isEmpty() ? ("账号 " + (i + 1)) : lb;
            if (!q.isEmpty()) {
                String hay = (name + " " + uid + " " + str(o, "email")).toLowerCase();
                if (!hay.contains(q)) {
                    continue;
                }
            }
            list.add(o);
        }

        if (sortByCredit) {
            java.util.Collections.sort(list, new java.util.Comparator<JSONObject>() {
                @Override
                public int compare(JSONObject a, JSONObject b) {
                    double ca = creditOf(str(a, "uid"));
                    double cb = creditOf(str(b, "uid"));
                    return Double.compare(cb, ca);
                }
            });
        }

        int shown = 0;
        for (int i = 0; i < list.size(); i++) {
            JSONObject o = list.get(i);
            String uid = str(o, "uid");
            String lb = str(o, "label");
            String name = lb.isEmpty() ? ("账号 " + (i + 1)) : lb;
            accountsBox.addView(buildAccountCard(uid, name, lb));
            shown++;
        }
        updateSelAllLabel();
        if (shown == 0) {
            TextView t = textView(arr.length() == 0 ? "还没有账号\n点击上方「添加账号」用浏览器登录" : "没有匹配的账号",
                    14, 0xFF98A2B3);
            t.setGravity(android.view.Gravity.CENTER);
            t.setPadding(dp(20), dp(36), dp(20), dp(36));
            t.setBackground(roundedBg(0xFFFFFFFF, 16));
            accountsBox.addView(t);
        }
    }

    /** 排序用：取缓存里的积分，没有就排到最后。 */
    private double creditOf(String uid) {
        String[] st = statCache.get(uid);
        if (st == null || "-1".equals(st[2])) {
            return -1;
        }
        try {
            return Double.parseDouble(st[0]);
        } catch (Exception e) {
            return -1;
        }
    }
    private void updateSelAllLabel() {
        if (selAllBtn == null) {
            return;
        }
        JSONArray arr = cfg.wbAccounts();
        boolean all = arr.length() > 0;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) {
                continue;
            }
            if (!selected.contains(str(o, "uid"))) {
                all = false;
                break;
            }
        }
        selAllBtn.setText(all ? "取消全选" : "全选");
    }

    /** 手动添加账号（对话框，不再占页面）。 */
    private void manualAddDialog() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        int p = dp(18);
        col.setPadding(p, p, p, 0);

        TextView tip = new TextView(this);
        tip.setText("从电脑端 BuddySwitch 的账号里复制 uid 与 refresh token（access token 可留空，会自动刷新）。");
        tip.setTextSize(11);
        tip.setPadding(0, 0, 0, dp(8));
        col.addView(tip);

        final EditText uidE = new EditText(this);
        uidE.setHint("uid（8ef48ca7-…）");
        uidE.setSingleLine(true);
        col.addView(uidE);

        final EditText rtE = new EditText(this);
        rtE.setHint("refresh token");
        rtE.setMinLines(2);
        rtE.setMaxLines(4);
        col.addView(rtE);

        final EditText lbE = new EditText(this);
        lbE.setHint("备注（可空，例如 海关法）");
        lbE.setSingleLine(true);
        col.addView(lbE);

        new android.app.AlertDialog.Builder(this)
                .setTitle("手动添加账号")
                .setView(col)
                .setPositiveButton("保存", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int w) {
                        String uid = uidE.getText().toString().trim();
                        String rt = rtE.getText().toString().trim();
                        String lb = lbE.getText().toString().trim();
                        if (uid.isEmpty() || rt.isEmpty()) {
                            toast("uid 和 refresh token 都要填");
                            return;
                        }
                        JSONArray arr = cfg.wbAccounts();
                        JSONArray out = new JSONArray();
                        for (int i = 0; i < arr.length(); i++) {
                            JSONObject o = arr.optJSONObject(i);
                            if (o != null && !uid.equals(o.optString("uid"))) {
                                out.put(o);
                            }
                        }
                        JSONObject n = new JSONObject();
                        try {
                            n.put("uid", uid);
                            n.put("refreshToken", rt);
                            n.put("label", lb);
                            n.put("region", "cn");
                        } catch (Exception ignored) {
                        }
                        out.put(n);
                        cfg.saveWbAccounts(out);
                        statCache.remove(uid);
                        renderAccounts();
                        loadStats();
                        toast("已添加");
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }
    /** 一张账号卡片：勾选 + 头像 + 名字/UID + 签到状态 + 积分/今日/时间 + 标签行。 */
    private View buildAccountCard(final String uid, String name, final String label) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        android.graphics.drawable.GradientDrawable bg = roundedBg(0xFFFFFFFF, 16);
        bg.setStroke(dp(1), selected.contains(uid) ? 0xFF84ADFF : 0xFFE9EDF3);
        card.setBackground(bg);
        card.setElevation(dp(1));
        card.setPadding(dp(14), dp(14), dp(14), dp(12));

        String[] st = statCache.get(uid);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);

        CheckBox cb = new CheckBox(this);
        cb.setChecked(selected.contains(uid));
        cb.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(android.widget.CompoundButton b, boolean checked) {
                if (checked) {
                    selected.add(uid);
                } else {
                    selected.remove(uid);
                }
                bg.setStroke(dp(1), checked ? 0xFF84ADFF : 0xFFE9EDF3);
                updateSelAllLabel();
            }
        });
        row.addView(cb, new LinearLayout.LayoutParams(dp(36), dp(44)));

        String initial = name.isEmpty() ? "?" : name.substring(0, 1);
        TextView av = textView(initial, 18, 0xFFFFFFFF);
        av.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        av.setGravity(android.view.Gravity.CENTER);
        av.setBackground(roundedBg(avatarColor(uid), 22));
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(dp(44), dp(44));
        alp.rightMargin = dp(12);
        row.addView(av, alp);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView nm = textView(name, 16, 0xFF182230);
        nm.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        nm.setSingleLine(true);
        nm.setEllipsize(android.text.TextUtils.TruncateAt.END);
        col.addView(nm);
        TextView idv = textView("UID  " + uid, 10, 0xFF98A2B3);
        idv.setSingleLine(true);
        idv.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        col.addView(idv);
        row.addView(col, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        String badgeText;
        int badgeFg;
        int badgeBg;
        if (st == null) {
            badgeText = "查询中";
            badgeFg = 0xFF8A8F98;
            badgeBg = 0xFFF2F3F5;
        } else if ("-1".equals(st[2])) {
            badgeText = "查询失败";
            badgeFg = 0xFFB4453C;
            badgeBg = 0xFFFCEDEC;
        } else if ("1".equals(st[2])) {
            badgeText = "今日已签到";
            badgeFg = 0xFF1E9E58;
            badgeBg = 0xFFE8F6EE;
        } else {
            badgeText = "待签到";
            badgeFg = 0xFFB54708;
            badgeBg = 0xFFFFFAEB;
        }
        // 这个账号正在跑：徽章左边转圈
        if (runningAccounts.contains(uid)) {
            android.widget.ProgressBar pb = spinner();
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(dp(16), dp(16));
            plp.rightMargin = dp(6);
            row.addView(pb, plp);
        }
        row.addView(pill(badgeText, badgeFg, badgeBg));
        card.addView(row);

        LinearLayout metrics = new LinearLayout(this);
        metrics.setOrientation(LinearLayout.HORIZONTAL);
        metrics.setGravity(android.view.Gravity.CENTER_VERTICAL);
        metrics.setPadding(dp(12), dp(9), dp(12), dp(9));
        metrics.setBackground(roundedBg(0xFFF7F9FC, 12));
        LinearLayout.LayoutParams metricParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        metricParams.topMargin = dp(10);
        card.addView(metrics, metricParams);
        boolean unavailable = st == null || "-1".equals(st[2]);
        LinearLayout pointsBox = new LinearLayout(this);
        pointsBox.setOrientation(LinearLayout.VERTICAL);
        // 「可用积分」= billing 池里的实时余额（TotalCredits），点一下看账本明细（月初会重置周期额度）
        TextView pointsLabel = textView("可用积分", 11, 0xFF667085);
        pointsBox.addView(pointsLabel);
        TextView points = textView(unavailable ? "—" : st[0], 20, 0xFF175CD3);
        points.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        points.setPadding(0, dp(4), 0, 0);
        pointsBox.addView(points);
        View.OnClickListener creditClick = new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showCreditInfo(uid, label);
            }
        };
        pointsLabel.setOnClickListener(creditClick);
        points.setOnClickListener(creditClick);
        metrics.addView(pointsBox, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout todayBox = new LinearLayout(this);
        todayBox.setOrientation(LinearLayout.VERTICAL);
        todayBox.setGravity(android.view.Gravity.END);
        // 签到活动的当日积分，和上方「可用积分」不是一个账本，名字必须区分开
        todayBox.addView(textView("今日签到", 11, 0xFF667085));
        TextView today = textView(unavailable ? "—" : "+" + st[1], 16, 0xFF067647);
        today.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        today.setGravity(android.view.Gravity.END);
        today.setPadding(0, dp(6), 0, 0);
        todayBox.addView(today);
        metrics.addView(todayBox);
        // 两行小字合成一行，卡片更扁（更新 14:22 · 累计 1800 分 · 连登 18 天）
        String meta;
        if (st == null) {
            meta = "正在获取最新状态";
        } else if (st.length > 5) {
            meta = st[3] + " · 累计 " + st[5] + " 分 · 连登 " + st[4] + " 天";
        } else {
            meta = st[3];
        }
        TextView update = textView(meta, 11, 0xFF98A2B3);
        update.setSingleLine(true);
        update.setEllipsize(android.text.TextUtils.TruncateAt.END);
        update.setPadding(dp(2), dp(8), 0, 0);
        card.addView(update);

        // 两个任务的小标签并排：签到 / ✈ 旅行（和参考图里那排任务角标一样）
        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chips.setPadding(0, dp(8), 0, dp(2));

        boolean signed = st != null && "1".equals(st[2]);
        chips.addView(pill(signed ? "✓签到" : "签到",
                signed ? 0xFF1E9E58 : 0xFF8A8F98,
                signed ? 0xFFE8F6EE : 0xFFF2F3F5));

        String[] tv = travelCache.get(uid);
        boolean travelOn = tv != null && ("traveling".equals(tv[0]) || "arrived".equals(tv[0]));
        String tLabel = (tv == null) ? "🛫旅行" : ("🛫" + tv[1]);
        TextView travelPill = pill(tLabel,
                travelOn ? 0xFF1E9E58 : 0xFF8A8F98,
                travelOn ? 0xFFE8F6EE : 0xFFF2F3F5);
        travelPill.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showTravelInfo(uid, label);
            }
        });
        travelPill.setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                showTravelInfo(uid, label);
                return true;
            }
        });
        chips.addView(travelPill);

        // 活跃火焰：紧贴飞机右边。灰色 → 越活跃越红，从底部往上填；长按看明细。
        // 火焰以「一个月」为满：本月活跃天数 ÷ 当月天数，月初开始慢慢往上填
        int[] act = actCache.get(uid);
        int daysInMonth = java.util.Calendar.getInstance()
                .getActualMaximum(java.util.Calendar.DAY_OF_MONTH);
        float prog = (act == null) ? 0f : Math.min(1f, act[1] / (float) daysInMonth);
        FlameView flame = new FlameView(this);
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(dp(20), dp(22));
        flp.leftMargin = dp(8);
        flame.setLayoutParams(flp);
        flame.setProgress(prog);
        flame.setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                showActivityInfo(uid, label);
                return true;
            }
        });
        flame.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showActivityInfo(uid, label);
            }
        });
        chips.addView(flame);



        // 火焰右边：盲盒能量 / 抽奖次数。点一下或长按都弹明细（长按为主，点也兼容）
        int[] gc = growthCache.get(uid);
        boolean boxReady = gc != null && gc[1] > 0 && gc[0] >= gc[1];
        // 一行放五个角标，字数越少越好认：🎁 能量/单价、🎰 次数，明细靠点按/长按
        String boxLabel = (gc == null) ? "🎁—" : ("🎁" + gc[0] + "/" + gc[1]);
        TextView boxPill = pill(boxLabel,
                boxReady ? 0xFF1E9E58 : 0xFF8A8F98,
                boxReady ? 0xFFE8F6EE : 0xFFF2F3F5);
        boxPill.setSingleLine(true);
        boxPill.setPadding(dp(8), dp(5), dp(8), dp(5));
        LinearLayout.LayoutParams boxLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        boxLp.leftMargin = dp(6);
        boxPill.setLayoutParams(boxLp);
        boxPill.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showGrowthInfo(uid, label);
            }
        });
        boxPill.setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                showGrowthInfo(uid, label);
                return true;
            }
        });
        chips.addView(boxPill);

        boolean lotReady = gc != null && gc[2] > 0;
        String lotLabel = (gc == null) ? "🎰—" : ("🎰" + gc[2]);
        TextView lotPill = pill(lotLabel,
                lotReady ? 0xFF1E9E58 : 0xFF8A8F98,
                lotReady ? 0xFFE8F6EE : 0xFFF2F3F5);
        lotPill.setSingleLine(true);
        lotPill.setPadding(dp(8), dp(5), dp(8), dp(5));
        LinearLayout.LayoutParams lotLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lotLp.leftMargin = dp(6);
        lotPill.setLayoutParams(lotLp);
        lotPill.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showGrowthInfo(uid, label);
            }
        });
        lotPill.setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                showGrowthInfo(uid, label);
                return true;
            }
        });
        chips.addView(lotPill);

        // 活跃上报条数：整轮最慢的一步就是它（每条之间隔 800ms），点这里直接改
        TextView cntPill = pill("📊" + cfg.reportCount() + "条",
                0xFF8A8F98, 0xFFF2F3F5);
        cntPill.setSingleLine(true);
        cntPill.setPadding(dp(8), dp(5), dp(8), dp(5));
        LinearLayout.LayoutParams cntLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cntLp.leftMargin = dp(6);
        cntPill.setLayoutParams(cntLp);
        cntPill.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pickReportCount();
            }
        });
        cntPill.setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                pickReportCount();
                return true;
            }
        });
        chips.addView(cntPill);

        card.addView(chips);




        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        clp.bottomMargin = dp(12);
        card.setLayoutParams(clp);
        return card;
    }

    private com.fz.autotask.modules.workbuddy.WorkBuddyAccount findAccount(String uid) {
        org.json.JSONArray arr = cfg.wbAccounts();
        for (int i = 0; i < arr.length(); i++) {
            org.json.JSONObject o = arr.optJSONObject(i);
            if (o != null && uid.equals(str(o, "uid"))) {
                return com.fz.autotask.modules.workbuddy.WorkBuddyAccount.from(o);
            }
        }
        return null;
    }

    /** 一键签到：对当前所有账号立刻执行一次签到 */
    /** 单账号「签到 + 旅行 + 活跃」的结果，给一键签到并发收口用。 */
    private static final class AcctRun {
        String line = "";
        int okSign, okTravel, okActive;
        long nextAt;
    }

    /** 跑一个账号的三件事，返回一行明细。每个线程一个账号，别共享可变状态。 */
    private AcctRun runAccountOnce(com.fz.autotask.modules.workbuddy.WorkBuddyAccount a) {
        AcctRun out = new AcctRun();
        String nm = (a.label == null || a.label.isEmpty()) ? a.uid : a.label;
        long ta = System.currentTimeMillis();

        // 1) 签到
        String signRes;
        try {
            if (com.fz.autotask.modules.workbuddy.WorkBuddyClient.needRefresh(a)) {
                com.fz.autotask.modules.workbuddy.WorkBuddyClient.refresh(a);
            }
            signRes = com.fz.autotask.modules.workbuddy.WorkBuddyClient.checkin(a);
            out.okSign = 1;
        } catch (com.fz.autotask.modules.workbuddy.WorkBuddyClient.Unauthorized ue) {
            signRes = "登录过期，请重新添加账号";
        } catch (Exception e) {
            signRes = "失败：" + (e.getMessage() == null
                    ? e.getClass().getSimpleName() : e.getMessage());
        }

        // 2) 旅行：到点领奖 / 未派出就出发
        long tb = System.currentTimeMillis();
        com.fz.autotask.modules.workbuddy.TravelModule.R tr =
                com.fz.autotask.modules.workbuddy.TravelModule.runOne(a);
        String travelRes;
        if (!tr.err.isEmpty()) {
            travelRes = "失败：" + tr.err;
        } else if (tr.claimed > 0) {
            travelRes = "领到 +" + tr.claimed + (tr.departed ? "，已再派出" : "");
            out.okTravel = 1;
        } else if (tr.departed) {
            travelRes = "已派出";
            out.okTravel = 1;
        } else if (tr.waiting) {
            travelRes = "旅行中（" + com.fz.autotask.modules.workbuddy.WorkBuddyTravel
                    .fmtArrive(tr.arriveAt) + " 到）";
            out.okTravel = 1;
        } else {
            travelRes = "今日已派完";
            out.okTravel = 1;
        }
        out.nextAt = tr.nextAt;

        // 3) 活跃：连发上报，点亮活跃地图
        long tc = System.currentTimeMillis();
        com.fz.autotask.modules.workbuddy.ActivityModule.R ar =
                com.fz.autotask.modules.workbuddy.ActivityModule.runOne(a, cfg.reportCount());
        long td = System.currentTimeMillis();
        dbg("perf " + nm + " 签到=" + (tb - ta) + "ms 旅行=" + (tc - tb)
                + "ms 活跃=" + (td - tc) + "ms");
        String actRes;
        if (!ar.err.isEmpty()) {
            actRes = "失败：" + ar.err;
        } else {
            actRes = "上报 " + ar.sent + " 条";
            if (ar.streak > 0) {
                actRes += "，连登 " + ar.streak + " 天";
            }
            out.okActive = 1;
        }

        out.line = nm + " → 签到 " + signRes + " · 旅行 " + travelRes + " · 活跃 " + actRes;
        return out;
    }

    private void signAllNow() {
        final java.util.ArrayList<com.fz.autotask.modules.workbuddy.WorkBuddyAccount> list =
                new java.util.ArrayList<>();
        org.json.JSONArray arr = cfg.wbAccounts();
        for (int i = 0; i < arr.length(); i++) {
            org.json.JSONObject o = arr.optJSONObject(i);
            if (o != null) {
                list.add(com.fz.autotask.modules.workbuddy.WorkBuddyAccount.from(o));
            }
        }
        if (list.isEmpty()) {
            toast("还没有账号，先点「添加账号」");
            return;
        }
        // 只签被勾选的账号；没勾就提示，不再全签
        java.util.ArrayList<com.fz.autotask.modules.workbuddy.WorkBuddyAccount> picked =
                new java.util.ArrayList<>();
        for (com.fz.autotask.modules.workbuddy.WorkBuddyAccount a : list) {
            if (selected.contains(a.uid)) {
                picked.add(a);
            }
        }
        if (picked.isEmpty()) {
            toast("先在卡片左侧勾选要签到的账号（或者点「全选」）");
            return;
        }
        list.clear();
        list.addAll(picked);
        toast("正在跑选中的 " + list.size() + " 个账号（签到 + 旅行 + 活跃）…");
        // 先给每张账号卡挂上转圈
        runningAccounts.clear();
        for (com.fz.autotask.modules.workbuddy.WorkBuddyAccount a : list) {
            runningAccounts.add(a.uid);
        }
        renderAccounts();
        new Thread(new Runnable() {
            @Override
            public void run() {
                final StringBuilder detail = new StringBuilder();
                long nextTravelAt = 0;
                final long t0 = System.currentTimeMillis();
                // 账号之间互不影响，并发跑：墙钟从「账号数 × 单账号耗时」变成「最慢那个账号」
                final java.util.Map<String, AcctRun> done =
                        new java.util.concurrent.ConcurrentHashMap<>();
                final java.util.Map<String, org.json.JSONObject> fresh =
                        new java.util.concurrent.ConcurrentHashMap<>();
                java.util.concurrent.ExecutorService pool =
                        java.util.concurrent.Executors.newFixedThreadPool(Math.min(3, list.size()));
                java.util.List<java.util.concurrent.Future<?>> futures = new java.util.ArrayList<>();
                for (final com.fz.autotask.modules.workbuddy.WorkBuddyAccount a : list) {
                    futures.add(pool.submit(new Runnable() {
                        @Override
                        public void run() {
                            AcctRun r;
                            try {
                                r = runAccountOnce(a);
                            } catch (Throwable t) {
                                r = new AcctRun();
                                r.line = (a.label == null || a.label.isEmpty() ? a.uid : a.label)
                                        + " → 失败：" + (t.getMessage() == null
                                        ? t.getClass().getSimpleName() : t.getMessage());
                            }
                            done.put(a.uid, r);
                            fresh.put(a.uid, a.toJson());
                        }
                    }));
                }
                for (java.util.concurrent.Future<?> f : futures) {
                    try {
                        f.get();
                    } catch (Exception ignored) {
                    }
                }
                pool.shutdown();

                int signed = 0, traveled = 0, active = 0;
                for (com.fz.autotask.modules.workbuddy.WorkBuddyAccount a : list) {
                    AcctRun r = done.get(a.uid);
                    if (r == null) {
                        continue;
                    }
                    detail.append(r.line).append('\n');
                    signed += r.okSign;
                    traveled += r.okTravel;
                    active += r.okActive;
                    if (r.nextAt > 0 && (nextTravelAt == 0 || r.nextAt < nextTravelAt)) {
                        nextTravelAt = r.nextAt;
                    }
                }
                // 单次合并：读一遍当前账号，按 uid 覆盖，顺手去掉历史遗留的重复条目
                dbg("perf 总耗时=" + (System.currentTimeMillis() - t0) + "ms 账号数=" + list.size());
                org.json.JSONArray cur = cfg.wbAccounts();
                org.json.JSONArray out = new org.json.JSONArray();
                java.util.Set<String> seen = new java.util.HashSet<>();
                for (int i = 0; i < cur.length(); i++) {
                    org.json.JSONObject o = cur.optJSONObject(i);
                    if (o == null) {
                        continue;
                    }
                    String uid = str(o, "uid");
                    if (uid.isEmpty() || !seen.add(uid)) {
                        continue;
                    }
                    out.put(fresh.containsKey(uid) ? fresh.get(uid) : o);
                }
                for (java.util.Map.Entry<String, org.json.JSONObject> e : fresh.entrySet()) {
                    if (!seen.contains(e.getKey())) {
                        out.put(e.getValue());
                    }
                }
                cfg.saveWbAccounts(out);
                if (nextTravelAt > 0) {
                    cfg.setTravelNextAt(nextTravelAt);
                }
                dbg("signAllNow\n" + detail);

                final String brief = "完成：签到 " + signed + "/" + list.size()
                        + " · 旅行 " + traveled + "/" + list.size()
                        + " · 活跃 " + active + "/" + list.size();
                final String lines = detail.toString();
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        runningAccounts.clear();
                        toast(brief);
                        new android.app.AlertDialog.Builder(MainActivity.this)
                                .setTitle("本次结果")
                                .setMessage(lines)
                                .setPositiveButton("知道了", null)
                                .show();
                        // 跑完必须强制刷新：loadStats() 默认命中缓存会直接跳过
                        loadStats(true);
                    }
                });
            }
        }).start();
    }

    /** 点击旅行角标：查一次实时状态并显示 */
    private void showTravelInfo(final String uid, String label) {
        final com.fz.autotask.modules.workbuddy.WorkBuddyAccount a = findAccount(uid);
        if (a == null) {
            toast("账号已不在列表里");
            return;
        }
        final TextView body = new TextView(this);
        body.setTextSize(13);
        body.setPadding(dp(18), dp(14), dp(18), dp(4));
        body.setText("查询中…");
        final android.app.AlertDialog dlg = new android.app.AlertDialog.Builder(this)
                .setTitle("🛫 旅行 · " + ((label == null || label.isEmpty()) ? uid : label))
                .setView(body)
                .setPositiveButton("关闭", null)
                .setNegativeButton("刷新", null)
                .create();
        dlg.show();
        dlg.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).setOnClickListener(
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        body.setText("查询中…");
                        fetchTravelInto(body, uid, a);
                    }
                });
        fetchTravelInto(body, uid, a);
    }

    /** 首页 🛫：所有账号的旅行状态汇总（点 / 长按都走这里，不再冒泡成「跑一遍」）。 */
    private void showTravelTotal() {
        final TextView body = new TextView(this);
        body.setTextSize(13);
        body.setPadding(dp(18), dp(14), dp(18), dp(4));
        body.setText(travelSummary());
        final android.app.AlertDialog dlg = new android.app.AlertDialog.Builder(this)
                .setTitle("🛫 旅行（全部账号）")
                .setView(body)
                .setPositiveButton("关闭", null)
                .setNegativeButton("刷新", null)
                .create();
        dlg.show();
        dlg.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).setOnClickListener(
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        body.setText("查询中…");
                        refreshTravelTotal(body);
                    }
                });
    }

    /** 用缓存拼一份旅行汇总。 */
    private String travelSummary() {
        org.json.JSONArray arr = cfg.wbAccounts();
        if (arr.length() == 0) {
            return "还没有账号";
        }
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < arr.length(); i++) {
            org.json.JSONObject o = arr.optJSONObject(i);
            if (o == null) {
                continue;
            }
            String lb = str(o, "label");
            String[] tv = travelCache.get(str(o, "uid"));
            b.append("· ").append(lb.isEmpty() ? "账号 " + (i + 1) : lb).append("：");
            if (tv == null) {
                b.append("查询中 / 未读\n");
            } else if ("traveling".equals(tv[0])) {
                b.append("旅行中\n");
            } else if ("arrived".equals(tv[0])) {
                b.append("已到达，待领奖\n");
            } else if ("error".equals(tv[0])) {
                b.append("读取失败\n");
            } else {
                b.append("未派出\n");
            }
        }
        b.append("\n到点会自动回访：领奖并接着派下一趟。");
        return b.toString();
    }

    /** 实时拉一遍每个账号的旅行状态（弹窗里的「刷新」）。 */
    private void refreshTravelTotal(final TextView body) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                StringBuilder b = new StringBuilder();
                org.json.JSONArray arr = cfg.wbAccounts();
                for (int i = 0; i < arr.length(); i++) {
                    org.json.JSONObject o = arr.optJSONObject(i);
                    if (o == null) {
                        continue;
                    }
                    com.fz.autotask.modules.workbuddy.WorkBuddyAccount a =
                            com.fz.autotask.modules.workbuddy.WorkBuddyAccount.from(o);
                    String lb = a.label == null || a.label.isEmpty() ? "账号 " + (i + 1) : a.label;
                    b.append("· ").append(lb).append("：");
                    try {
                        com.fz.autotask.modules.workbuddy.WorkBuddyTravel.State s =
                                com.fz.autotask.modules.workbuddy.WorkBuddyTravel.status(a);
                        String label;
                        if (com.fz.autotask.modules.workbuddy.WorkBuddyTravel.ARRIVED.equals(s.state)) {
                            label = "已到达，待领奖";
                        } else if (com.fz.autotask.modules.workbuddy.WorkBuddyTravel.TRAVELING.equals(s.state)) {
                            b.append("旅行中");
                            if (!s.locationName.isEmpty()) {
                                b.append(" · ").append(s.locationName);
                            }
                            if (s.arriveAt > 0) {
                                b.append(" · ").append(com.fz.autotask.modules.workbuddy.WorkBuddyTravel
                                        .fmtArrive(s.arriveAt)).append(" 到");
                            }
                            b.append("\n");
                            travelCache.put(a.uid, new String[]{s.state, "旅行中"});
                            continue;
                        } else {
                            label = s.dailyLimitReached ? "今日已派完" : "未派出";
                        }
                        b.append(label).append("\n");
                        travelCache.put(a.uid, new String[]{s.state, label});
                    } catch (Exception e) {
                        b.append("读取失败：").append(e.getMessage() == null
                                ? e.getClass().getSimpleName() : e.getMessage()).append("\n");
                        travelCache.put(a.uid, new String[]{"error", "未知"});
                    }
                }
                b.append("\n到点会自动回访：领奖并接着派下一趟。");
                final String out = b.toString();
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        body.setText(out);
                    }
                });
            }
        }).start();
    }

    /** 首页火焰：所有账号合计的活跃明细。 */
    private void showActivityTotal() {
        int days = activityDays();
        int full = activityFullDays();
        int n = 0;
        StringBuilder b = new StringBuilder();
        b.append("本月活跃合计：").append(days).append(" / ").append(full).append(" 天\n\n");
        org.json.JSONArray arr = cfg.wbAccounts();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) {
                continue;
            }
            n++;
            String uid = str(o, "uid");
            String lb = str(o, "label");
            int[] act = actCache.get(uid);
            b.append("· ").append(lb.isEmpty() ? "账号 " + n : lb).append("：");
            if (act == null) {
                b.append("查询中 / 未读\n");
            } else {
                b.append("本月 ").append(act[1]).append(" 天\n");
            }
        }
        b.append("\n火焰 = 各账号本月活跃天数相加 ÷（账号数 × 当月天数）。");
        new android.app.AlertDialog.Builder(this)
                .setTitle("🔥 活跃（合计）")
                .setMessage(b.toString())
                .setPositiveButton("关闭", null)
                .show();
    }

    /** 点 / 长按火焰：查一次活跃明细。 */
    private void showActivityInfo(final String uid, String label) {
        final com.fz.autotask.modules.workbuddy.WorkBuddyAccount a = findAccount(uid);
        if (a == null) {
            toast("账号已不在列表里");
            return;
        }
        final TextView body = new TextView(this);
        body.setTextSize(13);
        body.setPadding(dp(18), dp(14), dp(18), dp(4));
        body.setText("查询中…");
        final android.app.AlertDialog dlg = new android.app.AlertDialog.Builder(this)
                .setTitle("🔥 活跃 · " + ((label == null || label.isEmpty()) ? uid : label))
                .setView(body)
                .setPositiveButton("关闭", null)
                .setNegativeButton("刷新", null)
                .create();
        dlg.show();
        dlg.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).setOnClickListener(
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        body.setText("查询中…");
                        fetchActivityInto(body, uid, a);
                    }
                });
        fetchActivityInto(body, uid, a);
    }

    /** 火焰明细的取数与渲染。 */
    private void fetchActivityInto(final TextView body, final String uid,
                                   final com.fz.autotask.modules.workbuddy.WorkBuddyAccount a) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                String txt;
                int todayScore = 0;
                int monthDays = 0;
                try {
                    com.fz.autotask.modules.workbuddy.ActivityModule.Act d =
                            com.fz.autotask.modules.workbuddy.ActivityModule.detail(a);
                    todayScore = d.todayScore;
                    monthDays = d.monthDays;
                    StringBuilder b = new StringBuilder();
                    if (!d.ok) {
                        b.append("⚠ 拿不到活跃数据（网络或登录态问题）\n\n");
                    }
                    b.append("本月活跃：").append(d.monthDays).append(" / ")
                            .append(java.util.Calendar.getInstance()
                                    .getActualMaximum(java.util.Calendar.DAY_OF_MONTH)).append(" 天\n");
                    b.append("连续活跃：").append(d.streak).append(" 天（昨天没活跃就会断）\n");
                    b.append("补签卡：").append(d.makeupCards).append(" 张\n");
                    if (!d.tiers.isEmpty()) {
                        b.append("兑换档位：");
                        for (int i = 0; i < d.tiers.size(); i++) {
                            com.fz.autotask.modules.workbuddy.WorkBuddyGrowth.Tier t = d.tiers.get(i);
                            if (i > 0) {
                                b.append("，");
                            }
                            b.append(t.tier).append(' ').append(tierWord(t.status));
                        }
                        b.append("\n（档位到点会自动兑换，兑换发的抽奖次数下一轮自动抽）\n");
                    }
                    b.append("\n");
                    b.append("火焰 = 本月活跃天数 ÷ 当月天数，从月中开始慢慢往上填，满一个月全红。\n");
                    b.append("活跃地图随签到点亮：签到当天即计入活跃。");
                    txt = b.toString();
                } catch (Throwable e) {
                    txt = "查询失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                }
                final String out = txt;
                final int fs = todayScore;
                final int fm = monthDays;
                actCache.put(uid, new int[]{fs, fm});
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        body.setText(out);
                        renderAccounts();
                    }
                });
            }
        }).start();
    }

    /** 点「可用积分」：看这 500 分到底在哪本账上（套餐周期额度 vs 签到活动累计）。 */
    private void showCreditInfo(final String uid, String label) {
        final com.fz.autotask.modules.workbuddy.WorkBuddyAccount a = findAccount(uid);
        if (a == null) {
            toast("账号已不在列表里");
            return;
        }
        final TextView body = new TextView(this);
        body.setTextSize(13);
        body.setPadding(dp(18), dp(14), dp(18), dp(4));
        body.setText("查询中…");
        final android.app.AlertDialog dlg = new android.app.AlertDialog.Builder(this)
                .setTitle("💳 可用积分 · " + ((label == null || label.isEmpty()) ? uid : label))
                .setView(body)
                .setPositiveButton("关闭", null)
                .setNegativeButton("刷新", null)
                .create();
        dlg.show();
        dlg.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).setOnClickListener(
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        body.setText("查询中…");
                        fetchCreditInto(body, uid, a);
                    }
                });
        fetchCreditInto(body, uid, a);
    }

    /** 积分账本的取数与渲染：resource-summary 的 Packages / CreditGroups 逐项列出来。 */
    private void fetchCreditInto(final TextView body, final String uid,
                                 final com.fz.autotask.modules.workbuddy.WorkBuddyAccount a) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                String txt;
                try {
                    org.json.JSONObject d = com.fz.autotask.modules.workbuddy.WorkBuddyClient
                            .resourceSummary(a);
                    StringBuilder b = new StringBuilder();
                    b.append("可用余额：").append(d.optString("TotalCredits", "—")).append(" 分\n");
                    String pkgName = d.optString("SubscriptionPackageName", "");
                    if (!pkgName.isEmpty()) {
                        b.append("当前套餐：").append(pkgName).append("\n");
                    }
                    b.append("\n按分组（周期总量 / 已用 / 剩余）：\n");
                    org.json.JSONArray gs = d.optJSONArray("CreditGroups");
                    for (int i = 0; gs != null && i < gs.length(); i++) {
                        org.json.JSONObject o = gs.optJSONObject(i);
                        if (o == null) {
                            continue;
                        }
                        b.append("  ").append(o.optString("Name", o.optString("Kind", "?")))
                                .append("：").append(o.optString("CycleTotalCapacity", "0"))
                                .append(" / ").append(o.optString("CycleUsedCapacity", "0"))
                                .append(" / ").append(o.optString("CycleRemainCapacity", "0"))
                                .append("\n");
                    }
                    b.append("\n按资源包：\n");
                    org.json.JSONArray ps = d.optJSONArray("Packages");
                    for (int i = 0; ps != null && i < ps.length(); i++) {
                        org.json.JSONObject o = ps.optJSONObject(i);
                        if (o == null || o.optDouble("CycleTotalCapacity", 0) <= 0) {
                            continue;
                        }
                        b.append("  ").append(o.optString("PackageCode", ""))
                                .append("：").append(o.optString("CycleTotalCapacity", "0"))
                                .append(" / ").append(o.optString("CycleRemainCapacity", "0")).append(" 剩余")
                                .append("\n");
                    }
                    b.append("\n注意：这里的「周期额度」是按套餐周期（每月）重置的，月初那笔赠送就记在这本账上；");
                    b.append("签到给的是「Buddy加油站」活动积分（卡片上「今日签到 / 签到活动累计」），两本账不通用。");
                    txt = b.toString();
                } catch (Throwable e) {
                    txt = "查询失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                }
                final String out = txt;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        body.setText(out);
                    }
                });
            }
        }).start();
    }

    /** 点 / 长按火焰右边的盲盒、抽奖角标：查一次能量、次数和兑换档位。 */
    private void showGrowthInfo(final String uid, String label) {
        final com.fz.autotask.modules.workbuddy.WorkBuddyAccount a = findAccount(uid);
        if (a == null) {
            toast("账号已不在列表里");
            return;
        }
        final TextView body = new TextView(this);
        body.setTextSize(13);
        body.setPadding(dp(18), dp(14), dp(18), dp(4));
        body.setText("查询中…");
        final android.app.AlertDialog dlg = new android.app.AlertDialog.Builder(this)
                .setTitle("🎁 盲盒 / 🎰 抽奖 · " + ((label == null || label.isEmpty()) ? uid : label))
                .setView(body)
                .setPositiveButton("关闭", null)
                .setNegativeButton("刷新", null)
                .create();
        dlg.show();
        dlg.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).setOnClickListener(
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        body.setText("查询中…");
                        fetchGrowthInto(body, uid, a);
                    }
                });
        fetchGrowthInto(body, uid, a);
    }

    /** 盲盒 / 抽奖 / 兑换档位的取数与渲染。 */
    private void fetchGrowthInto(final TextView body, final String uid,
                                 final com.fz.autotask.modules.workbuddy.WorkBuddyAccount a) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                String txt;
                int energy = -1;
                int cost = -1;
                int chances = -1;
                try {
                    com.fz.autotask.modules.workbuddy.WorkBuddyGrowth.Quota q =
                            com.fz.autotask.modules.workbuddy.WorkBuddyGrowth.quota(a);
                    energy = q.balance;
                    cost = q.costPerOpen;
                    chances = com.fz.autotask.modules.workbuddy.WorkBuddyGrowth.chances(a);
                    com.fz.autotask.modules.workbuddy.WorkBuddyGrowth.Streak st =
                            com.fz.autotask.modules.workbuddy.WorkBuddyGrowth.streak(a);

                    StringBuilder b = new StringBuilder();
                    b.append("能量：").append(energy).append("（开一次 ")
                            .append(cost).append("，最多 ")
                            .append(Math.min(q.maxOpenCount, cost > 0 ? energy / cost : 0))
                            .append(" 个）\n");
                    b.append("抽奖次数：").append(chances).append("\n");
                    b.append("连登：").append(st.days).append(" 天，补登卡 ")
                            .append(st.makeupCardBalance).append(" 张\n\n");
                    b.append("兑换档位（连登天数到点自动换，归「活跃」跑）：\n");
                    for (com.fz.autotask.modules.workbuddy.WorkBuddyGrowth.Tier t : st.tiers) {
                        b.append("  ").append(t.tier).append("（").append(t.days).append(" 天）：+")
                                .append(t.credit).append(" 积分 +").append(t.energy).append(" 能量 +")
                                .append(t.cards).append(" 补登卡 +").append(t.chances).append(" 抽奖 · ")
                                .append(tierWord(t.status)).append("\n");
                    }
                    if (st.tiers.isEmpty()) {
                        b.append("  （读不到档位）\n");
                    }
                    if (!st.makeupDates.isEmpty()) {
                        b.append("\n可补登：").append(st.makeupDates).append("\n");
                    }
                    b.append("\n自动规则：能量 ≥ ").append(cost > 0 ? cost : 10)
                            .append(" 就自动开盒（单轮最多 5 个）；有抽奖次数就自动抽（单轮最多 10 次）；")
                            .append("档位变成 available 就自动兑换。全部在 " )
                            .append(com.fz.autotask.core.AlarmScheduler.display(cfg.times()))
                            .append(" 那几轮里跑。");
                    txt = b.toString();
                } catch (Throwable e) {
                    txt = "查询失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                }
                if (energy >= 0) {
                    growthCache.put(uid, new int[]{energy, cost, chances});
                }
                final String out = txt;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        body.setText(out);
                        renderAccounts();
                    }
                });
            }
        }).start();
    }

    /** 档位状态翻成人话。 */
    private static String tierWord(String status) {
        if ("available".equals(status)) {
            return "可兑换";
        }
        if ("claimed".equals(status)) {
            return "已兑换";
        }
        return "天数不够";
    }

    private void fetchTravelInto(final TextView body, final String uid,
                                 final com.fz.autotask.modules.workbuddy.WorkBuddyAccount a) {        new Thread(new Runnable() {
            @Override
            public void run() {
                String txt;
                try {
                    com.fz.autotask.modules.workbuddy.WorkBuddyTravel.State s =
                            com.fz.autotask.modules.workbuddy.WorkBuddyTravel.status(a);
                    StringBuilder b = new StringBuilder();
                    if (com.fz.autotask.modules.workbuddy.WorkBuddyTravel.ARRIVED.equals(s.state)) {
                        b.append("状态：已到达，等待领奖\n");
                    } else if (com.fz.autotask.modules.workbuddy.WorkBuddyTravel.TRAVELING.equals(s.state)) {
                        b.append("状态：旅行中\n");
                    } else {
                        b.append("状态：未派出\n");
                    }
                    if (s.locationName != null && !s.locationName.isEmpty()) {
                        b.append("地点：").append(s.locationName).append("\n");
                    }
                    if (s.departAt > 0) {
                        b.append("出发：").append(com.fz.autotask.modules.workbuddy.WorkBuddyTravel.fmtArrive(s.departAt)).append("\n");
                    }
                    if (s.arriveAt > 0) {
                        b.append("到达：").append(com.fz.autotask.modules.workbuddy.WorkBuddyTravel.fmtArrive(s.arriveAt)).append("\n");
                    }
                    if (s.rewardCredit > 0) {
                        b.append("奖励：").append(s.rewardCredit).append(" 积分\n");
                    }
                    b.append("今日已派：").append(s.dailyLimitReached ? "是" : "否").append("\n");
                    b.append(cfg.autoOn()
                            ? ("\n每次 " + AlarmScheduler.display(cfg.times()) + " 自动跑：已到达会领奖，未派出会挑时长最长的地点出发。")
                            : "\n自动任务已关闭：点「一键签到」时才会领奖/出发。");
                    b.append("\n旅行到点还会自动回访：领奖并立刻再派出。");
                    txt = b.toString();
                } catch (Exception e) {
                    txt = "查询失败：" + e.getMessage();
                }
                final String out = txt;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        body.setText(out);
                    }
                });
            }
        }).start();
    }
    /** 卡右上角的签到点文案："⏰ 全部" / "⏰ 09:00 · 21:00"；今天签过变成 "✓ …"。 */
    private String slotLabel(String[] slots, boolean done) {
        StringBuilder sb = new StringBuilder(done ? "✓ " : "⏰ ");
        if (slots == null || slots.length == 0) {
            sb.append("全部");
        } else {
            for (int i = 0; i < slots.length; i++) {
                if (i > 0) {
                    sb.append("·");
                }
                sb.append(shortHour(slots[i]));
            }
        }
        return sb.toString();
    }

    /** "09:00" → "9"，"21:00" → "21"，"01:40" → "1:40"，省地方。 */
    private static String shortHour(String hhmm) {
        String s = hhmm == null ? "" : hhmm.trim();
        int c = s.indexOf(':');
        if (c <= 0) {
            return s;
        }
        try {
            int h = Integer.parseInt(s.substring(0, c));
            String m = s.substring(c + 1);
            return "00".equals(m) ? String.valueOf(h) : (h + ":" + m);
        } catch (Exception e) {
            return s;
        }
    }

    /** 选这个模块的签到点：勾选要跑的时段，全勾=全部时段。 */
    private void pickModuleSlots(final String id, String name) {
        final java.util.List<String> times = cfg.times();
        if (times.isEmpty()) {
            toast("先在右上角设置运行时间");
            return;
        }
        String[] cur = cfg.moduleSlots(id);
        final boolean[] checked = new boolean[times.size()];
        for (int i = 0; i < times.size(); i++) {
            checked[i] = cur == null || java.util.Arrays.asList(cur).contains(times.get(i));
        }
        new android.app.AlertDialog.Builder(this)
                .setTitle(name + " · 签到点")
                .setMultiChoiceItems(times.toArray(new String[0]), checked,
                        new android.content.DialogInterface.OnMultiChoiceClickListener() {
                            @Override
                            public void onClick(android.content.DialogInterface d, int which, boolean isChecked) {
                                checked[which] = isChecked;
                            }
                        })
                .setPositiveButton("保存", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int which) {
                        java.util.List<String> picked = new java.util.ArrayList<String>();
                        for (int i = 0; i < times.size(); i++) {
                            if (checked[i]) {
                                picked.add(times.get(i));
                            }
                        }
                        if (picked.isEmpty()) {
                            toast("至少勾一个时段");
                            return;
                        }
                        cfg.setModuleSlots(id, picked, times);
                        toast(picked.size() == times.size()
                                ? "已设为每个时段都跑"
                                : "只在 " + android.text.TextUtils.join("、", picked) + " 跑");
                        showHome();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 首页的模块卡片：外观与账号卡片一致（标题/副标题/状态角标/进入） */
    private View buildModuleCard(final Module m) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        android.graphics.drawable.GradientDrawable bg = roundedBg(0xFFFFFFFF, 16);
        bg.setStroke(dp(1), modSelected.contains(m.id()) ? 0xFF84ADFF : 0xFFE9EDF3);
        card.setBackground(bg);
        card.setElevation(dp(1));
        card.setPadding(dp(14), dp(14), dp(14), dp(12));

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(android.view.Gravity.CENTER_VERTICAL);
        CheckBox moduleCheck = new CheckBox(this);
        moduleCheck.setChecked(modSelected.contains(m.id()));
        moduleCheck.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(android.widget.CompoundButton b, boolean checked) {
                if (checked) modSelected.add(m.id()); else modSelected.remove(m.id());
                bg.setStroke(dp(1), checked ? 0xFF84ADFF : 0xFFE9EDF3);
                if (homeSelAll != null) {
                    java.util.List<String> vis = visibleModuleIds();
                    homeSelAll.setText(!vis.isEmpty() && modSelected.containsAll(vis) ? "取消全选" : "全选");
                }
            }
        });
        titleRow.addView(moduleCheck, new LinearLayout.LayoutParams(dp(36), dp(44)));
        TextView icon = textView("doubao".equals(m.id()) ? "豆" : "W", 17, 0xFFFFFFFF);
        icon.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        icon.setGravity(android.view.Gravity.CENTER);
        icon.setBackground(roundedBg("doubao".equals(m.id()) ? 0xFF3977F6 : 0xFF12A36D, 13));
        LinearLayout.LayoutParams iconParams = new LinearLayout.LayoutParams(dp(44), dp(44));
        iconParams.rightMargin = dp(12);
        titleRow.addView(icon, iconParams);
        TextView nm = textView(m.name(), 17, 0xFF182230);
        nm.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        titleRow.addView(nm, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        // 右上角：这个模块的签到点（在哪些时段跑）。点一下改，签过变绿
        String[] mSlots = cfg.moduleSlots(m.id());
        boolean mDone = cfg.moduleDoneToday(m.id());
        TextView slotPill = pill(slotLabel(mSlots, mDone),
                mDone ? 0xFF1E9E58 : 0xFF8A8F98,
                mDone ? 0xFFE8F6EE : 0xFFF2F3F5);
        slotPill.setSingleLine(true);
        slotPill.setPadding(dp(9), dp(5), dp(9), dp(5));
        LinearLayout.LayoutParams slotLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        slotLp.leftMargin = dp(6);
        slotPill.setLayoutParams(slotLp);
        slotPill.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pickModuleSlots(m.id(), m.name());
            }
        });
        titleRow.addView(slotPill);
        if (runningModules.contains(m.id())) {
            android.widget.ProgressBar pb = spinner();
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(dp(18), dp(18));
            plp.leftMargin = dp(6);
            titleRow.addView(pb, plp);
        }
        card.addView(titleRow);

        TextView ds = textView(m.description(), 12, 0xFF667085);
        ds.setPadding(dp(48), dp(7), 0, dp(12));
        card.addView(ds);

        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        if ("doubao".equals(m.id())) {
            int n = cfg.doubaoAccounts().length();
            chips.addView(pill(n == 0 ? "未配置账号" : ("🎁 " + n + " 个账号"),
                    n > 0 ? 0xFF1E9E58 : 0xFF8A8F98,
                    n > 0 ? 0xFFE8F6EE : 0xFFF2F3F5));
            card.addView(chips);
        } else if ("workbuddy-activity".equals(m.id())) {
            // 活跃模块跟签到/旅行无关，别套那两颗角标，免得看着像「已签到」
            TextView mCount = pill("📊 每次上报 " + cfg.reportCount() + " 条", 0xFF8A8F98, 0xFFF2F3F5);
            // 活跃上报是整轮里最慢的一步（每条之间要隔一会儿防风控），条数让人自己选
            mCount.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    pickReportCount();
                }
            });
            mCount.setOnLongClickListener(new View.OnLongClickListener() {
                @Override
                public boolean onLongClick(View v) {
                    pickReportCount();
                    return true;
                }
            });
            chips.addView(mCount);
            card.addView(chips);
        } else {
            int total = 0, signed = 0, traveling = 0, loaded = 0;
            org.json.JSONArray arr = cfg.wbAccounts();
            for (int i = 0; i < arr.length(); i++) {
                org.json.JSONObject o = arr.optJSONObject(i);
                if (o == null) {
                    continue;
                }
                total++;
                String uid = str(o, "uid");
                String[] st = statCache.get(uid);
                if (st != null) {
                    loaded++;
                    if ("1".equals(st[2])) {
                        signed++;
                    }
                }
                String[] tv = travelCache.get(uid);
                if (tv != null && ("traveling".equals(tv[0]) || "arrived".equals(tv[0]))) {
                    traveling++;
                }
            }
            String signText;
            if (total == 0) {
                signText = "还没加账号";
            } else if (loaded == 0) {
                signText = "签到 查询中";
            } else {
                signText = "✓ 签到 " + signed + "/" + total;
            }
            boolean signOk = total > 0 && loaded > 0 && signed == total;
            chips.addView(pill(signText,
                    signOk ? 0xFF1E9E58 : 0xFF8A8F98,
                    signOk ? 0xFFE8F6EE : 0xFFF2F3F5));

            TextView gap = new TextView(this);
            gap.setWidth(dp(8));
            chips.addView(gap);

            boolean travelOn = traveling > 0;
            TextView mTravel = pill(travelOn ? ("🛫 旅行 " + traveling + " 只") : "🛫 未出行",
                    travelOn ? 0xFF1E9E58 : 0xFF8A8F98,
                    travelOn ? 0xFFE8F6EE : 0xFFF2F3F5);
            // 点/长按看旅行明细；必须吃掉长按，否则会冒泡到卡片的「长按=跑一遍」
            mTravel.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showTravelTotal();
                }
            });
            mTravel.setOnLongClickListener(new View.OnLongClickListener() {
                @Override
                public boolean onLongClick(View v) {
                    showTravelTotal();
                    return true;
                }
            });
            chips.addView(mTravel);

            // 活跃度火焰（按所有账号合计）：2 个号 = 60 天满
            final FlameView mf = new FlameView(this);
            LinearLayout.LayoutParams mflp = new LinearLayout.LayoutParams(dp(20), dp(22));
            mflp.leftMargin = dp(8);
            mf.setLayoutParams(mflp);
            mf.setProgress(Math.min(1f, activityDays() / (float) activityFullDays()));
            mf.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showActivityTotal();
                }
            });
            mf.setOnLongClickListener(new View.OnLongClickListener() {
                @Override
                public boolean onLongClick(View v) {
                    showActivityTotal();
                    return true;
                }
            });
            chips.addView(mf);
            card.addView(chips);
        }

        LinearLayout cardFooter = new LinearLayout(this);
        cardFooter.setOrientation(LinearLayout.HORIZONTAL);
        cardFooter.setGravity(android.view.Gravity.CENTER_VERTICAL);
        cardFooter.setPadding(dp(48), dp(12), 0, 0);
        cardFooter.addView(textView("长按卡片可立即运行", 11, 0xFF98A2B3),
                new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        TextView go = textView("管理模块  ›", 12, 0xFF175CD3);
        cardFooter.addView(go);
        card.addView(cardFooter);

        card.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if ("doubao".equals(m.id())) {
                    showDoubaoDetail();
                } else {
                    showDetail();
                }
            }
        });
        // 隐藏手势：长按卡片 = 立刻跑一遍
        card.setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                toast("开始运行…");
                final java.util.ArrayList<String> only = new java.util.ArrayList<>();
                only.add(m.id());
                runningModules.clear();
                runningModules.add(m.id());
                refreshingHome = true;
                showHome();
                refreshingHome = false;
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            Runner.runModules(MainActivity.this, only);
                        } catch (Throwable ignored) {
                        }
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                runningModules.clear();
                                String last = cfg.lastResult();
                                toast(last.isEmpty() ? "运行结束" : last.split("\n")[0]);
                                if (onHome) {
                                    refreshingHome = true;
                                    showHome();
                                    refreshingHome = false;
                                }
                            }
                        });
                    }
                }).start();
                return true;
            }
        });
        return card;
    }

    /** 添加模块（目前只有 WorkBuddy 一个） */
    /** 首页当前显示的模块 id（排除 demo / 旅行子模块 / 被删除的） */
    /** 选「每次活跃上报几条」。这条数直接决定一键签到要等多久：每条之间隔 800ms 防风控。 */
    private void pickReportCount() {
        final int[] vals = {3, 5, 10};
        String[] items = new String[]{
                "3 条 · 够用（每个账号约 3 秒）",
                "5 条 · 保险（每个账号约 5 秒）",
                "10 条 · 最保险（每个账号约 9 秒）"
        };
        int cur = cfg.reportCount();
        int checked = 0;
        for (int i = 0; i < vals.length; i++) {
            if (vals[i] == cur) {
                checked = i;
            }
        }
        new android.app.AlertDialog.Builder(this)
                .setTitle("活跃上报条数（现在 " + cur + " 条）\n奖励只看当天有没有活跃，1 条就算，3 条足够")
                .setSingleChoiceItems(items, checked, new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int which) {
                        cfg.setReportCount(vals[which]);
                        d.dismiss();
                        toast("已设为每次上报 " + vals[which] + " 条");
                        if (onHome) {
                            refreshingHome = true;
                            showHome();
                            refreshingHome = false;
                        } else {
                            renderAccounts();
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 旅行 / 活跃是 WorkBuddy 模块的子任务，不出现在首页模块列表里。 */
    private static boolean isSubModule(String id) {        return "workbuddy-travel".equals(id) || "workbuddy-activity".equals(id);
    }

    /** 火焰满格基准 = 账号数 × 当月天数（2 个号就是 60 天）。 */
    private int activityFullDays() {
        int n = 0;
        org.json.JSONArray arr = cfg.wbAccounts();
        for (int i = 0; i < arr.length(); i++) {
            if (arr.optJSONObject(i) != null) {
                n++;
            }
        }
        int dim = java.util.Calendar.getInstance()
                .getActualMaximum(java.util.Calendar.DAY_OF_MONTH);
        return Math.max(1, n * dim);
    }

    /** 所有账号本月活跃天数之和。 */
    private int activityDays() {
        int days = 0;
        org.json.JSONArray arr = cfg.wbAccounts();
        for (int i = 0; i < arr.length(); i++) {
            org.json.JSONObject o = arr.optJSONObject(i);
            if (o == null) {
                continue;
            }
            int[] act = actCache.get(str(o, "uid"));
            if (act != null) {
                days += act[1];
            }
        }
        return days;
    }

    private android.widget.ProgressBar spinner() {
        android.widget.ProgressBar pb =
                new android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleSmall);
        pb.setIndeterminate(true);
        return pb;
    }

    private void dp(View v, int w, int h) {
        v.setLayoutParams(new LinearLayout.LayoutParams(dp(w), dp(h)));
    }

    private java.util.List<String> visibleModuleIds() {
        java.util.Set<String> hidden = cfg.hiddenModules();
        java.util.ArrayList<String> out = new java.util.ArrayList<>();
        for (Module m : ModuleRegistry.all()) {
            if ("demo".equals(m.id()) || isSubModule(m.id())) {
                continue;
            }
            if (hidden.contains(m.id())) {
                continue;
            }
            out.add(m.id());
        }
        return out;
    }
    /** 添加模块：把被删除 / 未显示的模块加回首页（目前只有 WorkBuddy 一个）。 */
    private void addModuleDialog() {
        final java.util.Set<String> hidden = cfg.hiddenModules();
        final java.util.ArrayList<Module> cands = new java.util.ArrayList<>();
        final java.util.ArrayList<String> names = new java.util.ArrayList<>();
        for (Module m : ModuleRegistry.all()) {
            if ("demo".equals(m.id()) || isSubModule(m.id())) {
                continue;
            }
            if (!hidden.contains(m.id())) {
                continue;
            }
            cands.add(m);
            names.add(m.name());
        }
        if (cands.isEmpty()) {
            toast("模块都已经在首页了");
            return;
        }
        new android.app.AlertDialog.Builder(this)
                .setTitle("添加模块")
                .setItems(names.toArray(new String[0]), new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int which) {
                        java.util.Set<String> hid = cfg.hiddenModules();
                        hid.remove(cands.get(which).id());
                        cfg.setHiddenModules(hid);
                        refreshingHome = true;
                        showHome();
                        refreshingHome = false;
                        toast("已添加 " + names.get(which));
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }
    private TextView pill(String text, int fg, int bgColor) {
        TextView t = textView(text, 11, fg);
        t.setBackground(roundedBg(bgColor, 20));
        t.setPadding(dp(10), dp(5), dp(10), dp(5));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dp(6);
        t.setLayoutParams(lp);
        return t;
    }

    private static int avatarColor(String uid) {
        int h = uid == null ? 0 : uid.hashCode();
        int[] colors = {0xFFC0554B, 0xFF7E57C2, 0xFF3E7BFA, 0xFF1E9E58, 0xFFB26A00, 0xFF00897B};
        return colors[Math.abs(h) % colors.length];
    }

    /** 一个账号能做的动作。 */
    private void accountMenu(final String uid, final String label) {
        new android.app.AlertDialog.Builder(this)
                .setTitle(label.isEmpty() ? uid : label)
                .setItems(new String[]{"改名", "单独签这个账号", "删除这个账号"}, new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int which) {
                        if (which == 0) {
                            renameAccount(uid, label);
                        } else if (which == 1) {
                            signOne(uid);
                        } else {
                            int removed = cfg.removeWbAccounts(
                                    java.util.Collections.singletonList(uid));
                            statCache.remove(uid);
                            travelCache.remove(uid);
                            growthCache.remove(uid);
                            renderAccounts();
                            refreshAccountInfo();
                            toast(removed > 0 ? "已删除" : "这个账号已经不在列表里了");
                        }
                    }
                })
                .show();
    }

    /** 只给这一个账号签到。 */
    private void signOne(final String uid) {
        JSONArray arr = cfg.wbAccounts();
        com.fz.autotask.modules.workbuddy.WorkBuddyAccount target = null;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && uid.equals(str(o, "uid"))) {
                target = com.fz.autotask.modules.workbuddy.WorkBuddyAccount.from(o);
            }
        }
        if (target == null) {
            return;
        }
        final com.fz.autotask.modules.workbuddy.WorkBuddyAccount a = target;
        toast("正在签 " + (labelOf(uid)) + "…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                String msg;
                try {
                    String raw = com.fz.autotask.modules.workbuddy.WorkBuddyClient.checkin(a);
                    msg = "结果：" + raw;
                    statCache.remove(uid);
                    loadStats();
                } catch (Exception e) {
                    msg = "失败：" + e.getMessage();
                }
                final String m = msg;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        toast(m);
                    }
                });
            }
        }).start();
    }

    private String labelOf(String uid) {
        JSONArray arr = cfg.wbAccounts();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && uid.equals(str(o, "uid"))) {
                String lb = str(o, "label");
                return lb.isEmpty() ? uid : lb;
            }
        }
        return uid;
    }

    /** 后台拉每个账号的积分/今日/签到状态，填进卡片。 */
    private void loadStats() {
        loadStats(false);
    }

    /** force=true 时忽略缓存重新拉一遍：签到/刷新后必须走这条路，否则命中 statCache 直接跳过，界面永远不变。 */
    private void loadStats(final boolean force) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                JSONArray arr = cfg.wbAccounts();
                boolean any = false;
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) {
                        continue;
                    }
                    com.fz.autotask.modules.workbuddy.WorkBuddyAccount a =
                            com.fz.autotask.modules.workbuddy.WorkBuddyAccount.from(o);
                    if (a.uid.isEmpty() || (!force && fresh(a.uid))) {
                        continue;
                    }
                    // 卡片的"积分"= 可用余额（resource-summary 的 TotalCredits），
                    // 不是签到活动里的累计获得，后者会和官方 App 对不上。
                    double bal = com.fz.autotask.modules.workbuddy.WorkBuddyClient.balance(a);
                    // 同一张卡上还要显示旅行任务的状态
                    try {
                        com.fz.autotask.modules.workbuddy.WorkBuddyTravel.State ts =
                                com.fz.autotask.modules.workbuddy.WorkBuddyTravel.status(a);
                        String label;
                        if (com.fz.autotask.modules.workbuddy.WorkBuddyTravel.ARRIVED.equals(ts.state)) {
                            label = "待领奖";
                        } else if (com.fz.autotask.modules.workbuddy.WorkBuddyTravel.TRAVELING.equals(ts.state)) {
                            label = "旅行中";
                        } else {
                            label = "未派出";
                        }
                        travelCache.put(a.uid, new String[]{ts.state, label});
                    } catch (Exception e) {
                        travelCache.put(a.uid, new String[]{"error", "未知"});
                    }
                    // 火焰：本月活跃天数（一次热力图，读不到就保持灰色）
                    try {
                        int[] hm = com.fz.autotask.modules.workbuddy.ActivityModule.todayAndMonth(a);
                        if (hm != null) {
                            actCache.put(a.uid, hm);
                        }
                    } catch (Exception ignored) {
                    }
                    // 火焰右边的两颗角标：盲盒能量 / 抽奖次数（读不到就先留空）
                    try {
                        com.fz.autotask.modules.workbuddy.WorkBuddyGrowth.Quota q =
                                com.fz.autotask.modules.workbuddy.WorkBuddyGrowth.quota(a);
                        int ch = com.fz.autotask.modules.workbuddy.WorkBuddyGrowth.chances(a);
                        growthCache.put(a.uid, new int[]{q.balance, q.costPerOpen, ch});
                    } catch (Exception ignored) {
                    }
                    try {
                        com.fz.autotask.modules.workbuddy.WorkBuddyClient.CheckinState s =
                                com.fz.autotask.modules.workbuddy.WorkBuddyClient.status(a);
                        statCache.put(a.uid, new String[]{
                                bal < 0 ? String.valueOf(s.totalCredits) : trimNum(bal),
                                String.valueOf(s.todayCredit),
                                s.checkedIn ? "1" : "0",
                                stamp(System.currentTimeMillis()) + " 更新",
                                String.valueOf(s.streakDays),
                                String.valueOf(s.totalCredits)});
                        statAt.put(a.uid, System.currentTimeMillis());
                    } catch (Exception e) {
                        statCache.put(a.uid, new String[]{
                                bal < 0 ? "—" : trimNum(bal), "—", "-1", "查询失败", "0", "0"});
                        statAt.put(a.uid, System.currentTimeMillis());
                    }
                    any = true;
                }
                if (any) {
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            if (onHome) {
                                if (!refreshingHome) {
                                    refreshingHome = true;
                                    showHome();
                                    refreshingHome = false;
                                }
                            } else {
                                renderAccounts();
                                refreshAccountInfo();
                            }
                        }
                    });
                }
            }
        }).start();
    }

    /** 315.0 → "315"，314.5 → "314.5"。 */
    private static String stamp(long ms) {
        return new java.text.SimpleDateFormat("HH:mm", java.util.Locale.CHINA)
                .format(new java.util.Date(ms));
    }

    /** 缓存是否还新鲜：同一天且 2 分钟内。跨天或过期都当没有，用来兜住「月初发额度后不刷新」。 */
    private boolean fresh(String uid) {
        String[] st = statCache.get(uid);
        Long at = statAt.get(uid);
        if (st == null || at == null) {
            return false;
        }
        long now = System.currentTimeMillis();
        if (now - at > 120_000L) {
            return false;
        }
        java.util.Calendar a1 = java.util.Calendar.getInstance();
        a1.setTimeInMillis(at);
        java.util.Calendar a2 = java.util.Calendar.getInstance();
        a2.setTimeInMillis(now);
        return a1.get(java.util.Calendar.YEAR) == a2.get(java.util.Calendar.YEAR)
                && a1.get(java.util.Calendar.DAY_OF_YEAR) == a2.get(java.util.Calendar.DAY_OF_YEAR);
    }

    private static String trimNum(double v) {
        if (Math.abs(v - Math.rint(v)) < 0.001) {
            return String.valueOf((long) Math.rint(v));
        }
        return String.valueOf(Math.round(v * 10) / 10.0);
    }

    /** org.json 把 JSON null 读成字符串 "null"，这里统一清掉。 */
    private static String str(JSONObject o, String k) {
        String v = o.optString(k, "");
        return v.equals("null") ? "" : v;
    }

    /** 点账号行 → 改备注名。 */
    private void renameAccount(final String uid, String oldLabel) {
        final EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setText(oldLabel);
        input.setHint("给它起个名字，例如 海关法");
        new android.app.AlertDialog.Builder(this)
                .setTitle("备注名称")
                .setView(input)
                .setPositiveButton("保存", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int which) {
                        String name = input.getText().toString().trim();
                        JSONArray cur = cfg.wbAccounts();
                        for (int i = 0; i < cur.length(); i++) {
                            JSONObject o = cur.optJSONObject(i);
                            if (o != null && uid.equals(str(o, "uid"))) {
                                try {
                                    o.put("label", name);
                                } catch (Exception ignored) {
                                }
                            }
                        }
                        cfg.saveWbAccounts(cur);
                        renderAccounts();
                        toast("已改名：" + (name.isEmpty() ? uid : name));
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 是否开启「每天自动运行」。关闭会撤掉日常闹钟与旅行回访闹钟。 */
    private void setAuto(boolean on) {
        cfg.setAutoOn(on);
        if (on) {
            long when = AlarmScheduler.schedule(this, cfg.times());
            toast(when > 0 ? ("已开启，下次 " + AlarmScheduler.fmt(when)) : "已开启（时间无效）");
            // 2 分钟后的后台自检：验证「不开 App 也能跑」
            long st = System.currentTimeMillis() + 120000L;
            long ok = AlarmScheduler.scheduleSelfTest(this, st);
            if (ok > 0) {
                cfg.setSelfTestAt(ok);
                cfg.setSelfTestFired(0L);
            }
            showReadiness();
        } else {
            AlarmScheduler.cancel(this);
            AlarmScheduler.cancelTravel(this);
            toast("已关闭，不再自动运行");
        }
        refreshingHome = true;
        showHome();
        refreshingHome = false;
    }

    /** 开启后的自检报告：能不能不开 App 也跑、重启能不能恢复。 */
    private void showReadiness() {
        final String rep = com.fz.autotask.core.AutoCheck.report(this);
        new android.app.AlertDialog.Builder(this)
                .setTitle("开启前自检")
                .setMessage(rep)
                .setPositiveButton("打开电池设置", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int w) {
                        com.fz.autotask.core.AutoCheck.openBatterySettings(MainActivity.this);
                    }
                })
                .setNeutralButton("打开闹钟设置", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int w) {
                        com.fz.autotask.core.AutoCheck.openExactAlarmSettings(MainActivity.this);
                    }
                })
                .setNegativeButton("知道了", null)
                .show();
    }

    /** 上次的自检闹钟如果到点没跑起来，回来提醒用户去开自启动。 */
    private void checkSelfTestResult() {
        long at = cfg.selfTestAt();
        long fired = cfg.selfTestFired();
        if (at <= 0 || fired >= at) {
            return;
        }
        if (System.currentTimeMillis() < at + 5 * 60 * 1000L) {
            return; // 还没到点（或刚过点，等一会儿再看）
        }
        cfg.setSelfTestAt(0L);
        new android.app.AlertDialog.Builder(this)
                .setTitle("后台自检没跑起来")
                .setMessage("刚才那次 2 分钟自检的定时任务没有触发，说明系统限制了后台运行。\n\n"
                        + "请在手机管家/设置里给「自动任务」允许：\n"
                        + "1）自启动\n2）后台运行 / 耗电管理设为「无限制」\n\n"
                        + "改完再点一次齿轮 → 开启，会有第二次自检。")
                .setPositiveButton("去应用设置", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int w) {
                        com.fz.autotask.core.AutoCheck.openAppDetails(MainActivity.this);
                    }
                })
                .setNegativeButton("知道了", null)
                .show();
    }

    /** 齿轮：自动任务开关。 */
    /** ActionBar 右上角的齿轮：打开自动任务开关。 */
    @Override
    public boolean onCreateOptionsMenu(android.view.Menu menu) {
        android.view.MenuItem it = menu.add(0, 1001, 0, "设置");
        it.setIcon(R.drawable.ic_gear);
        it.setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS);
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(android.view.MenuItem item) {
        if (item.getItemId() == 1001) {
            autoDialog();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }
    private void autoDialog() {
        final boolean on = cfg.autoOn();
        new android.app.AlertDialog.Builder(this)
                .setTitle("自动任务")
                .setMessage("开启后每天 " + AlarmScheduler.display(cfg.times()) + " 自动把所有模块跑一遍（每个模块做什么由它自己决定）。\n\n"
                        + "当前：" + (on ? "已开启" : "已关闭")
                        + "\n关闭时不会排任何闹钟，只在你自己点「一键签到」时才跑。")
                .setPositiveButton("开启", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int w) {
                        setAuto(true);
                    }
                })
                .setNegativeButton("关闭", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int w) {
                        setAuto(false);
                    }
                })
                .setNeutralButton("取消", null)
                .show();
    }

    private void refreshStatus() {
        if (statusText == null) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        boolean exact = AlarmScheduler.canScheduleExact(this);
        boolean on = cfg.autoOn();

        sb.append("自动任务：").append(on ? "已开启" : "已关闭").append("　");
        sb.append("时间：").append(AlarmScheduler.display(cfg.times()));
        if (on) {
            sb.append("　").append(exact ? "精确闹钟可用" : "⚠ 精确闹钟被关闭");
        }
        if (!exact) {
            sb.append("\n点这里去开启「闹钟和提醒」");
        }
        statusText.setText(sb.toString());
        statusText.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openExactAlarmSettings();
            }
        });

        String last = cfg.lastResult();
        if (last == null || last.isEmpty()) {
            lastText.setText("上次结果：还没跑过");
        } else {
            lastText.setText("上次结果：\n" + last);
        }
    }

    private void ensurePermissions() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
        if (!AlarmScheduler.canScheduleExact(this)) {
            openExactAlarmSettings();
        }
    }

    private void openExactAlarmSettings() {
        if (Build.VERSION.SDK_INT < 31) {
            return;
        }
        try {
            Intent i = new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM);
            i.setData(Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception e) {
            try {
                startActivity(new Intent(Settings.ACTION_SETTINGS));
            } catch (Exception ignored) {
            }
        }
    }

    /** 从 Android/data/<pkg>/files/import.json 导入。返回新增条数；-1 = 没有文件或读失败。 */
    private int importFromFile(boolean quiet) {
        File dir = getExternalFilesDir(null);
        File f = dir == null ? null : new File(dir, "import.json");
        if (f == null || !f.isFile()) {
            if (!quiet) {
                toast("没找到 Android/data/" + getPackageName() + "/files/import.json");
            }
            refreshAccountInfo();
            return -1;
        }
        try {
            JSONArray src = new JSONArray(readText(f));
            JSONArray cur = cfg.wbAccounts();
            int added = 0;
            for (int i = 0; i < src.length(); i++) {
                JSONObject o = src.optJSONObject(i);
                if (o == null) {
                    continue;
                }
                String uid = o.optString("uid", "");
                String rt = o.optString("refresh_token", o.optString("refreshToken", ""));
                String at = o.optString("access_token", o.optString("accessToken", ""));
                String lb = o.optString("label", o.optString("email", ""));
                String eid = o.optString("enterpriseId", o.optString("enterprise_id", ""));
                if (uid.isEmpty() || rt.isEmpty()) {
                    continue;
                }
                int exists = -1;
                for (int k = 0; k < cur.length(); k++) {
                    JSONObject c = cur.optJSONObject(k);
                    if (c != null && uid.equals(c.optString("uid"))) {
                        exists = k;
                        break;
                    }
                }
                JSONObject n = new JSONObject();
                n.put("uid", uid);
                n.put("refreshToken", rt);
                n.put("accessToken", at);
                n.put("label", lb);
                n.put("enterpriseId", eid);
                n.put("region", "cn");
                if (exists >= 0) {
                    cur.put(exists, n);
                } else {
                    cur.put(n);
                    added++;
                }
            }
            cfg.saveWbAccounts(cur);
            cfg.setImportStamp(f.length() + ":" + f.lastModified());
            cfg.setImportAt(System.currentTimeMillis());
            renderAccounts();
            refreshAccountInfo();
            return added;
        } catch (Exception e) {
            if (!quiet) {
                toast("导入失败：" + e);
            }
            refreshAccountInfo();
            return -1;
        }
    }

    /** 启动时若 import.json 变了（重新 push 过）就自动同步一次，不用手点。 */
    private void autoImportIfChanged() {
        File dir = getExternalFilesDir(null);
        File f = dir == null ? null : new File(dir, "import.json");
        if (f == null || !f.isFile()) {
            refreshAccountInfo();
            return;
        }
        String stamp = f.length() + ":" + f.lastModified();
        if (!stamp.equals(cfg.importStamp())) {
            int n = importFromFile(true);
            if (n > 0) {
                toast("已自动同步，新增 " + n + " 个账号");
            }
        }
        refreshAccountInfo();
    }

    private void refreshAccountInfo() {
        if (accountInfo == null) {
            return;
        }
        JSONArray arr = cfg.wbAccounts();
        int n = arr.length();
        int signed = 0, traveling = 0, done = 0;
        for (int i = 0; i < n; i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) {
                continue;
            }
            String uid = str(o, "uid");
            String[] st = statCache.get(uid);
            if (st != null) {
                done++;
                if ("1".equals(st[2])) {
                    signed++;
                }
            }
            String[] tv = travelCache.get(uid);
            if (tv != null && ("traveling".equals(tv[0]) || "arrived".equals(tv[0]))) {
                traveling++;
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append("账号信息：").append(n).append(" 个账号");
        if (done > 0) {
            sb.append(" · 今日已签 ").append(signed).append("/").append(n);
        }
        if (traveling > 0) {
            sb.append(" · 旅行中 ").append(traveling);
        }
        long at = cfg.importAt();
        if (at > 0) {
            java.text.SimpleDateFormat sdf =
                    new java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA);
            sb.append(" · 上次同步 ").append(sdf.format(new java.util.Date(at)));
        }
        accountInfo.setText(sb.toString());
    }

    /** 浏览器授权添加账号：申请 state → 打开授权页 → 后台轮询直到拿到 token。 */
    private void startLogin(final TextView status) {
        dbg("startLogin begin");
        if (status != null) {
            status.setText("正在申请登录…");
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                final com.fz.autotask.modules.workbuddy.WorkBuddyLogin.Session s;
                try {
                    s = com.fz.autotask.modules.workbuddy.WorkBuddyLogin.start();
                } catch (Exception e) {
                    uiStatus(status, "申请登录失败：" + e.getMessage());
                    return;
                }
                cfg.addPendingState(s.state);
                dbg("start state=" + s.state + " url=" + s.authUrl);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        uiStatus(status, "请在浏览器里完成登录，回到本 App 会自动补上");
                        try {
                            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(s.authUrl));
                            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                            startActivity(i);
                        } catch (Exception e) {
                            toast("打不开浏览器：" + e);
                        }
                    }
                });
                long deadline = System.currentTimeMillis() + 5 * 60 * 1000L;
                int tick = 0;
                while (System.currentTimeMillis() < deadline) {
                    try {
                        Thread.sleep(2500);
                    } catch (InterruptedException ignored) {
                    }
                    tick++;
                    com.fz.autotask.modules.workbuddy.WorkBuddyAccount a = null;
                    try {
                        a = com.fz.autotask.modules.workbuddy.WorkBuddyLogin.poll(s.state);
                    } catch (Exception ignored) {
                    }
                    if (a != null) {
                        saveAccount(a);
                        cfg.removePendingState(s.state);
                        dbg("saved uid=" + a.uid + " label=" + a.label);
                        uiStatus(status, "登录成功，已添加账号");
                        loadStats();
                        return;
                    }
                    final int t = tick;
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            if (!MainActivity.this.isFinishing()) {
                                status.setText("等待浏览器里完成登录…（" + (t * 3) + "s）");
                            }
                        }
                    });
                }
                uiStatus(status, "登录超时（5 分钟），可以再点一次");
            }
        }).start();
    }
    @Override
    protected void onResume() {
        dbg("onResume pending=[" + cfg.pendingState() + "]");
        super.onResume();
        checkSelfTestResult();
        // 从「添加账号」页回来时账号可能已经变了，先把列表和统计画一遍
        renderAccounts();
        refreshAccountInfo();
        // 时段被 ROM 冻结吞掉时，打开 App 立刻补跑，不用再手动点「一键签到」
        autoCatchUp();
        // 从浏览器回来（或 App 被系统回收后重进）时补一次取 token —— 轮询线程可能已经没了
        final java.util.List<String> states = cfg.pendingStates();
        if (states.isEmpty()) {
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    com.fz.autotask.modules.workbuddy.WorkBuddyAccount a = null;
                    String hit = null;
                    // 把最近的 state 都试一遍（浏览器可能停在旧页面），每个连试 4 次、每次间隔 2s
                    for (int round = 0; round < 4 && a == null; round++) {
                        for (String st : states) {
                            try {
                                a = com.fz.autotask.modules.workbuddy.WorkBuddyLogin.poll(st);
                            } catch (Exception pe) {
                                dbg("resume poll err " + pe);
                            }
                            if (a != null) {
                                hit = st;
                                break;
                            }
                        }
                        if (a == null) {
                            dbg("resume round" + round + " still pending n=" + states.size());
                            try {
                                Thread.sleep(2000);
                            } catch (InterruptedException ignored) {
                            }
                        }
                    }
                    if (a == null) {
                        return;
                    }
                    cfg.removePendingState(hit);
                    saveAccount(a);
                    dbg("resume saved uid=" + a.uid);
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            toast("登录成功，已添加账号");
                            loadStats();
                        }
                    });
                } catch (Exception e) {
                    dbg("resume poll err " + e);
                }
            }
        }).start();
    }
    private void uiStatus(final TextView t, final String msg) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                t.setText(msg);
                toast(msg);
            }
        });
    }

    private void saveAccount(com.fz.autotask.modules.workbuddy.WorkBuddyAccount a) {
        JSONArray cur = cfg.wbAccounts();
        JSONArray out = new JSONArray();
        boolean replaced = false;
        for (int i = 0; i < cur.length(); i++) {
            JSONObject o = cur.optJSONObject(i);
            if (o == null) {
                continue;
            }
            if (a.uid.equals(o.optString("uid", ""))) {
                out.put(a.toJson());
                replaced = true;
            } else {
                out.put(o);
            }
        }
        if (!replaced) {
            out.put(a.toJson());
        }
        cfg.saveWbAccounts(out);
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                renderAccounts();
                refreshAccountInfo();
            }
        });
    }

    /** 登录诊断日志：写到外部私有目录，adb 可直接 pull（不需要 root）。 */
    private void dbg(String s) {
        try {
            File dir = getExternalFilesDir(null);
            if (dir == null) {
                return;
            }
            if (!dir.exists()) {
                dir.mkdirs();
            }
            File f = new File(dir, "login_dbg.txt");
            if (f.length() > 200000) {
                f.delete();
            }
            FileOutputStream out = new FileOutputStream(f, true);
            try {
                String line = new java.text.SimpleDateFormat("HH:mm:ss",
                        java.util.Locale.CHINA).format(new java.util.Date()) + " " + s + "\n";
                out.write(line.getBytes(StandardCharsets.UTF_8));
                out.flush();
            } finally {
                out.close();
            }
        } catch (Throwable ignored) {
        }
    }

    private void section(LinearLayout root, String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(16);
        // 搜索栏下面收紧一点：原来是 16，看着空一大块
        t.setPadding(0, dp(4), 0, dp(6));
        root.addView(t);
    }

    /**
     * 时段被 ROM 冻结吞掉时，打开 App 立刻补跑，不用再手动点「一键签到」。
     * 只在首页补，账号页/模块页不重复补；同一时段只补一次。
     */
    private void autoCatchUp() {
        if (!onHome || !cfg.autoOn() || SlotGuard.isRunning()) {
            return;
        }
        if (!SlotGuard.missed(cfg, System.currentTimeMillis())) {
            return;
        }
        final String slot = SlotGuard.currentSlot(cfg.times(), System.currentTimeMillis());
        if (slot == null) {
            return;
        }
        toast("补跑被系统冻结漏掉的 " + slot + " 时段…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    com.fz.autotask.core.Runner.runAll(MainActivity.this, true);
                } finally {
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            if (onHome) {
                                refreshingHome = true;
                                showHome();
                                refreshingHome = false;
                                loadStats(true);
                            }
                        }
                    });
                }
            }
        }, "autotask-catchup").start();
    }

    private TextView textView(String text, int sp, int color) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setIncludeFontPadding(false);
        return t;
    }

    private android.graphics.drawable.GradientDrawable roundedBg(int color, int radiusDp) {
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private void styleButton(Button b, int textColor, int backgroundColor, boolean outline) {
        b.setTextSize(14);
        b.setTextColor(textColor);
        b.setAllCaps(false);
        b.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setElevation(0);
        b.setStateListAnimator(null);
        android.graphics.drawable.GradientDrawable g = roundedBg(backgroundColor, 12);
        if (outline) g.setStroke(dp(1), 0xFFB2CCFF);
        b.setBackground(g);
    }

    private String formatAmount(String raw) {
        try {
            long value = Long.parseLong(raw.replaceAll("[^0-9]", ""));
            return java.text.NumberFormat.getIntegerInstance(java.util.Locale.CHINA).format(value);
        } catch (Exception ignored) {
            return raw;
        }
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
    private static String readText(File f) throws Exception {
        FileInputStream in = new FileInputStream(f);
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bo.write(buf, 0, n);
            }
            return new String(bo.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            try { in.close(); } catch (Exception ignored) { }
        }
    }
}







