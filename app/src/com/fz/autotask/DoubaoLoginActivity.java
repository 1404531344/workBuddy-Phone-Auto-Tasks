package com.fz.autotask;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 豆包登录页：内嵌 WebView 加载 doubao.com，用户扫码或手机号登录后，
 * 从 CookieManager 读 Cookie 回传给 MainActivity。
 */
public class DoubaoLoginActivity extends Activity {

    private WebView webView;
    private TextView statusText;
    private Button saveButton;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        if (getActionBar() != null) getActionBar().setDisplayHomeAsUpEnabled(true);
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
        title.setText("登录豆包账号");
        title.setTextSize(18);
        title.setTextColor(0xFF182230);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        guide.addView(title);
        statusText = new TextView(this);
        statusText.setText("请在下方页面完成扫码或手机号登录");
        statusText.setTextSize(13);
        statusText.setTextColor(0xFF667085);
        statusText.setPadding(0, dp(7), 0, 0);
        guide.addView(statusText);
        TextView hint = new TextView(this);
        hint.setText("检测到登录态后，点击保存即可添加到账号列表");
        hint.setTextSize(11);
        hint.setTextColor(0xFF98A2B3);
        hint.setPadding(0, dp(6), 0, 0);
        guide.addView(hint);
        root.addView(guide);

        saveButton = new Button(this);
        saveButton.setText("保存并添加账号");
        saveButton.setTextSize(15);
        saveButton.setTextColor(0xFFFFFFFF);
        saveButton.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        saveButton.setAllCaps(false);
        saveButton.setElevation(0);
        saveButton.setStateListAnimator(null);
        android.graphics.drawable.GradientDrawable saveBg = new android.graphics.drawable.GradientDrawable();
        saveBg.setColor(0xFF3977F6);
        saveBg.setCornerRadius(dp(12));
        saveButton.setBackground(saveBg);
        saveButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { saveCookie(); }
        });
        LinearLayout.LayoutParams saveParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(46));
        saveParams.topMargin = dp(12);
        root.addView(saveButton, saveParams);

        webView = new WebView(this);
        webView.setBackgroundColor(0xFFFFFFFF);
        webView.getSettings().setJavaScriptEnabled(true);
        webView.getSettings().setDomStorageEnabled(true);
        webView.getSettings().setUserAgentString(
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/147.0.0.0 Safari/537.36");
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                String cookie = CookieManager.getInstance().getCookie("https://www.doubao.com");
                if (cookie != null && cookie.contains("sessionid=") && !cookie.contains("sessionid=;")) {
                    statusText.setText("已检测到登录态，可以保存并添加账号");
                    statusText.setTextColor(0xFF067647);
                }
            }
        });
        webView.setWebChromeClient(new WebChromeClient());
        webView.loadUrl("https://www.doubao.com/");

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
    }

    private void saveCookie() {
        saveButton.setEnabled(false);
        saveButton.setText("正在读取登录信息…");
        String cookie = CookieManager.getInstance().getCookie("https://www.doubao.com");
        if (cookie == null || cookie.isEmpty()) {
            resetSaveButton();
            Toast.makeText(this, "未检测到 Cookie，请先登录", Toast.LENGTH_SHORT).show();
            return;
        }
        // 检查是否有 sessionid（登录态的关键）
        if (!cookie.contains("sessionid=") || cookie.contains("sessionid=;")) {
            resetSaveButton();
            Toast.makeText(this, "未检测到登录态，请先登录", Toast.LENGTH_SHORT).show();
            return;
        }

        // 从页面抓昵称：侧边栏底部用户名的精确特征是「叶子 div + class 含 text-ellipsis」
        // 不能用宽泛的 [class*="name"] 之类选择器，会抓到导航文字（如「主对话」）
        webView.evaluateJavascript(
                "(function(){" +
                "var bad=['豆包','新对话','主对话','工作台','资料库','项目','更多','免费体验','有什么我能帮你的吗','对话','工作','技能','快速','服务通知','最近'];" +
                "var els=document.querySelectorAll('div');" +
                "for(var i=0;i<els.length;i++){" +
                "var el=els[i];" +
                "var t=(el.textContent||'').trim();" +
                "var c=(el.className||'').toString();" +
                "if(el.children.length===0 && t && t.length<=12 && c.indexOf('text-ellipsis')>=0" +
                "   && bad.indexOf(t)<0 && !/^[0-9]+$/.test(t)){" +
                "return t;" +
                "}" +
                "}" +
                "return '';" +
                "})()",
                new android.webkit.ValueCallback<String>() {
                    @Override
                    public void onReceiveValue(String value) {
                        String domNickname = "";
                        if (value != null && !value.equals("null") && !value.equals("\"\"")) {
                            domNickname = value.replaceAll("^\"|\"$", "").trim();
                        }
                        final String fallbackNickname = domNickname;
                        statusText.setText("正在读取账号信息…");
                        new Thread(new Runnable() {
                            @Override public void run() {
                                String apiNickname = com.fz.autotask.modules.doubao.DoubaoClient
                                        .fetchNickname(cookie);
                                final String nickname = apiNickname.isEmpty()
                                        ? fallbackNickname : apiNickname;
                                runOnUiThread(new Runnable() {
                                    @Override public void run() { finishWithCookie(cookie, nickname); }
                                });
                            }
                        }, "doubao-login-profile").start();
                    }
                });
    }

    private void finishWithCookie(String cookie, String nickname) {
        Intent data = new Intent();
        data.putExtra("cookie", cookie);
        data.putExtra("nickname", nickname);
        data.putExtra("savedAt", System.currentTimeMillis());
        setResult(RESULT_OK, data);
        Toast.makeText(this, "登录态已保存", Toast.LENGTH_SHORT).show();
        finish();
    }

    private void resetSaveButton() {
        saveButton.setEnabled(true);
        saveButton.setText("保存并添加账号");
    }

    @Override
    public boolean onOptionsItemSelected(android.view.MenuItem item) {
        if (item.getItemId() == android.R.id.home) {
            finish();
            return true;
        }
        return super.onOptionsItemSelected(item);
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
        if (webView != null) {
            webView.destroy();
        }
        super.onDestroy();
    }
}
