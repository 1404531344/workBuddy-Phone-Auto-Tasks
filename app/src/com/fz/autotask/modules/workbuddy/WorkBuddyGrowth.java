package com.fz.autotask.modules.workbuddy;

import com.fz.autotask.core.Http;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 成长计划「动作」接口（从 web 端 GrowthI18nProvider 逐条抄来，域 = billingBase）：
 *   GET  /activity/growth/streak            → streak / makeup_cards / redemption_status.tiers[]
 *   GET  /activity/growth/redeem/summary    → 三档状态与剩余换购天数
 *   POST /activity/growth/redeem            {"tier":"7d|14d|28d","client_token":"<uuid>"}
 *   GET  /activity/growth/buddy/quota       → {affordable, balance, cost_per_open, max_open_count}
 *   POST /activity/growth/buddy/open        {"count":1}
 *   GET  /activity/growth/lottery/chances   → {balance}
 *   POST /activity/growth/lottery/draw      {"client_token":"<uuid>"}
 *   GET  /v2/activity/growth/tasks          → tasks[].{task_code,accept_status,progress:{current,target}}
 *   POST /activity/growth/tasks/accept      {"task_codes":["A","B"]}
 *   POST /activity/growth/tasks/{code}/claim {}
 *   POST /activity/growth/makeup-cards/use  {"target_date":"YYYY-MM-DD"}
 *
 * 三个动作都带次数/能量前置条件，服务端不满足时直接回 code!=0，不会扣东西。
 */
public final class WorkBuddyGrowth {

    public static final String PREFIX = "/activity/growth";
    public static final int TIMEOUT = 20000;

    /** 一次运行最多抽几次、最多开几个盲盒，防止服务端算错余额时把能量刷干。 */
    public static final int MAX_DRAW_PER_RUN = 10;
    public static final int MAX_OPEN_PER_RUN = 5;

    /** 兑换档位。 */
    public static final String TIER_7 = "7d";
    public static final String TIER_14 = "14d";
    public static final String TIER_28 = "28d";

    public static final class Tier {
        public String tier = "";
        public int days;
        public int credit;
        public int energy;
        public int cards;
        public int chances;
        public String status = "locked";
    }

    public static final class Streak {
        public int days;
        public int makeupCardBalance;
        public final List<String> makeupDates = new ArrayList<String>();
        public final List<Tier> tiers = new ArrayList<Tier>();
        public String raw = "";
    }

    public static final class Quota {
        public int affordable;
        public int balance;
        public int costPerOpen;
        public int maxOpenCount;
    }

    public static final class Task {
        public String code = "";
        public String title = "";
        public String acceptStatus = "";
        public int current;
        public int target;
    }

    private WorkBuddyGrowth() {
    }

    private static String base(WorkBuddyAccount a) {
        return WorkBuddyClient.billingBase(a.region) + PREFIX;
    }

    private static Map<String, String> headers(WorkBuddyAccount a) {
        return WorkBuddyClient.growthHeaders(a);
    }

    private static JSONObject data(Http.Resp r, String what) throws Exception {
        if (r.unauthorized()) {
            throw new WorkBuddyClient.Unauthorized(r.body);
        }
        JSONObject doc = r.json();
        int code = doc.optInt("code", -1);
        if (code == 401 || code == 403) {
            throw new WorkBuddyClient.Unauthorized(r.body);
        }
        if (code != 0 && code != 200) {
            throw new Exception(what + "失败 code=" + code + " " + doc.optString("msg"));
        }
        JSONObject d = doc.optJSONObject("data");
        return d == null ? new JSONObject() : d;
    }

    // ---------- 1. 连登 / 档位 ----------

    public static Streak streak(WorkBuddyAccount a) throws Exception {
        Http.Resp r = Http.get(base(a) + "/streak", headers(a), TIMEOUT);
        JSONObject d = data(r, "连登查询");
        Streak s = new Streak();
        s.raw = r.body;
        JSONObject st = d.optJSONObject("streak");
        if (st != null) {
            s.days = st.optInt("days", 0);
            JSONArray md = st.optJSONArray("makeup_dates");
            if (md != null) {
                for (int i = 0; i < md.length(); i++) {
                    s.makeupDates.add(md.optString(i, ""));
                }
            }
        }
        // 档位在 data.redemption_status.tiers，不在 data.streak 里（踩过一次空的坑）
        JSONObject rs = d.optJSONObject("redemption_status");
        if (rs != null) {
            JSONArray ts = rs.optJSONArray("tiers");
            for (int i = 0; ts != null && i < ts.length(); i++) {
                JSONObject o = ts.optJSONObject(i);
                if (o == null) {
                    continue;
                }
                Tier t = new Tier();
                t.tier = o.optString("tier", "");
                t.days = o.optInt("days", 0);
                t.credit = o.optInt("credit", 0);
                t.energy = o.optInt("energy", 0);
                t.cards = o.optInt("cards", 0);
                t.chances = o.optInt("chances", 0);
                String key = "tier_" + t.days + "d_status";
                t.status = rs.optString(key, "locked");
                if (!t.tier.isEmpty()) {
                    s.tiers.add(t);
                }
            }
        }
        JSONObject mc = d.optJSONObject("makeup_cards");
        if (mc != null) {
            s.makeupCardBalance = mc.optInt("balance", 0);
        }
        return s;
    }

    /** 兑换一档。成功回描述，失败抛异常（服务端 409 = 已领 / 条件不满足）。 */
    public static String redeem(WorkBuddyAccount a, String tier) throws Exception {
        String body = "{\"tier\":\"" + tier + "\",\"client_token\":\"" + UUID.randomUUID() + "\"}";
        Http.Resp r = Http.postJson(base(a) + "/redeem", headers(a), body, TIMEOUT);
        JSONObject d = data(r, "兑换");
        return "兑换 " + tier + " +" + d.optInt("credit_granted", 0) + "积分 +"
                + d.optInt("energy_granted", 0) + "能量 +" + d.optInt("chances_granted", 0) + "抽奖";
    }

    /**
     * 有可换档位就换（只换 status=available 里天数最高的那档），没有返回 null。
     * 挂在「活跃」子任务里跑：兑换门槛就是连登天数，和活跃同一本账。
     */
    public static String redeemIfAvailable(WorkBuddyAccount a) throws Exception {
        Streak s = streak(a);
        Tier best = null;
        for (Tier t : s.tiers) {
            if ("available".equals(t.status)) {
                if (best == null || t.days > best.days) {
                    best = t;
                }
            }
        }
        return best == null ? null : redeem(a, best.tier);
    }

    /** 补登：有 makeup_dates 且有补登卡时报一天。 */
    public static String useMakeupCard(WorkBuddyAccount a, String date) throws Exception {
        Http.Resp r = Http.postJson(base(a) + "/makeup-cards/use", headers(a),
                "{\"target_date\":\"" + date + "\"}", TIMEOUT);
        data(r, "补登");
        return "补登 " + date;
    }

    // ---------- 2. 盲盒 ----------

    public static Quota quota(WorkBuddyAccount a) throws Exception {
        JSONObject d = data(Http.get(base(a) + "/buddy/quota", headers(a), TIMEOUT), "盲盒额度查询");
        Quota q = new Quota();
        q.affordable = d.optInt("affordable", 0);
        q.balance = d.optInt("balance", 0);
        q.costPerOpen = d.optInt("cost_per_open", 0);
        q.maxOpenCount = d.optInt("max_open_count", 0);
        return q;
    }

    /** 开 count 个盲盒。 */
    public static String openBox(WorkBuddyAccount a, int count) throws Exception {
        Http.Resp r = Http.postJson(base(a) + "/buddy/open", headers(a),
                "{\"count\":" + count + "}", TIMEOUT);
        JSONObject d = data(r, "开盲盒");
        JSONObject buddy = d.optJSONObject("buddy");
        String name = buddy == null ? "" : buddy.optString("name", "");
        return "开盲盒 " + count + (name.isEmpty() ? "" : " → " + name);
    }

    // ---------- 3. 抽奖 ----------

    public static int chances(WorkBuddyAccount a) throws Exception {
        JSONObject d = data(Http.get(base(a) + "/lottery/chances", headers(a), TIMEOUT), "抽奖次数查询");
        return d.optInt("balance", 0);
    }

    public static String draw(WorkBuddyAccount a) throws Exception {
        Http.Resp r = Http.postJson(base(a) + "/lottery/draw", headers(a),
                "{\"client_token\":\"" + UUID.randomUUID() + "\"}", TIMEOUT);
        JSONObject d = data(r, "抽奖");
        JSONObject prize = d.optJSONObject("prize");
        if (prize == null) {
            return "抽奖 1 次";
        }
        return "抽奖 → " + prize.optString("prize_name", "");
    }

    // ---------- 4. 任务（接取 / 领奖） ----------

    public static List<Task> tasks(WorkBuddyAccount a) throws Exception {
        JSONObject d = data(Http.get(WorkBuddyClient.billingBase(a.region)
                + "/v2" + PREFIX + "/tasks", headers(a), TIMEOUT), "任务查询");
        List<Task> out = new ArrayList<Task>();
        JSONArray arr = d.optJSONArray("tasks");
        for (int i = 0; arr != null && i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) {
                continue;
            }
            Task t = new Task();
            t.code = o.optString("task_code", "");
            t.title = o.optString("title", "");
            t.acceptStatus = o.optString("accept_status", "");
            JSONObject p = o.optJSONObject("progress");
            if (p != null) {
                t.current = p.optInt("current", 0);
                t.target = p.optInt("target", 0);
            }
            if (!t.code.isEmpty()) {
                out.add(t);
            }
        }
        return out;
    }

    public static void accept(WorkBuddyAccount a, List<String> codes) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (String c : codes) {
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append('"').append(c).append('"');
        }
        Http.Resp r = Http.postJson(base(a) + "/tasks/accept", headers(a),
                "{\"task_codes\":[" + sb + "]}", TIMEOUT);
        data(r, "接取任务");
    }

    public static void claim(WorkBuddyAccount a, String code) throws Exception {
        Http.Resp r = Http.postJson(base(a) + "/tasks/" + code + "/claim", headers(a), "{}", TIMEOUT);
        data(r, "任务领奖");
    }

    // ---------- 5. 一次跑完全部动作 ----------

    /**
     * 按「补登 → 接任务/领任务 → 开盲盒 → 抽奖」的顺序跑一遍。
     * （兑换档位不在这里：门槛是连登天数，归 ActivityModule 跑。）
     * 每一步都先查前置条件，不满足就跳过；单步失败不影响后面的步骤。
     * 返回一行给通知用的摘要。
     */
    public static String run(WorkBuddyAccount a) {
        List<String> done = new ArrayList<String>();
        List<String> fail = new ArrayList<String>();

        // 5.1 补登卡：连登断了才用得上，一天一张
        try {
            Streak s = streak(a);
            if (s.makeupCardBalance > 0 && !s.makeupDates.isEmpty()) {
                String d0 = s.makeupDates.get(0);
                if (!d0.isEmpty()) {
                    done.add(useMakeupCard(a, d0));
                }
            }
        } catch (Throwable e) {
            fail.add("补登 " + msg(e));
        }

        // 5.2 任务：未接的先接，够数的领奖
        try {
            List<String> toAccept = new ArrayList<String>();
            List<String> toClaim = new ArrayList<String>();
            for (Task t : tasks(a)) {
                if ("not_accepted".equals(t.acceptStatus)) {
                    toAccept.add(t.code);
                } else if (!"claimed".equals(t.acceptStatus)
                        && t.target > 0 && t.current >= t.target) {
                    toClaim.add(t.code);
                }
            }
            if (!toAccept.isEmpty()) {
                accept(a, toAccept);
                done.add("接任务 " + toAccept.size() + " 个");
            }
            for (String c : toClaim) {
                claim(a, c);
                done.add("领任务 " + c);
            }
        } catch (Throwable e) {
            fail.add("任务 " + msg(e));
        }

        // 5.3 兑换不在这里做：兑换门槛是连登天数，归「活跃」子任务（ActivityModule）

        // 5.4 盲盒：能量够才开
        try {
            Quota q = quota(a);
            if (q.costPerOpen > 0 && q.balance >= q.costPerOpen) {
                int n = q.balance / q.costPerOpen;
                if (n > q.affordable) {
                    n = q.affordable;
                }
                if (q.maxOpenCount > 0 && n > q.maxOpenCount) {
                    n = q.maxOpenCount;
                }
                if (n > MAX_OPEN_PER_RUN) {
                    n = MAX_OPEN_PER_RUN;
                }
                if (n > 0) {
                    done.add(openBox(a, n));
                }
            }
        } catch (Throwable e) {
            fail.add("盲盒 " + msg(e));
        }

        // 5.5 抽奖：有次数就抽，最多 10 次
        try {
            int c = chances(a);
            if (c > 0) {
                int n = Math.min(c, MAX_DRAW_PER_RUN);
                for (int i = 0; i < n; i++) {
                    try {
                        done.add(draw(a));
                    } catch (Throwable e) {
                        fail.add("抽奖 " + msg(e));
                        break;
                    }
                }
            }
        } catch (Throwable e) {
            fail.add("抽奖 " + msg(e));
        }

        if (done.isEmpty() && fail.isEmpty()) {
            return "成长：条件未满足（连登不足 / 能量不足 / 无抽奖次数）";
        }
        StringBuilder sb = new StringBuilder();
        for (String s : done) {
            if (sb.length() > 0) {
                sb.append('，');
            }
            sb.append(s);
        }
        if (!fail.isEmpty()) {
            if (sb.length() > 0) {
                sb.append('，');
            }
            sb.append("失败：");
            for (int i = 0; i < fail.size(); i++) {
                if (i > 0) {
                    sb.append('；');
                }
                sb.append(fail.get(i));
            }
        }
        return "成长：" + sb;
    }

    private static String msg(Throwable e) {
        String m = e.getMessage();
        return m == null ? e.getClass().getSimpleName() : m;
    }
}
