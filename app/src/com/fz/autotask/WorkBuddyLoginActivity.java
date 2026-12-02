package com.fz.autotask;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.fz.autotask.core.Config;
import com.fz.autotask.modules.workbuddy.WorkBuddyAccount;
import com.fz.autotask.modules.workbuddy.WorkBuddyClient;
import com.fz.autotask.modules.workbuddy.WorkBuddyLogin;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * WorkBuddy 添加账号：应用内 WebView 走完整的 OAuth 授权，不再丢给系统浏览器。
 *
 * 之前的做法是 ACTION_VIEW 打 chrome，问题有两个：
 *   1. Chrome 里可能还留着 codebuddy.cn 的旧登录态（账号过期时那就是个死会话），
 *      授权页一看已登录就直接把**那套旧凭据**换回来，App 提示「登录成功」，
 *      但 token 一用就 401 —— 用户看到的现象就是「过期了怎么也登不进去」。
 *   2. 自动任务跑完会把开跑时拍下的账号快照写回本地，正好把刚登录的 token 覆盖成旧的。
 *
 * 这里每次进入都先把 WebView 的 cookie 清干净，保证拿到的是一套全新凭据；
 * 拿到 token 后立刻打一次接口验证，401 就不写库，直接提示重来。
 */
public class WorkBuddyLoginActivity extends Activity {

    private WebView webView;
    private TextView statusText;
    private Button reloadBtn;

    private volatile boolean running = false;
    private volatile int gen = 0;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // 1.21 之后不要这个 Activity 上一次残留的授权状态，也就不用在 onResume 里轮询了
        new Config(this).clearPendingStates();

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(14), dp(16), dp(16));
        root.setBackgroundColor(0xFFF5F7FB);

        LinearLayout guide = new LinearLayout(this);
        guide.setOrientation(LinearLayout.VERTICAL);
        guide.setPadding(dp(16), dp(15), dp(16), dp(15));
        android.graphics.drawable.GradientDrawable guideBg = new android.graphics.drawable.GradientDrawable();
        guideBg.setColor(0xFFFFFFFF);
        guideBg.setCornerRadius(dp(16));
        guideBg.setStroke(dp(1), 0xFFE9EDF3);
        guide.setBackground(guideBg);

        TextView title = new TextView(this);
        title.setText("登录 WorkBuddy 账号");
        title.setTextSize(18);
        title.setTextColor(0xFF182230);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        guide.addView(title);

        statusText = new TextView(this);
        statusText.setText("正在准备登录页…");
        statusText.setTextSize(13);
        statusText.setTextColor(0xFF667085);
        statusText.setPadding(0, dp(7), 0, 0);
        guide.addView(statusText);

        TextView hint = new TextView(this);
        hint.setText("请用手机号 + 验证码登录（微信 / QQ / SSO 常拿不到账号信息）。登录完成后会自动回到列表。");
        hint.setTextSize(11);
        hint.setTextColor(0xFF98A2B3);
        hint.setPadding(0, dp(6), 0, 0);
        guide.addView(hint);
        root.addView(guide);

        reloadBtn = new Button(this);
        reloadBtn.setText("换一个账号 / 重新加载登录页");
        reloadBtn.setTextSize(14);
        reloadBtn.setTextColor(0xFF3977F6);
        reloadBtn.setAllCaps(false);
        reloadBtn.setBackground(null);
        reloadBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startFlow(true);
            }
        });
        LinearLayout.LayoutParams rbParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(42));
        rbParams.topMargin = dp(6);
        root.addView(reloadBtn, rbParams);

        webView = new WebView(this);
        webView.setBackgroundColor(0xFFFFFFFF);
        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setUserAgentString(WorkBuddyLogin.UA);
        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(webView, true);
        webView.setWebViewClient(new WebViewClient());
        webView.setWebChromeClient(new WebChromeClient());

        android.widget.FrameLayout browser = new android.widget.FrameLayout(this);
        android.graphics.drawable.GradientDrawable browserBg = new android.graphics.drawable.GradientDrawable();
        browserBg.setColor(0xFFFFFFFF);
        browserBg.setCornerRadius(dp(16));
        browserBg.setStroke(dp(1), 0xFFE9EDF3);
        browser.setBackground(browserBg);
        browser.setPadding(dp(2), dp(2), dp(2), dp(2));
        browser.addView(webView, new android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT));
        LinearLayout.LayoutParams browserParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        browserParams.topMargin = dp(12);
        root.addView(browser, browserParams);

        setContentView(root);
        startFlow(false);
    }

    /** 申请 state → 清 cookie → 打开授权页 → 轮询。 */
    private void startFlow(final boolean clearCookies) {
        stopPoll();
        running = true;
        final int myGen = ++gen;
        uiStatus("正在申请登录…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                if (clearCookies) {
                    clearWebCookies();
                }
                final WorkBuddyLogin.Session s;
                try {
                    s = WorkBuddyLogin.start();
                } catch (Exception e) {
                    dbg("auth/state 失败：" + e);
                    uiStatus("申请登录失败：" + e.getMessage());
                    return;
                }
                dbg("state=" + s.state + " url=" + s.authUrl);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || myGen != gen) {
                            return;
                        }
                        webView.loadUrl(s.authUrl);
                        uiStatus("请在下方登录，登录完成后会自动添加");
                    }
                });
                poll(s.state, myGen);
            }
        }, "wb-login-flow").start();
    }

    /** 轮询拿 token，拿到后先验证再落库。 */
    private void poll(final String state, final int myGen) {
        long deadline = System.currentTimeMillis() + 5 * 60 * 1000L;
        int tick = 0;
        while (running && myGen == gen && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(2500);
            } catch (InterruptedException e) {
                return;
            }
            tick++;
            WorkBuddyAccount a = null;
            try {
                a = WorkBuddyLogin.poll(state);
            } catch (Exception e) {
                dbg("poll err " + e);
            }
            if (a != null) {
                dbg("got token uid=" + a.uid + " label=" + a.label
                        + " at_len=" + a.accessToken.length() + " rt_len=" + a.refreshToken.length()
                        + " exp_in=" + (a.expiresAt > 0 ? ((a.expiresAt - System.currentTimeMillis()) / 1000) : -1));
                String bad = verify(a);
                if (bad != null) {
                    dbg("verify failed: " + bad);
                    uiStatus("拿到凭据但服务端说已失效：" + bad + "，请点上面的按钮重新登录");
                    return;
                }
                save(a);
                dbg("saved uid=" + a.uid);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing()) {
                            return;
                        }
                        Toast.makeText(WorkBuddyLoginActivity.this, "已添加账号", Toast.LENGTH_SHORT).show();
                        setResult(RESULT_OK, new Intent());
                        finish();
                    }
                });
                return;
            }
            final int t = tick;
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (!isFinishing()) {
                        statusText.setText("等待登录完成…（" + (t * 3) + "s）");
                    }
                }
            });
        }
        if (running) {
            uiStatus("登录超时（5 分钟），可以点上面的按钮重来");
        }
    }

    /** 验证新 token 真能用。返回 null = 可用，否则返回原因（只把 401 当不可用）。 */
    private String verify(WorkBuddyAccount a) {
        try {
            WorkBuddyClient.status(a);
            return null;
        } catch (WorkBuddyClient.Unauthorized ue) {
            return "未授权（" + brief(ue.getMessage()) + "）";
        } catch (Throwable t) {
            // 网络问题不拦：先存下来，下次运行自己会重试
            dbg("verify skipped: " + t);
            return null;
        }
    }

    /** 同一 uid 替换，其它账号原样保留。 */
    private void save(WorkBuddyAccount a) {
        Config cfg = new Config(this);
        JSONArray cur = cfg.wbAccounts();
        JSONArray out = new JSONArray();
        boolean replaced = false;
        for (int i = 0; i < cur.length(); i++) {
            JSONObject o = cur.optJSONObject(i);
            if (o == null) {
                continue;
            }
            if (a.uid != null && a.uid.equals(o.optString("uid", ""))) {
                out.put(a.toJson());
                replaced = true;
            } else {
                out.put(o);
            }
        }
        if (!replaced) {
            out.put(a.toJson());
        }
        cfg.saveWbAccounts(out);
    }

    /** 清掉 WebView 里所有 cookie，保证拿到的是一套全新的登录态。 */
    private void clearWebCookies() {
        try {
            CookieManager cm = CookieManager.getInstance();
            cm.removeAllCookies(null);
            cm.flush();
            // removeAllCookies 是异步的，给它一点时间落盘
            Thread.sleep(400);
        } catch (Throwable t) {
            dbg("clearCookies err " + t);
        }
    }

    private void stopPoll() {
        running = false;
        gen++;
    }

    private void uiStatus(final String msg) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (!isFinishing()) {
                    statusText.setText(msg);
                }
            }
        });
    }

    private void dbg(String s) {
        android.util.Log.i("AutoTaskWbLogin", s);
        try {
            File dir = getExternalFilesDir(null);
            if (dir == null) {
                return;
            }
            if (!dir.exists()) {
                dir.mkdirs();
            }
            File f = new File(dir, "login_dbg.txt");
            if (f.length() > 400000) {
                f.delete();
            }
            FileOutputStream out = new FileOutputStream(f, true);
            try {
                String line = new java.text.SimpleDateFormat("HH:mm:ss",
                        java.util.Locale.CHINA).format(new java.util.Date()) + " [wv] " + s + "\n";
                out.write(line.getBytes(StandardCharsets.UTF_8));
                out.flush();
            } finally {
                out.close();
            }
        } catch (Throwable ignored) {
        }
    }

    private String brief(String s) {
        if (s == null) {
            return "";
        }
        s = s.replace('\n', ' ').trim();
        return s.length() > 120 ? s.substring(0, 120) + "…" : s;
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        running = false;
        if (webView != null) {
            webView.destroy();
        }
        super.onDestroy();
    }
}
