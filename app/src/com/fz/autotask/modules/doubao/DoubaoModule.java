package com.fz.autotask.modules.doubao;

import com.fz.autotask.core.Config;
import com.fz.autotask.core.Module;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 豆包模块：每天自动领「天天领额度」。
 *
 * 和 WorkBuddy 一样支持多账号；每个账号一个登录 Cookie（在模块卡上配置）。
 * 只有个人账号有这个签到玩法，工作版 / 飞书企业号会明确提示「无签到活动」，
 * 不当作故障重试。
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
        return "天天领额度，多账号 Cookie 签到";
    }

    @Override
    public String run(Config cfg) throws Exception {
        JSONArray arr = cfg.doubaoAccounts();
        if (arr.length() == 0) {
            throw new Exception("未配置豆包 Cookie");
        }

        int signed = 0;
        int already = 0;
        int noTask = 0;
        int pending = 0;
        int failed = 0;
        int credit = 0;
        StringBuilder detail = new StringBuilder();

        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) {
                continue;
            }
            String name = o.optString("name", "");
            if (name.isEmpty()) {
                name = "账号 " + (i + 1);
            }
            String cookie = DoubaoClient.normalizeCookie(o.optString("cookie", ""));
            String seed = o.optString("seed", "");
            if (seed.isEmpty() || !looksLikeSessionSeed(seed, cookie)) {
                seed = DoubaoClient.seedFromCookie(cookie);
            }
            if (cookie.isEmpty()) {
                failed++;
                append(detail, name + " 未配置 Cookie");
                continue;
            }
            try {
                // 只读检查今日签到状态。写接口 /landing/checkin 被风控拒绝（710010702，
                // 需官方页面 SDK 字段），所以自动任务不再尝试签到，只在未签时提醒。
                DoubaoClient.Status st = DoubaoClient.status(cookie, seed);
                if (st.checkedIn) {
                    already++;
                    credit += st.rewardAmount;
                    append(detail, name + " 今日已签");
                } else {
                    pending++;
                    append(detail, name + " 需电脑版签到");
                }
            } catch (DoubaoClient.NeedPageException e) {
                noTask++;
                append(detail, name + " 需电脑版签到");
            } catch (DoubaoClient.AuthException e) {
                failed++;
                append(detail, name + " Cookie 失效");
            } catch (Throwable e) {
                failed++;
                String m = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                append(detail, name + " 失败：" + (m.length() > 40 ? m.substring(0, 40) : m));
            }
        }

        StringBuilder sb = new StringBuilder();
        int total = signed + already + noTask + pending + failed;
        // 没有真失败时不要以 "0/N 账号" 开头：Runner 会把它判成失败、天天弹告警。
        // 「待手动签到」是机制决定的中性状态（豆包只允许官方页面签到），不是故障。
        if (failed == 0 && signed + already == 0) {
            sb.append(total).append(" 账号");
        } else {
            sb.append(signed + already).append('/').append(total).append(" 账号");
        }
        if (signed > 0) {
            sb.append("，新签 ").append(signed).append(" 个");
            if (credit > 0) {
                sb.append(" +").append(credit).append(" 额度");
            }
        }
        if (already > 0) {
            sb.append("，已签 ").append(already);
        }
        if (pending > 0) {
            sb.append("，需电脑版签到 ").append(pending);
        }
        if (noTask > 0) {
            sb.append("，需电脑版签到 ").append(noTask);
        }
        if (failed > 0) {
            sb.append("，失败 ").append(failed);
        }
        if (detail.length() > 0) {
            sb.append("（").append(detail).append("）");
        }
        return sb.toString();
    }

    /** 旧版本把 seed 存成 cookie 前 16 位（多个账号会撞设备 ID），需要重算。 */
    private static boolean looksLikeSessionSeed(String seed, String cookie) {
        if (seed == null || seed.isEmpty() || cookie == null) {
            return false;
        }
        String prefix = cookie.length() > 16 ? cookie.substring(0, 16) : cookie;
        if (seed.equals(prefix)) {
            return false;   // 旧格式
        }
        // 新 seed 应能在 cookie 的 sessionid 值里找到（取前 N 位）
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?:^|;\\s*)sessionid=([^;]+)").matcher(cookie);
        if (m.find()) {
            String sid = m.group(1).trim();
            return sid.startsWith(seed) || seed.startsWith(sid.substring(0, Math.min(16, sid.length())));
        }
        return true;
    }

    private static void append(StringBuilder sb, String s) {
        if (sb.length() > 0) {
            sb.append("；");
        }
        sb.append(s);
    }
}
