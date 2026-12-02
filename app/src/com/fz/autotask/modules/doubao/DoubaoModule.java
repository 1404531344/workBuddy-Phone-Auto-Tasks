package com.fz.autotask.modules.doubao;

import com.fz.autotask.core.Config;
import com.fz.autotask.core.Module;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 豆包「天天领额度」签到模块。
 *
 * 签到接口幂等：已签到返回 idempotent=true，不会报错。
 * 每次运行直接调 checkin，签到响应里带 checked_in / continuous_days / reward_amount。
 */
public final class DoubaoModule implements Module {

    @Override
    public String id() {
        return "doubao";
    }

    @Override
    public String name() {
        return "豆包";
    }

    @Override
    public String description() {
        return "天天领额度签到，多账号，Cookie 登录";
    }

    @Override
    public String run(Config cfg) throws Exception {
        JSONArray accounts = cfg.doubaoAccounts();
        if (accounts.length() == 0) {
            return "未配置豆包账号";
        }

        // 0:00–6:59 活动服务在重算当日资格，签必然 710010702，还容易触发 checkin_bubble_throttled 节流。
        // 这段时间直接跳过，等 7 点后的那次自动运行补签。
        int hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY);
        if (hour < 7) {
            return "跳过（凌晨 0–7 点活动重算资格，签到必报 710010702，7 点后自动补签）";
        }

        int total = 0;
        int signed = 0;
        int failed = 0;
        StringBuilder details = new StringBuilder();

        for (int i = 0; i < accounts.length(); i++) {
            JSONObject o = accounts.optJSONObject(i);
            if (o == null) {
                continue;
            }
            total++;
            String name = o.optString("name", "账号" + (i + 1));
            String cookie = o.optString("cookie", "");

            if (!DoubaoClient.isValidCookie(cookie)) {
                failed++;
                appendDetail(details, name + " Cookie 无效");
                continue;
            }

            try {
                // 优先走 WebView 页面通道（带 msToken/a_bogus 签名），失败再回退裸 HTTP
                DoubaoClient.Result r = null;
                try {
                    r = DoubaoWebCheckin.checkin(cfg.context(), cookie, 25000L);
                } catch (Throwable ignored) {
                }
                if (r == null) {
                    r = DoubaoClient.checkin(cookie);
                }
                if (r.code == 0 && r.checkedIn) {
                    signed++;
                    appendDetail(details, name + " 连登" + r.continuousDays + "天");
                    // 记下连登天数，账号页不用再等用户手动签到也能显示
                    cfg.saveDoubaoStat(com.fz.autotask.core.Config.doubaoSessionId(cookie),
                            new String[]{String.valueOf(r.continuousDays), "", r.checkinDate,
                                    "1", String.valueOf(r.rewardAmount)});
                } else {
                    failed++;
                    appendDetail(details, name + " " + r.msg);
                }
            } catch (Exception e) {
                failed++;
                appendDetail(details, name + " " + e.getMessage());
            }
        }

        if (total == 0) {
            return "未配置豆包账号";
        }

        StringBuilder sb = new StringBuilder();
        if (failed == 0) {
            // 全部成功
            sb.append(signed).append("/").append(total).append(" 账号已签到");
        } else {
            sb.append(signed).append("/").append(total).append(" 账号");
            if (failed > 0) {
                sb.append("，失败 ").append(failed);
            }
        }
        if (details.length() > 0) {
            sb.append("（").append(details).append("）");
        }
        return sb.toString();
    }

    private static void appendDetail(StringBuilder sb, String text) {
        if (sb.length() > 0) {
            sb.append("；");
        }
        sb.append(text);
    }
}
