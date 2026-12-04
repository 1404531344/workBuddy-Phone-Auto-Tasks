package com.fz.autotask.core;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

/** 配置读写（SharedPreferences 是私有目录，root 才能看）。 */
public final class Config {

    public static final String SP = "autotask";

    public static final String K_TIME = "time";            // "04:00"
    public static final String K_ENABLED = "enabled";      // JSONArray of module id
    public static final String K_LAST = "last_result";     // String
    public static final String K_LAST_AT = "last_at";      // long
    public static final String K_WB_ACCOUNTS = "wb_accounts"; // JSONArray
    public static final String K_WB_BACKUP = "wb_accounts_backup"; // 账号数组的副本，主数据坏了自动回退
    public static final String K_PENDING = "pending_state";
    public static final String K_IMPORT_STAMP = "import_stamp"; // import.json 的长度:修改时间
    public static final String K_TRAVEL_NEXT = "travel_next"; // 下一次旅行到点的 epoch 秒
    public static final String K_NEXT_RUN = "next_run_at";
    public static final String K_REPORT_COUNT = "activity_report_count"; // 每次活跃上报的条数
    public static final String K_TIMES_MIGRATED = "times_migrated"; // 单时段 → 多时段的一次性迁移标记
    public static final String K_DONE_SLOT = "done_slot"; // 最近一次「已跑过」的时段，如 2026-11-22 00:00
    public static final String K_DOUBAO_ACCOUNTS = "doubao_accounts"; // 豆包 Cookie 数组 [{name,cookie}]
    public static final String K_DOUBAO_STAT = "doubao_sign_cache"; // 按 sessionid 存上次签到结果 {days,credit,date,signed,reward}
    public static final String K_MODULE_SLOTS = "module_slots"; // 各模块的签到点 {id: "09:00,21:00"}，没有=全部时段
    public static final String K_MODULE_DONE = "module_done";   // 各模块最近一次签成功的日期 {id: "2026-12-03"}
    public static final String K_MODULE_FAIL = "module_fail";   // 各模块当天自动跑失败次数 {id: {d:"yyyy-MM-dd", n:2}}

    public static final String K_AUTO = "auto_on";           // 是否开启「每天自动运行」，默认关
    public static final String K_SELFTEST_AT = "selftest_at";     // 自检闹钟计划时间
    public static final String K_SELFTEST_FIRED = "selftest_fired"; // 自检实际触发时间

    private final SharedPreferences sp;
    private final Context ctx;

    public Config(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.sp = ctx.getApplicationContext().getSharedPreferences(SP, Context.MODE_PRIVATE);
    }

    /** 模块里需要建 WebView 时用（豆包签到走页面通道）。 */
    public Context context() {
        return ctx;
    }

    /** 下一次旅行到点时间（epoch 秒），0 = 不需要回访。 */
    public long travelNextAt() {
        return sp.getLong(K_TRAVEL_NEXT, 0L);
    }

    public void setTravelNextAt(long sec) {
        sp.edit().putLong(K_TRAVEL_NEXT, sec).apply();
    }
    /** 自动任务开关（默认关：只手动点）。 */
    public boolean autoOn() {
        return sp.getBoolean(K_AUTO, false);
    }

    public void setAutoOn(boolean on) {
        sp.edit().putBoolean(K_AUTO, on).apply();
    }

    public long selfTestAt() {
        return sp.getLong(K_SELFTEST_AT, 0L);
    }

    public void setSelfTestAt(long ms) {
        sp.edit().putLong(K_SELFTEST_AT, ms).apply();
    }

    public long selfTestFired() {
        return sp.getLong(K_SELFTEST_FIRED, 0L);
    }

    public void setSelfTestFired(long ms) {
        sp.edit().putLong(K_SELFTEST_FIRED, ms).apply();
    }

    public String time() {
        java.util.List<String> list = times();
        return list.isEmpty() ? "04:00" : list.get(0);
    }

    /**
     * 每天的运行时刻表，可多个（对齐 BuddySwitch 的 09:00 / 21:00 双时段）。
     * 存量数据是单个 "04:00"，一样能读。
     */
    public java.util.List<String> times() {
        java.util.ArrayList<String> out = new java.util.ArrayList<>();
        String raw = sp.getString(K_TIME, "04:00");
        if (raw != null) {
            for (String p : raw.split("[,，;；\\s]+")) {
                String v = p.trim();
                if (!v.isEmpty() && !out.contains(v)) {
                    out.add(v);
                }
            }
        }
        if (out.isEmpty()) {
            out.add("04:00");
        }
        return out;
    }

    public void setTimes(java.util.List<String> list) {
        java.util.ArrayList<String> clean = new java.util.ArrayList<>();
        for (String s : list) {
            String v = s == null ? "" : s.trim();
            if (!v.isEmpty() && !clean.contains(v)) {
                clean.add(v);
            }
        }
        sp.edit().putString(K_TIME, android.text.TextUtils.join(",", clean)).apply();
    }

    public void setTime(String t) {
        sp.edit().putString(K_TIME, t).apply();
    }

    /** 每次活跃上报连发几条（BuddySwitch 的 activity_report_count，默认 5）。 */
    public int reportCount() {
        int n = sp.getInt(K_REPORT_COUNT, 3);
        return n < 1 ? 1 : Math.min(n, 20);
    }

    public void setReportCount(int n) {
        sp.edit().putInt(K_REPORT_COUNT, n).apply();
    }

    /** 模块的签到点（"09:00,21:00"）；null = 全部时段都跑。 */
    public String[] moduleSlots(String id) {
        try {
            JSONObject all = new JSONObject(sp.getString(K_MODULE_SLOTS, "{}"));
            String raw = all.optString(id, "");
            if (raw.isEmpty()) {
                // 豆包只有 9 点后签得动（0–9 点活动重算资格，必报 710010702），默认就不排 0 点
                return "doubao".equals(id) ? doubaoDefaultSlots() : null;
            }
            if ("all".equals(raw)) {
                return null;
            }
            return raw.split(",");
        } catch (Exception e) {
            return null;
        }
    }

    /** 豆包默认签到点 = 配置里 9 点及以后的时段；一个都没有就退回全部。 */
    private String[] doubaoDefaultSlots() {
        java.util.List<String> out = new java.util.ArrayList<String>();
        for (String t : times()) {
            int c = t.indexOf(':');
            int h = c > 0 ? Integer.parseInt(t.substring(0, c)) : 0;
            if (h >= 9) {
                out.add(t);
            }
        }
        return out.isEmpty() ? null : out.toArray(new String[0]);
    }

    /** slots 覆盖全部时段时存 "all"（表示不限制），否则存具体时段。 */
    public void setModuleSlots(String id, java.util.List<String> slots, java.util.List<String> allTimes) {
        try {
            JSONObject all = new JSONObject(sp.getString(K_MODULE_SLOTS, "{}"));
            if (slots == null || slots.isEmpty()) {
                all.remove(id);
            } else if (allTimes != null && slots.size() >= allTimes.size()) {
                all.put(id, "all");
            } else {
                all.put(id, android.text.TextUtils.join(",", slots));
            }
            sp.edit().putString(K_MODULE_SLOTS, all.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    /** 这个模块今天是否已经签成功过（自动任务用它避免同一模块一天跑好几遍）。 */
    public boolean moduleDoneToday(String id) {
        try {
            JSONObject all = new JSONObject(sp.getString(K_MODULE_DONE, "{}"));
            return today().equals(all.optString(id, ""));
        } catch (Exception e) {
            return false;
        }
    }

    public void markModuleDone(String id) {
        try {
            JSONObject all = new JSONObject(sp.getString(K_MODULE_DONE, "{}"));
            all.put(id, today());
            sp.edit().putString(K_MODULE_DONE, all.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    /** 这个模块今天自动跑失败了几次（成功一次就清零，跨天自动归零）。 */
    public int moduleFailCount(String id) {
        try {
            JSONObject all = new JSONObject(sp.getString(K_MODULE_FAIL, "{}"));
            JSONObject o = all.optJSONObject(id);
            if (o == null || !today().equals(o.optString("d", ""))) {
                return 0;
            }
            return o.optInt("n", 0);
        } catch (Exception e) {
            return 0;
        }
    }

    /** 记一次失败；到上限后当天不再自动重试，避免一直补签刷屏。 */
    public void bumpModuleFail(String id) {
        try {
            JSONObject all = new JSONObject(sp.getString(K_MODULE_FAIL, "{}"));
            JSONObject o = all.optJSONObject(id);
            int n = 0;
            if (o != null && today().equals(o.optString("d", ""))) {
                n = o.optInt("n", 0);
            }
            o = new JSONObject();
            o.put("d", today());
            o.put("n", n + 1);
            all.put(id, o);
            sp.edit().putString(K_MODULE_FAIL, all.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    public void clearModuleFail(String id) {
        try {
            JSONObject all = new JSONObject(sp.getString(K_MODULE_FAIL, "{}"));
            all.remove(id);
            sp.edit().putString(K_MODULE_FAIL, all.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    public static String today() {
        return new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.CHINA)
                .format(new java.util.Date());
    }

    public boolean timesMigrated() {
        return sp.getBoolean(K_TIMES_MIGRATED, false);
    }

    public void setTimesMigrated(boolean v) {
        sp.edit().putBoolean(K_TIMES_MIGRATED, v).apply();
    }

    /** 最近一次真正跑完的时段（"yyyy-MM-dd HH:mm"），用来判断有没有漏跑。 */
    public String doneSlot() {
        String s = sp.getString(K_DONE_SLOT, "");
        return s == null ? "" : s;
    }

    public void setDoneSlot(String slot) {
        sp.edit().putString(K_DONE_SLOT, slot == null ? "" : slot).apply();
    }

    public boolean isEnabled(String moduleId) {
        JSONArray a = enabledArray();
        for (int i = 0; i < a.length(); i++) {
            if (moduleId.equals(a.optString(i))) {
                return true;
            }
        }
        return false;
    }

    public void setEnabled(String moduleId, boolean on) {
        JSONArray a = enabledArray();
        JSONArray out = new JSONArray();
        boolean has = false;
        for (int i = 0; i < a.length(); i++) {
            String id = a.optString(i);
            if (moduleId.equals(id)) {
                has = true;
                if (on) {
                    out.put(id);
                }
            } else {
                out.put(id);
            }
        }
        if (on && !has) {
            out.put(moduleId);
        }
        sp.edit().putString(K_ENABLED, out.toString()).apply();
    }

    private JSONArray enabledArray() {
        try {
            return new JSONArray(sp.getString(K_ENABLED, "[]"));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    public String lastResult() {
        return sp.getString(K_LAST, "");
    }

    public long lastAt() {
        return sp.getLong(K_LAST_AT, 0L);
    }

    public void setLast(String text) {
        sp.edit().putString(K_LAST, text).putLong(K_LAST_AT, System.currentTimeMillis()).apply();
    }

    /** 正在等浏览器授权的 OAuth state（登录回来之后靠它把 token 取回来）。 */
    public String pendingState() {
        String s = sp.getString(K_PENDING, "");
        return s == null ? "" : s;
    }

    /** 最近几次授权的 state（最多 3 个）：浏览器可能停在旧页面，登录完成的是旧 state。 */
    public java.util.List<String> pendingStates() {
        java.util.ArrayList<String> out = new java.util.ArrayList<>();
        String s = sp.getString(K_PENDING, "");
        if (s == null) {
            return out;
        }
        for (String p : s.split(",")) {
            String v = p.trim();
            if (!v.isEmpty() && !out.contains(v)) {
                out.add(v);
            }
        }
        return out;
    }

    /** 追加一个 state，保留最近 3 个。 */
    public void addPendingState(String state) {
        if (state == null || state.isEmpty()) {
            return;
        }
        java.util.List<String> cur = pendingStates();
        cur.remove(state);
        cur.add(0, state);
        while (cur.size() > 3) {
            cur.remove(cur.size() - 1);
        }
        sp.edit().putString(K_PENDING, android.text.TextUtils.join(",", cur)).apply();
    }

    /** 只清掉指定 state（登录成功后）。 */
    public void removePendingState(String state) {
        java.util.List<String> cur = pendingStates();
        cur.remove(state);
        sp.edit().putString(K_PENDING, android.text.TextUtils.join(",", cur)).apply();
    }
    public void setPendingState(String s) {
        sp.edit().putString(K_PENDING, s == null ? "" : s).apply();
    }

    /** 清空所有授权的 state（应用内 WebView 登录不再需要它，也顺手清掉历史遗留的）。 */
    public void clearPendingStates() {
        sp.edit().putString(K_PENDING, "").apply();
    }
    public JSONArray wbAccounts() {
        String s = sp.getString(K_WB_ACCOUNTS, "[]");
        try {
            return new JSONArray(s);
        } catch (Exception e) {
            // 主数据损坏/被清空 → 回退到副本，避免"账号凭空消失"
            try {
                JSONArray b = new JSONArray(sp.getString(K_WB_BACKUP, "[]"));
                sp.edit().putString(K_WB_ACCOUNTS, b.toString()).apply();
                return b;
            } catch (Exception e2) {
                return new JSONArray();
            }
        }
    }
    /** 首页被「删除」掉的模块 id（不删数据，只是不在首页显示，可再从「添加模块」加回）。 */
    public java.util.Set<String> hiddenModules() {
        java.util.Set<String> out = new java.util.HashSet<>();
        String s = sp.getString("modules_hidden", "[]");
        try {
            JSONArray a = new JSONArray(s);
            for (int i = 0; i < a.length(); i++) {
                out.add(a.optString(i));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    public void setHiddenModules(java.util.Set<String> ids) {
        JSONArray a = new JSONArray();
        for (String id : ids) {
            a.put(id);
        }
        sp.edit().putString("modules_hidden", a.toString()).apply();
    }
    /**
     * 落库：按 uid 去重，且与当前已存账号合并。
     *
     * 手动一键签到和定时自动任务可能同时跑，两边各自把全量账号数组写回来；
     * 如果只写自己的副本，后写者会把先写者刚刷新的新 token 覆盖掉。
     * 这里以 uid 为键合并：传入的对象字段优先（它通常是刚刷新过 token 的），
     * 传入没有的账号保留库里的，保证并发下不丢账号、不回退 token。
     */
    public void saveWbAccounts(JSONArray arr) {
        java.util.LinkedHashMap<String, JSONObject> byUid = new java.util.LinkedHashMap<>();
        // 先放库里现有的，再用传入的覆盖 → 传入的优先
        JSONArray cur = wbAccounts();
        for (int i = 0; i < cur.length(); i++) {
            JSONObject o = cur.optJSONObject(i);
            if (o != null) {
                String uid = o.optString("uid", "");
                if (!uid.isEmpty() && !"null".equals(uid)) {
                    byUid.put(uid, o);
                }
            }
        }
        JSONArray in = dedupeByUid(arr);
        for (int i = 0; i < in.length(); i++) {
            JSONObject o = in.optJSONObject(i);
            if (o != null) {
                String uid = o.optString("uid", "");
                if (uid.isEmpty() || "null".equals(uid)) {
                    byUid.put("__noud_" + i, o);
                } else {
                    JSONObject old = byUid.get(uid);
                    // 传入的是旧快照（比如签到线程开跑时拍的），库里已经换上新 token 了：
                    // 只把非凭据字段（备注名）并过去，凭据保持库里的，否则刚登录的 token 会被写回去
                    if (old != null && tokenIat(old) > tokenIat(o)) {
                        String label = o.optString("label", "");
                        if (!label.isEmpty() && !"null".equals(label)
                                && !label.equals(old.optString("label", ""))) {
                            try {
                                old.put("label", label);
                            } catch (Exception ignored) {
                            }
                        }
                        byUid.put(uid, old);
                    } else {
                        byUid.put(uid, o);
                    }
                }
            }
        }
        JSONArray merged = new JSONArray();
        for (JSONObject o : byUid.values()) {
            merged.put(o);
        }
        writeWbAccounts(merged);
    }

    /** 整表覆盖写（不合并）。删除 / 清空这类「少一条就是少一条」的场景必须用它。 */
    public void writeWbAccounts(JSONArray arr) {
        String s = arr == null ? "[]" : arr.toString();
        sp.edit()
                .putString(K_WB_ACCOUNTS, s)
                .putString(K_WB_BACKUP, s)
                .apply();
    }

    /**
     * 按 uid 精确删除。
     *
     * 不能复用 saveWbAccounts：那个方法为了并发安全会把库里现有的账号并回来，
     * 删除时传进去的数组本来就不含要删的账号，合并一过又原样加回来了 —— 这就是
     * 「勾了账号点删除，提示已删除，列表里还在」的原因。
     */
    public int removeWbAccounts(java.util.Collection<String> uids) {
        if (uids == null || uids.isEmpty()) {
            return 0;
        }
        java.util.HashSet<String> del = new java.util.HashSet<String>(uids);
        JSONArray cur = wbAccounts();
        JSONArray out = new JSONArray();
        int removed = 0;
        for (int i = 0; i < cur.length(); i++) {
            JSONObject o = cur.optJSONObject(i);
            if (o == null) {
                continue;
            }
            String uid = o.optString("uid", "");
            if (del.contains(uid)) {
                removed++;
            } else {
                out.put(o);
            }
        }
        if (removed > 0) {
            writeWbAccounts(out);
        }
        return removed;
    }

    /** JWT 的 iat（签发时间，秒）；取不到返回 -1。用来判断两个 token 谁更新。 */
    private static long tokenIat(JSONObject o) {
        if (o == null) {
            return -1L;
        }
        String at = o.optString("accessToken", "");
        if (at == null || at.isEmpty() || "null".equals(at)) {
            return -1L;
        }
        try {
            int a = at.indexOf('.');
            int b = at.indexOf('.', a + 1);
            if (a < 0 || b < 0) {
                return -1L;
            }
            byte[] raw = android.util.Base64.decode(at.substring(a + 1, b),
                    android.util.Base64.URL_SAFE | android.util.Base64.NO_PADDING | android.util.Base64.NO_WRAP);
            JSONObject p = new JSONObject(new String(raw, "UTF-8"));
            return p.optLong("iat", -1L);
        } catch (Throwable t) {
            return -1L;
        }
    }

    private static JSONArray dedupeByUid(JSONArray arr) {
        if (arr == null) {
            return new JSONArray();
        }
        java.util.LinkedHashMap<String, JSONObject> byUid = new java.util.LinkedHashMap<>();
        JSONArray noUid = new JSONArray();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) {
                continue;
            }
            String uid = o.optString("uid", "");
            if (uid.isEmpty() || "null".equals(uid)) {
                noUid.put(o);
            } else {
                byUid.remove(uid);       // 靠后的覆盖靠前的
                byUid.put(uid, o);
            }
        }
        JSONArray out = new JSONArray();
        for (JSONObject o : byUid.values()) {
            out.put(o);
        }
        for (int i = 0; i < noUid.length(); i++) {
            out.put(noUid.optJSONObject(i));
        }
        return out;
    }
    public String importStamp() {
        return sp.getString(K_IMPORT_STAMP, "");
    }

    public void setImportStamp(String s) {
        sp.edit().putString(K_IMPORT_STAMP, s).apply();
    }

    public long importAt() {
        return sp.getLong("import_at", 0L);
    }

    public void setImportAt(long t) {
        sp.edit().putLong("import_at", t).apply();
    }

    /** 找到 uid 对应账号的下标，-1 = 没有。 */    public int indexOfAccount(String uid) {
        JSONArray a = wbAccounts();
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o != null && uid.equals(o.optString("uid"))) {
                return i;
            }
        }
        return -1;
    }
    /** 下一次计划运行的时间（ms）。用来判断"到点了却没跑"，即被系统拦了。 */
    public long nextRunAt() {
        return sp.getLong(K_NEXT_RUN, 0L);
    }

    public void setNextRunAt(long ms) {
        sp.edit().putLong(K_NEXT_RUN, ms).apply();
    }

    // ---------- 豆包账号（登录 Cookie） ----------

    /**
     * 豆包账号数组，每项 {name, cookie}；没有返回空数组。
     *
     * 同一个 sessionid 只保留一条（取最后写入的那条，它的 cookie 最新）。
     * 之前「重新登录同一个账号」是直接 append，列表里就会出现两个一模一样的名字，
     * 签到也白跑两遍；这里读的时候顺手去重并落盘，历史脏数据自己会消掉。
     */
    public JSONArray doubaoAccounts() {
        JSONArray arr;
        try {
            arr = new JSONArray(sp.getString(K_DOUBAO_ACCOUNTS, "[]"));
        } catch (Exception e) {
            return new JSONArray();
        }
        JSONArray out = dedupeDoubao(arr);
        if (out.length() != arr.length()) {
            sp.edit().putString(K_DOUBAO_ACCOUNTS, out.toString()).apply();
        }
        return out;
    }

    public void saveDoubaoAccounts(JSONArray arr) {
        JSONArray out = dedupeDoubao(arr);
        sp.edit().putString(K_DOUBAO_ACCOUNTS, out.toString()).apply();
    }

    /** 上次签到结果（按 sessionid 存）：{连登天数, 可用额度, 签到日期, 是否已签, 本次奖励}；没有返回 null。 */
    public String[] doubaoStat(String key) {
        if (key == null || key.isEmpty()) {
            return null;
        }
        try {
            JSONObject all = new JSONObject(sp.getString(K_DOUBAO_STAT, "{}"));
            JSONArray a = all.optJSONArray(key);
            if (a == null) {
                return null;
            }
            String[] st = new String[5];
            for (int i = 0; i < 5; i++) {
                st[i] = a.optString(i, "");
            }
            return st;
        } catch (Exception e) {
            return null;
        }
    }

    /** 存上次签到结果；空字段保留旧值（模块只回填连登/日期，不该把额度冲成空）。 */
    public void saveDoubaoStat(String key, String[] st) {
        if (key == null || key.isEmpty() || st == null) {
            return;
        }
        try {
            JSONObject all = new JSONObject(sp.getString(K_DOUBAO_STAT, "{}"));
            JSONArray old = all.optJSONArray(key);
            JSONArray a = new JSONArray();
            for (int i = 0; i < 5; i++) {
                String v = i < st.length && st[i] != null ? st[i] : "";
                if (v.isEmpty() && old != null) {
                    v = old.optString(i, "");
                }
                a.put(v);
            }
            all.put(key, a);
            sp.edit().putString(K_DOUBAO_STAT, all.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    /** 豆包 Cookie 里的 sessionid（账号唯一标识）；没有返回空串。 */    public static String doubaoSessionId(String cookie) {
        if (cookie == null || cookie.isEmpty()) {
            return "";
        }
        for (String p : cookie.split(";")) {
            p = p.trim();
            if (p.startsWith("sessionid=")) {
                return p.substring("sessionid=".length()).trim();
            }
        }
        return "";
    }

    /** 按 sessionid 去重：保留首次出现的位置，内容用最后一次写入的。 */
    private static JSONArray dedupeDoubao(JSONArray arr) {
        if (arr == null) {
            return new JSONArray();
        }
        java.util.LinkedHashMap<String, JSONObject> byKey = new java.util.LinkedHashMap<String, JSONObject>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) {
                continue;
            }
            String sid = doubaoSessionId(o.optString("cookie", ""));
            // 没有 sessionid 的（手工填的坏数据）不合并，各留各的
            String key = sid.isEmpty() ? ("__noid_" + i) : sid;
            byKey.put(key, o);
        }
        JSONArray out = new JSONArray();
        for (JSONObject o : byKey.values()) {
            out.put(o);
        }
        return out;
    }
}
