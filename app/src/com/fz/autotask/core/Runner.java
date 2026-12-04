package com.fz.autotask.core;

import android.content.Context;
import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** 依次跑所有已启用模块，最后发一条汇总通知，并把下一次闹钟排好。 */
public final class Runner {

    private static final String TAG = "AutoTask";

    private Runner() {
    }

    public static void runAll(Context ctx) {
        runAll(ctx, false);
    }

    /**
     * @param auto true = 定时任务/补跑触发：同一个时段只跑一次，跑成功才登记；
     *             false = 用户手动点（一键签到 / 长按模块），永远真跑，不参与去重。
     */
    public static void runAll(Context ctx, boolean auto) {
        if (!auto) {
            runModules(ctx, null);
            return;
        }
        final Config cfg = new Config(ctx);
        final String slot = SlotGuard.currentSlot(cfg.times(), System.currentTimeMillis());
        if (!SlotGuard.begin(cfg, slot)) {
            Log.i(TAG, "skip auto run: slot " + slot + " already done or running");
            return;
        }
        boolean ok = false;
        try {
            ok = runModules(ctx, null, slot);
        } finally {
            SlotGuard.end(cfg, ok);
        }
    }

    /** 一天只需要签一次的模块：当天签成功后，后面的时段不再重复跑。 */
    private static final java.util.Set<String> DAILY_ONCE =
            new java.util.HashSet<String>(java.util.Arrays.asList("doubao"));

    /**
     * 单个模块每天自动跑最多失败几次。失败不登记时段，闹钟/看门狗/打开 App 都会再触发一遍，
     * 账号 token 过期这种「一直失败」的情况就会整天补签刷屏，所以失败累计到上限当天就收手。
     */
    private static final int MAX_FAIL_PER_DAY = 3;

    public static boolean runModules(Context ctx, java.util.Collection<String> only) {
        return runModules(ctx, only, null);
    }

    /**
     * @param autoSlot 定时/补跑时传当前时段（如 "09:00"）：只跑 signup 点匹配的模块，
     *                 且「日签一次」的模块当天已签就跳过；手动点传 null，全部照跑。
     */
    public static boolean runModules(Context ctx, java.util.Collection<String> only, String autoSlot) {
        Config cfg = new Config(ctx);
        final java.util.Set<String> sel = only == null ? null : new java.util.HashSet<>(only);
        List<String> lines = new ArrayList<String>();
        List<String> skippedDone = new ArrayList<String>();
        int okCount = 0;
        int failCount = 0;

        // 模块之间互不依赖（WorkBuddy 走 HTTP、豆包走 WebView），并发跑：
        // 以前串行时首页「一键签到」= 两个模块耗时相加，现在取最慢的那个
        java.util.List<Module> runnable = new ArrayList<Module>();
        for (Module m : ModuleRegistry.all()) {
            // 模块页已不再提供开关，除示例模块外一律执行；该模块自己有账号才会真正签到
            if ("demo".equals(m.id())) {
                continue;
            }
            if (sel != null && !sel.contains(m.id())) {
                continue;
            }
            // 旅行 / 活跃都是 WorkBuddy 模块的子任务，已在模块内部跑，不当独立模块再跑一遍
            if ("workbuddy-travel".equals(m.id()) || "workbuddy-activity".equals(m.id())) {
                continue;
            }
            if (autoSlot != null) {
                String[] slots = cfg.moduleSlots(m.id());
                if (slots != null && !containsSlot(slots, autoSlot)) {
                    Log.i(TAG, "skip " + m.id() + ": 不在签到点 " + autoSlot);
                    continue;
                }
                if (DAILY_ONCE.contains(m.id()) && cfg.moduleDoneToday(m.id())) {
                    Log.i(TAG, "skip " + m.id() + ": 今天已签过");
                    skippedDone.add(m.name() + "（今天已签）");
                    continue;
                }
                // 今天自动跑已经失败够次数了：不再补签，等明天（手动点仍然能跑）
                if (cfg.moduleFailCount(m.id()) >= MAX_FAIL_PER_DAY) {
                    Log.i(TAG, "skip " + m.id() + ": 今天已失败 " + MAX_FAIL_PER_DAY + " 次");
                    skippedDone.add(m.name() + "（今天已失败 " + MAX_FAIL_PER_DAY + " 次，明天再试）");
                    continue;
                }
            }
            runnable.add(m);
        }

        final String[] out = new String[runnable.size()];
        final boolean[] failed = new boolean[runnable.size()];
        final long[] dur = new long[runnable.size()];
        final long tRun = System.currentTimeMillis();
        java.util.concurrent.ExecutorService pool =
                java.util.concurrent.Executors.newFixedThreadPool(Math.min(3, Math.max(1, runnable.size())));
        java.util.List<java.util.concurrent.Future<?>> futures = new ArrayList<java.util.concurrent.Future<?>>();
        for (int i = 0; i < runnable.size(); i++) {
            final int idx = i;
            final Module m = runnable.get(i);
            futures.add(pool.submit(new Runnable() {
                @Override
                public void run() {
                    long t = System.currentTimeMillis();
                    try {
                        String r = m.run(cfg);
                        // 模块内部把单账号异常吞进返回值（如 "0/2 账号…"），这种也算失败，
                        // 否则全账号网络失败会被当成成功登记 doneSlot，补跑机制就失效了
                        boolean bad = r != null && isModuleFailed(r);
                        // 每行带 ✓/✗：模块多了以后通知里一眼看出谁成功谁失败
                        out[idx] = (bad ? "✗ " : "✓ ") + m.name() + "：" + (r == null ? "完成" : r);
                        failed[idx] = bad;
                        if (bad) {
                            Log.w(TAG, "module " + m.id() + " reported failure: " + r);
                        }
                    } catch (Throwable e) {
                        out[idx] = "✗ " + m.name() + "：失败 - " + shortMsg(e);
                        failed[idx] = true;
                        Log.w(TAG, "module " + m.id() + " failed", e);
                    }
                    dur[idx] = System.currentTimeMillis() - t;
                    Log.i(TAG, "perf module " + m.id() + " " + dur[idx] + "ms");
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

        for (int i = 0; i < runnable.size(); i++) {
            if (out[i] == null) {
                out[i] = "✗ " + runnable.get(i).name() + "：失败 - 未返回结果";
                failed[i] = true;
            }
            // 自动跑成功 → 记下「今天这个模块签过了」，后面时段不再重复
            if (autoSlot != null && !failed[i] && !out[i].contains("跳过")) {
                cfg.markModuleDone(runnable.get(i).id());
            }
            // 手动跑成功说明问题已经修好（比如重新登录过）：清掉失败计数，别让计数把后面的时
            // 段继续拦着；手动也不算「今天签过」，定时该跑还跑。
            if (!failed[i] && !out[i].contains("跳过")) {
                cfg.clearModuleFail(runnable.get(i).id());
            }
            // 失败次数按天累计：够了就不再自动补签，避免 token 过期这类问题全天反复重试
            if (autoSlot != null && failed[i] && !out[i].contains("跳过")) {
                cfg.bumpModuleFail(runnable.get(i).id());
            }
            lines.add(out[i]);
            if (failed[i]) {
                failCount++;
            } else {
                okCount++;
            }
        }
        // 今天已签、被签到点去重掉的模块也记一行，否则日志里看不出「为什么少了豆包」
        for (String s : skippedDone) {
            lines.add("⏸ " + s);
        }
        Log.i(TAG, "perf runModules 总耗时 " + (System.currentTimeMillis() - tRun) + "ms / "
                + runnable.size() + " 个模块");
        perfLog(ctx, "runModules 总=" + (System.currentTimeMillis() - tRun) + "ms "
                + runnable.size() + "模块 " + durations(runnable, dur));

        if (autoSlot != null && runnable.isEmpty()) {
            // 这个时段没有要跑的模块（签到点不包含它 / 今天都已签过）：不发通知，只排下一次
            if (!skippedDone.isEmpty()) {
                RunLog.append(ctx, new SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(new Date())
                        + "  " + autoSlot + " 跳过", skippedDone);
            }
            if (cfg.autoOn()) {
                AlarmScheduler.cancelBackup(ctx);
                AlarmScheduler.scheduleNext(ctx, cfg.times());
            }
            return true;
        }

        if (lines.isEmpty()) {
            lines.add("没有启用任何模块");
        }

        SimpleDateFormat f = new SimpleDateFormat("MM-dd HH:mm", Locale.CHINA);
        String head = f.format(new Date()) + "  " + okCount + " 成功"
                + (failCount > 0 ? " / " + failCount + " 失败" : "");

        StringBuilder sb = new StringBuilder(head);
        for (String s : lines) {
            sb.append('\n').append(s);
        }
        cfg.setLast(sb.toString());
        RunLog.append(ctx, head, lines);

        // 手动跑成功也登记这个时段，否则看门狗/打开 App 补跑会紧接着再跑一遍
        // 一个模块都没真跑（okCount==0，比如只点了被跳过的子任务）时不能登记，
        // 否则这一刻的 00:00/09:00 时段会被“空跑”吃掉，真正的签到就再也不跑了。
        if (failCount == 0 && okCount > 0 && cfg.autoOn()) {
            cfg.setDoneSlot(SlotGuard.currentSlot(cfg.times(), System.currentTimeMillis()));
        }

        // 通知用精简版：模块多了以后，完整明细（旅行/活跃/逐账号）会撑爆通知栏；
        // 完整内容仍写 run.log 和「上次运行」，排障时能看到。
        // 失败的模块排最前：通知折叠时默认只露第一行，失败必须让用户第一眼看到。
        java.util.List<String> failedLines = new ArrayList<String>();
        java.util.List<String> okLines = new ArrayList<String>();
        for (String s : lines) {
            if (s.startsWith("✗")) {
                failedLines.add(brief(s));
            } else {
                okLines.add(brief(s));
            }
        }
        java.util.List<String> ordered = new ArrayList<String>();
        ordered.addAll(failedLines);
        ordered.addAll(okLines);
        String noticeTitle = failCount == 0
                ? ("✓ 自动任务完成 · " + okCount + " 个模块成功")
                : ("⚠ 自动任务有异常 · " + failCount + " 个失败：" + failedNames(lines));
        Notifier.summary(ctx, noticeTitle, ordered.toArray(new String[0]));

        // 自动任务开着才排下一次；关闭状态啥都不排
        if (cfg.autoOn()) {
            // 这一轮已经跑掉了，先把 10 分钟后的备用唤醒撤掉，再排下一轮（下一轮会重新挂上）
            AlarmScheduler.cancelBackup(ctx);
            AlarmScheduler.scheduleNext(ctx, cfg.times());
        } else {
            AlarmScheduler.cancel(ctx);
        }
        scheduleTravelCheck(ctx, cfg);
        return failCount == 0;
    }

    /** 只跑「旅行」模块（到点回访）：不弹汇总通知，避免一天多次刷屏。 */
    public static void runTravelOnly(Context ctx) {
        Config cfg = new Config(ctx);
        for (Module m : ModuleRegistry.all()) {
            if (!"workbuddy-travel".equals(m.id())) {
                continue;
            }
            try {
                String r = m.run(cfg);
                Log.i(TAG, "travel check: " + r);
            } catch (Throwable e) {
                Log.w(TAG, "travel check failed", e);
            }
        }
        scheduleTravelCheck(ctx, cfg);
    }

    /** 按模块写回的「下一次到点时间」排一次回访闹钟；没有就不再回访。 */
    private static void scheduleTravelCheck(Context ctx, Config cfg) {
        if (!cfg.autoOn()) {
            AlarmScheduler.cancelTravel(ctx);
            return;
        }
        long at = cfg.travelNextAt();
        if (at <= 0) {
            AlarmScheduler.cancelTravel(ctx);
            return;
        }
        long when = at * 1000L + 120000L;   // 到点后 2 分钟再跑，给服务端一点余量
        long now = System.currentTimeMillis();
        if (when < now + 60000L) {
            when = now + 60000L;
        }
        AlarmScheduler.scheduleTravel(ctx, when);
    }
    /** 标题里列出失败的模块名，如「WorkBuddy、活跃」，一眼知道谁出问题。 */
    private static String failedNames(java.util.List<String> lines) {        StringBuilder sb = new StringBuilder();
        for (String s : lines) {
            if (!s.startsWith("✗")) {
                continue;
            }
            int colon = s.indexOf('：');
            String name = colon > 0 ? s.substring(2, colon) : s.substring(2);
            if (sb.length() > 0) {
                sb.append('、');
            }
            sb.append(name);
        }
        String out = sb.toString();
        return out.length() > 24 ? out.substring(0, 24) + "…" : out;
    }

    /**
     * 通知用的一行摘要：只留模块名 + 主结论，剪掉「；」后的子任务明细和「（）」里的逐账号明细。
     * 以后新增模块不用改这里——任何模块返回值都按同一套规则压缩。
     */
    private static String brief(String line) {
        if (line == null || line.isEmpty()) {
            return "";
        }
        // 子任务明细：WorkBuddy 的 "；旅行：…；活跃：…" 只留签到主结论
        int semi = line.indexOf('；');
        String s = semi > 0 ? line.substring(0, semi) : line;
        // 成功行收起逐账号明细；失败行保留一小段原因，便于不打开 App 也能排障。
        int paren = s.indexOf('（');
        String reason = "";
        if (paren > 0) {
            if (s.startsWith("✗") && s.endsWith("）")) {
                reason = s.substring(paren + 1, s.length() - 1).trim();
                if (reason.length() > 28) reason = reason.substring(0, 28) + "…";
            }
            s = s.substring(0, paren).trim();
        }
        if (!reason.isEmpty()) s += " · " + reason;
        // 失败行把 "- " 后的堆栈式长消息也压一下
        if (s.length() > 64) {
            s = s.substring(0, 64) + "…";
        }
        return s;
    }

    /**
     * 签到点里存的是 "HH:mm"，而定时路径传进来的是 SlotGuard 的全串 "yyyy-MM-dd HH:mm"：
     * 只比最后 5 位，否则两边永远不相等，模块会被自己的签到点全过滤掉。
     */
    private static boolean containsSlot(String[] slots, String slot) {
        if (slot == null) {
            return false;
        }
        String hm = slot.length() > 5 ? slot.substring(slot.length() - 5) : slot;
        for (String s : slots) {
            if (s == null) {
                continue;
            }
            String v = s.trim();
            if (v.length() > 5) {
                v = v.substring(v.length() - 5);
            }
            if (v.equals(hm)) {
                return true;
            }
        }
        return false;
    }

    /** 模块返回值里出现 "0/N 账号" 或明确失败字样，视为失败，不能登记时段。 */
    private static boolean isModuleFailed(String r) {
        if (r == null || r.isEmpty()) {
            return false;
        }
        if (r.matches("^0\\s*/\\s*[1-9]\\d*\\s*账号.*")) {
            return true;
        }
        return r.contains("失败") && !r.contains("失败 0");
    }

    private static String shortMsg(Throwable e) {
        String s = e.getMessage();
        if (s == null || s.trim().isEmpty()) {
            s = e.getClass().getSimpleName();
        }
        return s.length() > 120 ? s.substring(0, 120) + "…" : s;
    }

    /** 各模块耗时拼成一句，如 "WorkBuddy=9032ms 豆包=4211ms"。 */
    private static String durations(java.util.List<Module> mods, long[] dur) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < mods.size() && i < dur.length; i++) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(mods.get(i).name()).append('=').append(dur[i]).append("ms");
        }
        return sb.toString();
    }

    /** 性能打点写 perf.log（adb 可直接 pull，不受 logcat 缓冲被厂商日志刷掉的影响）。 */
    private static void perfLog(Context ctx, String s) {
        try {
            java.io.File dir = ctx.getExternalFilesDir(null);
            if (dir == null) {
                return;
            }
            if (!dir.exists()) {
                dir.mkdirs();
            }
            java.io.File f = new java.io.File(dir, "perf.log");
            if (f.length() > 200000) {
                f.delete();
            }
            java.io.FileOutputStream out = new java.io.FileOutputStream(f, true);
            try {
                String line = new java.text.SimpleDateFormat("MM-dd HH:mm:ss",
                        Locale.CHINA).format(new Date()) + " " + s + "\n";
                out.write(line.getBytes("UTF-8"));
                out.flush();
            } finally {
                out.close();
            }
        } catch (Throwable ignored) {
        }
    }
}
