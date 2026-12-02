package com.fz.autotask.modules.workbuddy;

import com.fz.autotask.core.Config;
import com.fz.autotask.core.Module;

import org.json.JSONArray;
import org.json.JSONObject;

/** 子任务：成长计划里的兑换 / 盲盒 / 抽奖 / 任务领奖，达到条件就自动做掉。 */
public final class GrowthModule implements Module {

    @Override
    public String id() {
        return "workbuddy-growth";
    }

    @Override
    public String name() {
        return "成长计划";
    }

    @Override
    public String description() {
        return "兑换档位 + 开盲盒 + 抽奖 + 任务领奖，次数够了自动执行";
    }

    @Override
    public String run(Config cfg) throws Exception {
        JSONArray arr = cfg.wbAccounts();
        if (arr.length() == 0) {
            throw new Exception("未配置账号");
        }
        JSONArray updated = new JSONArray();
        StringBuilder out = new StringBuilder();
        int okCount = 0;
        int failCount = 0;

        // 账号并发：每个账号的兑换/盲盒/抽奖互不依赖
        final int n = arr.length();
        final WorkBuddyAccount[] accs = new WorkBuddyAccount[n];
        for (int i = 0; i < n; i++) {
            JSONObject o = arr.optJSONObject(i);
            accs[i] = o == null ? null : WorkBuddyAccount.from(o);
        }
        final String[] lineOf = new String[n];
        Thread[] ts = new Thread[n];
        for (int i = 0; i < n; i++) {
            final int idx = i;
            ts[i] = new Thread(new Runnable() {
                @Override
                public void run() {
                    WorkBuddyAccount a = accs[idx];
                    if (a == null) {
                        return;
                    }
                    String line;
                    try {
                        if (WorkBuddyClient.needRefresh(a)) {
                            WorkBuddyClient.refresh(a);
                        }
                        line = WorkBuddyGrowth.run(a);
                        // run() 内部吞异常，鉴权失效表现为摘要里出现「未授权」：刷新 token 再跑一次
                        if (line.contains("未授权")) {
                            WorkBuddyClient.refresh(a);
                            line = WorkBuddyGrowth.run(a);
                        }
                    } catch (Throwable e) {
                        line = "失败 - " + (e.getMessage() == null
                                ? e.getClass().getSimpleName() : e.getMessage());
                    }
                    lineOf[idx] = line;
                }
            }, "wb-growth-" + i);
            ts[i].start();
        }
        for (Thread t : ts) {
            try {
                t.join();
            } catch (InterruptedException ignored) {
            }
        }

        for (int i = 0; i < n; i++) {
            WorkBuddyAccount a = accs[i];
            if (a == null) {
                continue;
            }
            String line = lineOf[i] == null ? "失败 - 未返回结果" : lineOf[i];
            if (line.startsWith("失败")) {
                failCount++;
            } else {
                okCount++;
            }
            if (out.length() > 0) {
                out.append(" | ");
            }
            out.append(a.display()).append(' ').append(line);
            updated.put(a.toJson());
        }
        cfg.saveWbAccounts(updated);

        if (failCount > 0 && okCount == 0) {
            throw new Exception(out.toString());
        }
        return out.toString();
    }
}
