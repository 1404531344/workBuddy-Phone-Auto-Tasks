package com.fz.autotask.modules.doubao;

import com.fz.autotask.core.Http;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 豆包「天天领额度」签到客户端。
 *
 * 契约照 dsh-checkin-all 的 lib/providers/doubao.js（源自 dsh-model / CreditDaddy）：
 *   POST https://www.doubao.com/alice/ug/campaign/v3/detail/?<公共参数>   任务面板（含今天签没签）
 *   POST https://www.doubao.com/alice/ug/campaign/landing/checkin?<公共参数>  领取（服务端幂等）
 *
 * 鉴权只要 doubao.com 的登录 Cookie。只有个人账号有签到任务，
 * 工作版 / 飞书企业账号的面板里没有 daily_signin，签到会返回 710010702。
 */
public final class DoubaoClient {

    private static final String DETAIL_URL = "https://www.doubao.com/alice/ug/campaign/v3/detail/";
    private static final String CHECKIN_URL = "https://www.doubao.com/alice/ug/campaign/landing/checkin";
    private static final String CAMPAIGN_GROUP = "pc_incentive_task_mvp_v3";

    /** Cookie 失效（要重新登录复制） */
    public static final int LOGIN_INVALID = 710012001;
    /** Cookie 有效但这个账号没有签到活动（工作版 / 飞书企业号） */
    public static final int NO_ACTIVITY = 710010702;

    private static final int TIMEOUT = 20000;

    private static final String CLIENT_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) DoubaoDesktop/2.32.6 Chrome/147.0.7727.149 Safari/537.36";

    /** 鉴权失败：需要用户重新贴 Cookie。 */
    public static final class AuthException extends Exception {
        public AuthException(String m) {
            super(m);
        }
    }

    /**
     * 签到活动仅限豆包电脑版客户端参与：网页端（含 WebView）没有签到入口，
     * 直接调 landing/checkin 会返回 710010702。这不是账号没活动，也不是 cookie 失效。
     */
    public static final class NeedPageException extends Exception {
        public NeedPageException(String m) {
            super(m);
        }
    }

    public static final class Status {
        public boolean checkedIn;
        public int continuousDays;
        public int rewardAmount;
        public int totalAmount;
    }

    public static final class Result {
        public boolean signed;      // true = 本次真签到，false = 今天已签（幂等）
        public int credit;          // 本次到账额度，0 = 未知
    }

    private DoubaoClient() {
    }

    /**
     * 派生设备 ID 用的 seed：必须取 sessionid 的值，不能用 cookie 前 16 位。
     * cookie 开头常是 "i18next=zh-CN; dbx-…" 这种公共前缀，多个账号会算出相同的
     * web_id/tea_uuid，服务端判定设备冲突 → 返回 710010702「无签到活动」（其实是 SIGNIN 被拦）。
     */
    public static String seedFromCookie(String cookie) {
        if (cookie == null) {
            return "";
        }
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?:^|;\\s*)sessionid=([^;]+)").matcher(cookie);
        if (m.find()) {
            String sid = m.group(1).trim();
            return sid.length() > 16 ? sid.substring(0, 16) : sid;
        }
        return cookie.length() > 16 ? cookie.substring(0, 16) : cookie;
    }

    /** 规整用户粘贴的 Cookie：可能带 "Cookie:" 前缀、换行、分号空格。 */
    public static String normalizeCookie(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.replaceAll("(?i)^\\s*cookie\\s*:\\s*", "");
        s = s.replaceAll("[\\r\\n]+", " ");
        s = s.replaceAll("\\s*;\\s*", "; ");
        s = s.replaceAll(";\\s*$", "");
        return s.trim();
    }

    /** 固定公共参数 + 每个账号稳定的设备标识。 */
    private static String apiUrl(String base, String seed) {
        Map<String, String> p = new LinkedHashMap<String, String>();
        p.put("version_code", "20800");
        p.put("language", "zh");
        p.put("device_platform", "web");
        p.put("doubao_device_platform", "web");
        p.put("aid", "497858");
        p.put("real_aid", "497858");
        p.put("pkg_type", "release_version");
        p.put("pc_version", "2.32.6");
        p.put("doubao_pc_version", "5.72.66");
        p.put("samantha_web", "1");
        p.put("web_platform", "desktop");
        p.put("use-olympus-account", "1");
        p.put("web_tab_id", "0");
        String[] ids = deviceIdsFor(seed);
        p.put("web_id", ids[0]);
        p.put("tea_uuid", ids[1]);
        p.put("device_id", "");
        p.put("region", "");
        p.put("sys_region", "");
        StringBuilder sb = new StringBuilder(base).append('?');
        boolean first = true;
        for (Map.Entry<String, String> e : p.entrySet()) {
            if (!first) {
                sb.append('&');
            }
            first = false;
            sb.append(e.getKey()).append('=').append(enc(e.getValue()));
        }
        return sb.toString();
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s == null ? "" : s, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            return s == null ? "" : s;
        }
    }

    /**
     * 每个账号一组稳定的网页标识，由账号自己的 seed 派生（账号之间不同）。
     * 照 doubao.js 的 deviceIdsFor：sha256("doubao-dev:"+seed) 取字节按 10 取模。
     */
    private static String[] deviceIdsFor(String seed) {
        byte[] h;
        try {
            h = MessageDigest.getInstance("SHA-256").digest(("doubao-dev:" + (seed == null ? "" : seed)).getBytes("UTF-8"));
        } catch (Exception e) {
            h = new byte[16];
        }
        StringBuilder web = new StringBuilder("76");
        for (int i = 0; i < 8; i++) {
            web.append((h[i] & 0xFF) % 10);
        }
        StringBuilder tea = new StringBuilder();
        for (int i = 8; i < 16; i++) {
            tea.append((h[i] & 0xFF) % 10);
        }
        while (tea.length() < 16) {
            tea.append('7');
        }
        return new String[]{web.toString(), tea.toString()};
    }

    private static Map<String, String> headers(String cookie) {
        Map<String, String> h = new LinkedHashMap<String, String>();
        h.put("Cookie", cookie);
        h.put("Content-Type", "application/json");
        h.put("Accept", "application/json, text/plain, */*");
        h.put("Referer", "https://www.doubao.com/pc/agent-explore");
        h.put("Origin", "https://www.doubao.com");
        h.put("User-Agent", CLIENT_UA);
        return h;
    }

    private static JSONObject post(String url, String cookie, String body) throws Exception {
        Http.Resp r = Http.postJson(url, headers(cookie), body, TIMEOUT);
        if (!r.ok() && !r.unauthorized()) {
            // 非 2xx 也先试着解析 body（业务错误常在 200 里，这里兜底给个可读错误）
            if (r.body == null || r.body.trim().isEmpty()) {
                throw new Exception("豆包接口 http=" + r.status + " " + r.error);
            }
        }
        return r.json();
    }

    /** 查签到状态：Cookie 失效抛 AuthException，需官方页面签到抛 NeedPageException。 */
    public static Status status(String cookie, String seed) throws Exception {
        JSONObject doc = post(apiUrl(DETAIL_URL, seed), cookie,
                "{\"campaign_group_code\":\"" + CAMPAIGN_GROUP + "\"}");
        int code = doc.optInt("code", -1);
        if (code == LOGIN_INVALID) {
            throw new AuthException("豆包登录已过期（Cookie 失效）");
        }
        if (code == NO_ACTIVITY) {
            throw new NeedPageException("该签到活动仅限豆包电脑版参与");
        }
        if (code != 0) {
            throw new Exception("豆包任务面板异常：" + doc.optString("msg", doc.optString("message", ""))
                    + "（code " + code + "）");
        }
        JSONObject data = doc.optJSONObject("data");
        JSONArray tasks = data == null ? null : data.optJSONArray("tasks");
        JSONObject task = null;
        if (tasks != null) {
            for (int i = 0; i < tasks.length(); i++) {
                JSONObject t = tasks.optJSONObject(i);
                if (t != null && "daily_signin".equals(t.optString("task_kind"))) {
                    task = t;
                    break;
                }
            }
        }
        if (task == null) {
            throw new NeedPageException("该账号没有每日签到任务（可能不是个人版）");
        }
        JSONObject c = task.optJSONObject("daily_checkin");
        Status s = new Status();
        if (c != null) {
            s.checkedIn = c.optBoolean("checked_in_today", false);
            s.continuousDays = c.optInt("continuous_days", 0);
            JSONObject reward = c.optJSONObject("reward");
            if (reward != null) {
                s.rewardAmount = reward.optInt("reward_amount", 0);
            }
        }
        if (data != null) {
            JSONObject progress = data.optJSONObject("progress");
            if (progress != null) {
                s.totalAmount = progress.optInt("total_amount", 0);
            }
        }
        return s;
    }

    /** 签到：先查今天签没签，没签才领；服务端幂等，重复领返回 idempotent:true。 */
    public static Result checkin(String cookie, String seed) throws Exception {
        Status st = status(cookie, seed);
        if (st.checkedIn) {
            Result r = new Result();
            r.signed = false;
            return r;
        }
        JSONObject doc = post(apiUrl(CHECKIN_URL, seed), cookie,
                "{\"scene\":\"" + CAMPAIGN_GROUP + "\"}");
        int code = doc.optInt("code", -1);
        if (code == LOGIN_INVALID) {
            throw new AuthException("豆包登录已过期（Cookie 失效）");
        }
        if (code == NO_ACTIVITY) {
            throw new NeedPageException("签到仅限豆包电脑版客户端参与");
        }
        if (code != 0) {
            throw new Exception("豆包签到失败：" + doc.optString("msg", doc.optString("message", ""))
                    + "（code " + code + "）");
        }
        JSONObject d = doc.optJSONObject("data");
        Result r = new Result();
        if (d != null && d.optBoolean("idempotent", false)) {
            r.signed = false;
            return r;
        }
        r.signed = true;
        r.credit = d == null ? 0 : d.optInt("reward_amount", st.rewardAmount);
        return r;
    }
}
