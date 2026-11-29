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

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);

        // 顶部提示
        statusText = new TextView(this);
        statusText.setText("请在下方登录豆包账号，登录成功后点「保存登录态」");
        statusText.setTextSize(14);
        statusText.setPadding(dp(16), dp(12), dp(16), dp(8));
        root.addView(statusText);

        // 保存按钮
        Button saveBtn = new Button(this);
        saveBtn.setText("保存登录态");
        saveBtn.setTextSize(16);
        saveBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                saveCookie();
            }
        });
        root.addView(saveBtn);

        // WebView
        webView = new WebView(this);
        webView.getSettings().setJavaScriptEnabled(true);
        webView.getSettings().setDomStorageEnabled(true);
        webView.getSettings().setUserAgentString(
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/147.0.0.0 Safari/537.36");
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                // 检查是否已登录（页面跳转后 Cookie 里应该有 sessionid）
                String cookie = CookieManager.getInstance().getCookie("https://www.doubao.com");
                if (cookie != null && cookie.contains("sessionid=") && !cookie.contains("sessionid=;")) {
                    statusText.setText("已检测到登录态，点「保存登录态」完成");
                }
            }
        });
        webView.setWebChromeClient(new WebChromeClient());
        webView.loadUrl("https://www.doubao.com/");

        root.addView(webView, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);
    }

    private void saveCookie() {
        String cookie = CookieManager.getInstance().getCookie("https://www.doubao.com");
        if (cookie == null || cookie.isEmpty()) {
            Toast.makeText(this, "未检测到 Cookie，请先登录", Toast.LENGTH_SHORT).show();
            return;
        }
        // 检查是否有 sessionid（登录态的关键）
        if (!cookie.contains("sessionid=") || cookie.contains("sessionid=;")) {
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
                        String nickname = "";
                        if (value != null && !value.equals("null") && !value.equals("\"\"")) {
                            nickname = value.replaceAll("^\"|\"$", "").trim();
                        }
                        finishWithCookie(cookie, nickname);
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
