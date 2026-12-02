package com.fz.autotask.modules.workbuddy;

import com.fz.autotask.core.Config;
import com.fz.autotask.core.Module;

import org.json.JSONArray;
import org.json.JSONObject;

/** 模块 1：WorkBuddy / CodeBuddy 每日自动签到（支持多账号）。 */
public final class WorkBuddyModule implements Module {

    @Override
    public String id() {
        return "workbuddy-checkin";
    }

    @Override
    public String name() {
        return "WorkBuddy 模块";
    }

    @Override
    public String description() {
        return "签到 + 旅行 + 活跃，多账号，token 过期自动刷新";
    }

    @Override
    public String run(Config cfg) throws Exception {
        JSONArray arr = cfg.wbAccounts();
        if (arr.length() == 0) {
            throw new Exception("未配置账号");
        }

        int ok = 0;
        int signed = 0;
        int already = 0;
        int credits = 0;
        StringBuilder err = new StringBuilder();

        JSONArray updated = new JSONArray();

        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) {
                continue;
            }
            WorkBuddyAccount a = WorkBuddyAccount.from(o);
            try {
                if (WorkBuddyClient.needRefresh(a)) {
                    WorkBuddyClient.refresh(a);
                }
                WorkBuddyClient.CheckinState st;
                try {
                    st = WorkBuddyClient.status(a);
                } catch (WorkBuddyClient.Unauthorized ue) {
                    WorkBuddyClient.refresh(a);
                    st = WorkBuddyClient.status(a);
                }

                if (st.checkedIn) {
                    already++;
                    ok++;
                } else {
                    String msg;
                    try {
                        msg = WorkBuddyClient.checkin(a);
                    } catch (WorkBuddyClient.Unauthorized ue) {
                        WorkBuddyClient.refresh(a);
                        msg = WorkBuddyClient.checkin(a);
                    }
                    if (msg.contains("已签到")) {
                        already++;
                    } else {
                        signed++;
                    }
                    credits += st.dailyCredit;
                    ok++;
                }
            } catch (Throwable e) {
                String m = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                if (err.length() > 0) {
                    err.append("；");
                }
                err.append(a.display()).append(' ').append(m);
            }
            updated.put(a.toJson());
        }

        // token 变了就写回（刷新后的新 token）
        cfg.saveWbAccounts(updated);

        StringBuilder sb = new StringBuilder();
        sb.append(ok).append('/').append(arr.length()).append(" 账号");
        if (signed > 0) {
            sb.append("，新签 ").append(signed).append(" 个 +").append(credits);
        } else if (already > 0) {
            sb.append("，均已签");
        }
        if (err.length() > 0) {
            sb.append("，失败：").append(err);
        }

        // 旅行 / 活跃 / 成长是同一模块的子任务：并发跑，合成一行，通知里不出现「两个模块」。
        // 三者互不依赖（旅行看旅行状态、活跃发上报、成长看连登/能量），串行只是白白相加耗时。
        final Config fcfg = cfg;
        final String[] subOut = new String[3];
        Thread[] subs = new Thread[3];
        subs[0] = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    subOut[0] = new TravelModule().run(fcfg);
                } catch (Throwable e) {
                    subOut[0] = "ERR " + msg(e);
                }
            }
        }, "wb-sub-travel");
        subs[1] = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    subOut[1] = new ActivityModule().run(fcfg);
                } catch (Throwable e) {
                    subOut[1] = "ERR " + msg(e);
                }
            }
        }, "wb-sub-active");
        subs[2] = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    subOut[2] = new GrowthModule().run(fcfg);
                } catch (Throwable e) {
                    subOut[2] = "ERR " + msg(e);
                }
            }
        }, "wb-sub-growth");
        for (Thread t : subs) {
            t.start();
        }
        for (Thread t : subs) {
            try {
                t.join();
            } catch (InterruptedException ignored) {
            }
        }

        sb.append(subLine("旅行", subOut[0]));
        sb.append(subLine("活跃", subOut[1]));
        if (subOut[2] != null && !subOut[2].isEmpty()) {
            if (subOut[2].startsWith("ERR ")) {
                sb.append("；成长失败：").append(subOut[2].substring(4));
            } else {
                sb.append("；").append(subOut[2]);
            }
        }
        return sb.toString();
    }

    private static String msg(Throwable e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }

    /** "；旅行：xxx" / "；旅行失败：xxx"，空结果不追加。 */
    private static String subLine(String name, String v) {
        if (v == null || v.isEmpty()) {
            return "";
        }
        if (v.startsWith("ERR ")) {
            return "；" + name + "失败：" + v.substring(4);
        }
        return "；" + name + "：" + v;
    }
}
