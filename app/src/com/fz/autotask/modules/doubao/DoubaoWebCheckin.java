package com.fz.autotask.modules.doubao;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.webkit.CookieManager;
import android.webkit.ValueCallback;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONTokener;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 用内嵌 WebView 走页面通道签到。
 *
 * 2026-12-01 起签到接口加了 msToken / a_bogus 签名：裸 HTTP 直接报 710010702。
 * 页面里的 secsdk 会给同源 fetch 自动补这两个参数，所以这里加载豆包网页，
 * 等页面初始化完成后注入 fetch，签名交给页面自己算。
 */
public final class DoubaoWebCheckin {

    private static final String PAGE = "https://www.doubao.com/chat/";

    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/147.0.0.0 Safari/537.36";

    /** 基础参数；msToken / a_bogus 由页面注入，不要写死在这里。 */
    private static final String PARAMS =
            "version_code=20800&language=zh&device_platform=web" +
            "&doubao_device_platform=desktop&aid=582478&real_aid=582478" +
            "&pkg_type=release_version&samantha_web=1&web_platform=desktop" +
            "&use-olympus-account=1&runtime=web&runtime_version=3.47.5" +
            "&pc_version=2.38.16&doubao_pc_version=2.38.16&client_platform=pc_client";

    private static final String JS_START =
            "(function(){" +
            "window.__atDone=0;window.__atBody='';" +
            "fetch('/alice/ug/campaign/landing/checkin?" + PARAMS + "',{" +
            "method:'POST',credentials:'include'," +
            "headers:{'Content-Type':'application/json','Agw-Js-Conv':'str'}," +
            "body:'{\"scene\":\"pc_incentive_task_mvp_v3\"}'})" +
            ".then(function(r){return r.text();})" +
            ".then(function(t){window.__atBody=t;window.__atDone=1;})" +
            ".catch(function(e){window.__atBody='JS_ERR:'+e.message;window.__atDone=1;});" +
            "return 'started';})()";

    /**
     * @param cookie 该账号的完整 Cookie（含 sessionid）
     * @return 解析后的结果；超时或页面异常返回 null，由调用方回退 HTTP
     */
    public static DoubaoClient.Result checkin(Context ctx, String cookie, long timeoutMs) throws Exception {
        final CountDownLatch finished = new CountDownLatch(1);
        final String[] body = new String[1];
        final WebView[] holder = new WebView[1];
        final Handler main = new Handler(Looper.getMainLooper());

        main.post(new Runnable() {
            @Override
            public void run() {
                final CookieManager cm = CookieManager.getInstance();
                cm.setAcceptCookie(true);
                // 先清空，避免上一个账号的 sessionid 串号；账号凭据本身存在 Config 里，不受影响
                cm.removeAllCookies(new ValueCallback<Boolean>() {
                    @Override
                    public void onReceiveValue(Boolean value) {
                        main.post(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    for (String part : DoubaoClient.normalizeCookie(cookie).split(";")) {
                                        String p = part.trim();
                                        if (!p.isEmpty()) cm.setCookie("https://www.doubao.com", p);
                                    }
                                    cm.flush();
                                    startPage(ctx, main, holder, body, finished, timeoutMs);
                                } catch (Throwable t) {
                                    finished.countDown();
                                }
                            }
                        });
                    }
                });
            }
        });

        boolean ok = finished.await(timeoutMs + 8000L, TimeUnit.MILLISECONDS);
        final WebView wv = holder[0];
        if (wv != null) {
            main.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        wv.stopLoading();
                        wv.destroy();
                    } catch (Throwable ignored) {
                    }
                }
            });
        }
        if (!ok || body[0] == null || body[0].isEmpty()) {
            return null;
        }
        return DoubaoClient.parse(body[0]);
    }

    private static void startPage(final Context ctx, final Handler main, final WebView[] holder,
                                  final String[] body, final CountDownLatch finished, final long timeoutMs) {
        final WebView wv = new WebView(ctx);
        holder[0] = wv;
        WebSettings s = wv.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setUserAgentString(UA);
        wv.setWebViewClient(new WebViewClient() {
            @Override
            public android.webkit.WebResourceResponse shouldInterceptRequest(
                    WebView view, android.webkit.WebResourceRequest request) {
                // 只做观测：确认页面确实给请求补了 msToken / a_bogus
                String u = request.getUrl().toString();
                if (u.contains("landing/checkin")) {
                    android.util.Log.i("AutoTask", "checkin signed=" + u.contains("a_bogus=")
                            + " mstoken=" + u.contains("msToken=") + " len=" + u.length());
                }
                return null;
            }

            @Override
            public void onPageFinished(final WebView view, String url) {
                // 等页面把 secsdk 装好再发请求；太早注入会因为还没挂 hook 而拿不到签名
                main.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        view.evaluateJavascript(JS_START, null);
                        poll(view, body, finished, main, System.currentTimeMillis() + timeoutMs);
                    }
                }, 1800);
            }
        });
        wv.loadUrl(PAGE);
    }

    private static void poll(final WebView view, final String[] body, final CountDownLatch done,
                             final Handler main, final long deadline) {
        if (System.currentTimeMillis() > deadline) {
            done.countDown();
            return;
        }
        view.evaluateJavascript("(window.__atDone?window.__atBody:'')", new ValueCallback<String>() {
            @Override
            public void onReceiveValue(String value) {
                String text = unquote(value);
                if (text != null && !text.isEmpty() && !"null".equals(text) && !"started".equals(text)) {
                    body[0] = text;
                    done.countDown();
                    return;
                }
                main.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        poll(view, body, done, main, deadline);
                    }
                }, 700);
            }
        });
    }

    /** evaluateJavascript 回传的是 JSON 字面量，取回原始字符串。 */
    private static String unquote(String value) {
        if (value == null) return null;
        try {
            Object o = new JSONTokener(value).nextValue();
            return o instanceof String ? (String) o : value;
        } catch (Exception e) {
            return value;
        }
    }

    private DoubaoWebCheckin() {
    }
}
