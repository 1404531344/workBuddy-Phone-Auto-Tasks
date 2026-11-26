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
            if (seed.isEmpty()) {
                seed = cookie.length() > 16 ? cookie.substring(0, 16) : cookie;
            }
            if (cookie.isEmpty()) {
                failed++;
                append(detail, name + " 未配置 Cookie");
                continue;
            }
            try {
                DoubaoClient.Result r = DoubaoClient.checkin(cookie, seed);
                if (r.signed) {
                    signed++;
                    credit += r.credit;
                    append(detail, name + (r.credit > 0 ? " +" + r.credit + " 额度" : " 已领"));
                } else {
                    already++;
                    append(detail, name + " 今日已签");
                }
            } catch (DoubaoClient.NoTaskException e) {
                noTask++;
                append(detail, name + " 无签到活动");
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
        int total = signed + already + noTask + failed;
        sb.append(signed + already).append('/').append(total).append(" 账号");
        if (signed > 0) {
            sb.append("，新签 ").append(signed).append(" 个");
            if (credit > 0) {
                sb.append(" +").append(credit).append(" 额度");
            }
        }
        if (already > 0) {
            sb.append("，已签 ").append(already);
        }
        if (noTask > 0) {
            sb.append("，无签到活动 ").append(noTask);
        }
        if (failed > 0) {
            sb.append("，失败 ").append(failed);
        }
        if (detail.length() > 0) {
            sb.append("（").append(detail).append("）");
        }
        return sb.toString();
    }

    private static void append(StringBuilder sb, String s) {
        if (sb.length() > 0) {
            sb.append("；");
        }
        sb.append(s);
    }
}
