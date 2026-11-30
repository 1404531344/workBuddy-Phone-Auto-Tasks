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

        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) {
                continue;
            }
            WorkBuddyAccount a = WorkBuddyAccount.from(o);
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
                okCount++;
            } catch (Throwable e) {
                failCount++;
                line = "失败 - " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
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
