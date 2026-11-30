package com.fz.autotask.modules.doubao;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;

/**
 * 豆包「天天领额度」签到客户端。
 *
 * 签到接口：POST /alice/ug/campaign/landing/checkin
 * 必需参数：runtime_version、pc_version（缺任何一个都返回 710010702）
 * 签到接口幂等：重复签到返回 idempotent=true，不会报错。
 * 签到响应里直接带 checked_in / continuous_days / reward_amount，不需要额外查状态。
 */
public final class DoubaoClient {

    /** 签到接口必需的最小参数集（实测逐项验证，缺 runtime_version 或 pc_version 必失败）。 */
    private static final String PARAMS =
            "version_code=20800&language=zh&device_platform=web" +
            "&doubao_device_platform=desktop&aid=582478&samantha_web=1" +
            "&web_platform=desktop&use-olympus-account=1" +
            "&runtime_version=3.47.4&pc_version=2.38.16";

    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/147.0.0.0 Safari/537.36";

    /** 签到结果。 */
    public static class Result {
        public int code;           // 0=成功，其他=失败
        public String msg;         // 失败原因
        public boolean checkedIn;  // 是否已签到
        public int continuousDays; // 连登天数
        public int rewardAmount;   // 本次奖励额度
        public boolean idempotent; // 是否幂等（重复签到）
        public String checkinDate; // 签到日期
        public String raw;         // 原始响应

        @Override
        public String toString() {
            if (code != 0) {
                return "失败(" + code + "): " + msg;
            }
            return "已签到 连登" + continuousDays + "天 本次奖励" + rewardAmount
                    + (idempotent ? "（重复签到）" : "");
        }
    }

    /**
     * 签到（幂等）。已签到返回 idempotent=true，未签到则签到成功。
     *
     * @param cookie 完整的豆包 Cookie（含 sessionid）
     * @return 签到结果
     */
    public static Result checkin(String cookie) throws Exception {
        String url = "https://www.doubao.com/alice/ug/campaign/landing/checkin?" + PARAMS;
        String body = "{\"scene\":\"pc_incentive_task_mvp_v3\"}";
        String resp = post(url, cookie, body);
        return parseResult(resp);
    }

    /** 当前账号真实昵称；失败返回空串，由调用方保留原昵称。 */
    public static String fetchNickname(String cookie) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(
                    "https://www.doubao.com/passport/account/info/v2/").openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(15000);
            conn.setRequestProperty("Cookie", normalizeCookie(cookie));
            conn.setRequestProperty("User-Agent", UA);
            conn.setRequestProperty("Referer", "https://www.doubao.com/");
            conn.setRequestProperty("Accept", "application/json, text/plain, */*");
            String text = readAll(conn.getInputStream());
            org.json.JSONObject response = new org.json.JSONObject(text);
            if (response.optInt("code", 0) != 0) return "";
            org.json.JSONObject data = response.optJSONObject("data");
            if (data == null) return "";
            String name = data.optString("name", "").trim();
            if (name.isEmpty()) name = data.optString("screen_name", "").trim();
            return name;
        } catch (Exception e) {
            return "";
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /**
     * 当前会员可用额度。签到响应的 reward_amount 只是本次奖励，旧积分接口也不是此余额。
     * 失败返回 -1；0 是有效余额，不能按失败处理。
     */
    public static long availableCredit(String cookie) {
        try {
            String body = post("https://www.doubao.com"
                            + "/alice/commerce/sale/subscription/quota/summary/?" + PARAMS,
                    cookie, "{\"product_line\":\"membership\"}", true);
            org.json.JSONObject response = new org.json.JSONObject(body);
            if (response.optInt("code", -1) != 0) return -1;
            org.json.JSONObject data = response.optJSONObject("data");
            if (data == null || !data.has("quota_remaining_amount")) return -1;
            String value = data.optString("quota_remaining_amount", "")
                    .replaceAll("[^0-9]", "");
            return value.isEmpty() ? -1 : Long.parseLong(value);
        } catch (Exception e) {
            return -1;
        }
    }

    /**
     * 清理 Cookie：去掉首尾空白和换行，并按字段名去重。
     * WebView 多账号登录后可能返回多个同名 sessionid；首值才是当前选中的账号，
     * 末值会串到另一账号，必须保留首值。
     */
    public static String normalizeCookie(String raw) {
        if (raw == null) return "";
        java.util.LinkedHashMap<String, String> values = new java.util.LinkedHashMap<>();
        for (String part : raw.trim().replaceAll("[\\r\\n]+", " ").split(";")) {
            String item = part.trim();
            int eq = item.indexOf('=');
            if (eq <= 0) continue;
            String name = item.substring(0, eq).trim();
            if (!name.isEmpty() && !values.containsKey(name)) {
                values.put(name, item.substring(eq + 1).trim());
            }
        }
        StringBuilder out = new StringBuilder();
        for (java.util.Map.Entry<String, String> entry : values.entrySet()) {
            if (out.length() > 0) out.append("; ");
            out.append(entry.getKey()).append('=').append(entry.getValue());
        }
        return out.toString();
    }

    /** 从 Cookie 中提取 sessionid 值。 */
    public static String extractSessionId(String cookie) {
        for (String part : cookie.split(";")) {
            String p = part.trim();
            if (p.startsWith("sessionid=")) {
                return p.substring("sessionid=".length()).trim();
            }
        }
        return "";
    }

    /** 从 Cookie 的 sessionid 派生稳定的 seed（用于设备标识，避免多账号撞 ID）。 */
    public static String seedFromCookie(String cookie) {
        String sid = extractSessionId(cookie);
        if (sid.isEmpty()) {
            // 降级：用 cookie 前 32 位
            return cookie.length() > 32 ? cookie.substring(0, 32) : cookie;
        }
        return sid;
    }

    /** 检查 Cookie 是否有效（含 sessionid 且非空）。 */
    public static boolean isValidCookie(String cookie) {
        return cookie != null && !cookie.isEmpty() && !extractSessionId(cookie).isEmpty();
    }

    // ---------- 内部 ----------

    private static String post(String urlStr, String cookie, String body) throws Exception {
        return post(urlStr, cookie, body, false);
    }

    private static String post(String urlStr, String cookie, String body, boolean agwStringMode)
            throws Exception {
        URL url = new URL(urlStr);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        try {
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(15000);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Cookie", normalizeCookie(cookie));
            conn.setRequestProperty("User-Agent", agwStringMode ? UA : UA);
            conn.setRequestProperty("Origin", "https://www.doubao.com");
            conn.setRequestProperty("Referer", "https://www.doubao.com/");
            if (agwStringMode) conn.setRequestProperty("Agw-Js-Conv", "str");
            conn.setDoOutput(true);

            OutputStream os = conn.getOutputStream();
            os.write(body.getBytes("UTF-8"));
            os.flush();
            os.close();

            int code = conn.getResponseCode();
            BufferedReader br = new BufferedReader(new InputStreamReader(
                    code >= 400 ? conn.getErrorStream() : conn.getInputStream(), "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line);
            }
            br.close();
            return sb.toString();
        } finally {
            conn.disconnect();
        }
    }

    private static String readAll(java.io.InputStream input) throws Exception {
        BufferedReader br = new BufferedReader(new InputStreamReader(input, "UTF-8"));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = br.readLine()) != null) sb.append(line);
        br.close();
        return sb.toString();
    }

    /** 供 WebView 通道复用同一套解析逻辑。 */
    public static Result parse(String json) {
        return parseResult(json);
    }

    private static Result parseResult(String json) {
        Result r = new Result();
        r.raw = json;
        try {
            // 简单 JSON 解析（不依赖第三方库）
            r.code = extractInt(json, "code", -1);
            r.msg = extractString(json, "msg", "");
            // 710010702 是服务端通用拒绝（风控/参数变更/活动未开），不是 Cookie 问题
            if (r.code == 710010702) {
                r.msg = "服务端拒绝(710010702)";
            }
            if (r.code == 0) {
                r.checkedIn = extractBool(json, "checked_in", false);
                r.continuousDays = extractInt(json, "continuous_days", 0);
                r.rewardAmount = extractInt(json, "reward_amount", 0);
                r.idempotent = extractBool(json, "idempotent", false);
                r.checkinDate = extractString(json, "checkin_date", "");
            }
        } catch (Exception e) {
            r.code = -1;
            r.msg = "解析失败: " + e.getMessage();
        }
        return r;
    }

    private static int extractInt(String json, String key, int def) {
        String pattern = "\"" + key + "\":";
        int idx = json.indexOf(pattern);
        if (idx < 0) return def;
        idx += pattern.length();
        // 跳过空白
        while (idx < json.length() && json.charAt(idx) == ' ') idx++;
        StringBuilder sb = new StringBuilder();
        while (idx < json.length() && (Character.isDigit(json.charAt(idx)) || json.charAt(idx) == '-')) {
            sb.append(json.charAt(idx));
            idx++;
        }
        try {
            return Integer.parseInt(sb.toString());
        } catch (Exception e) {
            return def;
        }
    }

    private static boolean extractBool(String json, String key, boolean def) {
        String pattern = "\"" + key + "\":";
        int idx = json.indexOf(pattern);
        if (idx < 0) return def;
        idx += pattern.length();
        while (idx < json.length() && json.charAt(idx) == ' ') idx++;
        if (idx + 4 <= json.length() && json.substring(idx, idx + 4).equals("true")) return true;
        if (idx + 5 <= json.length() && json.substring(idx, idx + 5).equals("false")) return false;
        return def;
    }

    private static String extractString(String json, String key, String def) {
        String pattern = "\"" + key + "\":\"";
        int idx = json.indexOf(pattern);
        if (idx < 0) return def;
        idx += pattern.length();
        StringBuilder sb = new StringBuilder();
        while (idx < json.length() && json.charAt(idx) != '"') {
            sb.append(json.charAt(idx));
            idx++;
        }
        return sb.toString();
    }

    private DoubaoClient() {
    }
}
