package com.fz.autotask;

import android.app.Activity;
import android.app.ProgressDialog;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.fz.autotask.modules.doubao.DoubaoClient;

/**
 * 豆包登录页：内嵌 WebView 打开 doubao.com，用户扫码 / 手机号登录后，
 * 从 CookieManager 读出该域 Cookie 回传给 MainActivity 保存。
 *
 * 之所以内嵌而不是跳系统浏览器：豆包鉴权靠 doubao.com 的 Cookie，
 * 系统浏览器里的 Cookie 本 App 读不到；WebView 里的可以直接读。
 */
public class DoubaoLoginActivity extends Activity {

    private WebView web;
    private TextView hint;
    private String nickname = "";
    private static final String DOUBAO_HOME = "https://www.doubao.com/";
    private static final String DESKTOP_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/147.0.0.0 Safari/537.36";

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setTitle("豆包登录");

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(android.R.color.white);

        hint = new TextView(this);
        hint.setText("在下方登录豆包（扫码 / 手机号都行）。登录成功后点「保存登录态」。");
        hint.setTextSize(12);
        hint.setTextColor(0xFF4A4F57);
        hint.setPadding(dp(14), dp(10), dp(14), dp(8));
        root.addView(hint);

        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setUserAgentString(DESKTOP_UA);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, String url) {
                return false;   // 全在 WebView 内跳，不出去
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView v, int p) {
                if (p >= 95) {
                    hint.setText("已加载完成。请登录（扫码 / 手机号），登录后点下方「保存登录态」。");
                }
            }
        });
        CookieManager.getInstance().setAcceptCookie(true);
        web.loadUrl(DOUBAO_HOME);
        root.addView(web, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        Button save = new Button(this);
        save.setText("保存登录态");
        save.setTextColor(0xFFFFFFFF);
        save.setTextSize(14);
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setColor(0xFF12B76A);
        g.setCornerRadius(dp(10));
        save.setBackground(g);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44));
        lp.setMargins(dp(14), dp(8), dp(14), dp(14));
        save.setLayoutParams(lp);
        save.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                saveCookie();
            }
        });
        root.addView(save);

        setContentView(root);
    }

    /** 从 WebView 的 CookieManager 读 doubao.com 的 Cookie，验证后回传。 */
    private void saveCookie() {
        final String raw = CookieManager.getInstance().getCookie(DOUBAO_HOME);
        final String cookie = DoubaoClient.normalizeCookie(raw);
        if (cookie.isEmpty() || cookie.length() < 20) {
            toast("还没读到登录 Cookie，请先在上方完成登录");
            return;
        }
        // 先从页面里抓昵称（异步），拿到后再验证登录态
        grabNickname(new Runnable() {
            @Override public void run() {
                verifyAndSave(cookie);
            }
        });
    }

    /**
     * 豆包登录后页面里能读到昵称：优先从几个常见的 DOM 节点 / localStorage 取。
     * 抓不到也无妨——用户可以在账号卡片上点名字自己改。
     */
    private void grabNickname(final Runnable done) {
        if (web == null) {
            done.run();
            return;
        }
        final String js = "(function(){"
                + "var n='';"
                + "try{"
                + "  var sels=['[class*=nickname]','[class*=user-name]','[class*=userName]',"
                + "           '[data-testid*=nickname]','[class*=avatar] span'];"
                + "  for(var i=0;i<sels.length&&!n;i++){"
                + "    var e=document.querySelector(sels[i]);"
                + "    if(e){var t=(e.innerText||e.textContent||'').trim();"
                + "         if(t&&t.length<=20)n=t;}"
                + "  }"
                + "  if(!n){var ks=Object.keys(localStorage);"
                + "    for(var j=0;j<ks.length&&!n;j++){"
                + "      if(/nick|user|name/i.test(ks[j])){"
                + "        var v=localStorage.getItem(ks[j])||'';"
                + "        if(/^[\\u4e00-\\u9fa5A-Za-z0-9_ -]{1,20}$/.test(v))n=v;"
                + "      }"
                + "    }"
                + "  }"
                + "}catch(e){}"
                + "return n;})()";
        try {
            web.evaluateJavascript(js, new android.webkit.ValueCallback<String>() {
                @Override public void onReceiveValue(String v) {
                    if (v != null && v.length() >= 2 && !"null".equals(v)) {
                        String s = v;
                        if (s.startsWith("\"") && s.endsWith("\"")) {
                            s = s.substring(1, s.length() - 1);
                        }
                        if (s.length() <= 20) {
                            nickname = s;
                        }
                    }
                    done.run();
                }
            });
        } catch (Throwable e) {
            done.run();
        }
    }

    /** 验证登录态，通过后把 cookie + 昵称回传。 */
    private void verifyAndSave(final String cookie) {
        final ProgressDialog pd = ProgressDialog.show(this, "", "正在验证登录态…", true, false);
        new Thread(new Runnable() {
            @Override
            public void run() {
                boolean okResult;
                String msgResult;
                try {
                    String seed = cookie.length() > 16 ? cookie.substring(0, 16) : cookie;
                    DoubaoClient.Status st = DoubaoClient.status(cookie, seed);
                    okResult = true;
                    msgResult = st.checkedIn ? "今天已签，登录态已保存" : "登录成功，今天可签";
                } catch (DoubaoClient.NoTaskException e) {
                    okResult = false;
                    msgResult = "这个账号没有签到活动（工作版 / 飞书企业号），换个人豆包账号";
                } catch (DoubaoClient.AuthException e) {
                    okResult = false;
                    msgResult = "Cookie 无效或已过期，请重新登录";
                } catch (Throwable e) {
                    okResult = false;
                    String m = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                    msgResult = "验证失败：" + (m.length() > 50 ? m.substring(0, 50) : m);
                }
                final boolean ok = okResult;
                final String msg = msgResult;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            pd.dismiss();
                        } catch (Exception ignored) {
                        }
                        toast(msg);
                        if (ok) {
                            android.content.Intent out = new android.content.Intent();
                            out.putExtra("cookie", cookie);
                            out.putExtra("nickname", nickname);
                            out.putExtra("savedAt", System.currentTimeMillis());
                            setResult(RESULT_OK, out);
                            finish();
                        }
                    }
                });
            }
        }, "autotask-doubao-login").start();
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) {
            web.goBack();
        } else {
            super.onBackPressed();
        }
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }
}
