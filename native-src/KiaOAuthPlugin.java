package com.mycarbook.app;

import android.app.Activity;
import android.app.Dialog;
import android.content.DialogInterface;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@CapacitorPlugin(name = "KiaOAuth")
public class KiaOAuthPlugin extends Plugin {

    private static final int MAX_LOG_LINES = 90;
    private static final int MAX_LOG_CHARS = 6000;
    private static final int POST_TIMEOUT_MS = 15000;
    private static final int MAX_POST_BODY_BYTES = 200000;

    // 2.5: consent page diagnostics. Injected on /web/v1/car-service pages.
    // Logs only cookie NAMES (never values), XHR/fetch status + short response snippet, JS errors, modal displays.
    private static final String CONSENT_PROBE_JS =
            "(function(){try{"
            + "var log=function(s){try{window.AndroidKia&&window.AndroidKia.log(String(s));}catch(e){}};"
            + "var cks=function(){return document.cookie?document.cookie.split(';').map(function(c){return c.split('=')[0].trim();}).filter(function(x){return !!x;}):[];};"
            + "log('js-page: '+location.pathname+' cookies(js): '+(cks().join(',')||'(none)'));"
            + "if(window.__kiaProbe){return;}window.__kiaProbe=true;"
            + "window.addEventListener('error',function(e){log('js-error: '+(e&&e.message?e.message:e)+' @'+(e&&e.filename?e.filename:'')+':'+(e&&e.lineno?e.lineno:''));},true);"
            + "window.addEventListener('unhandledrejection',function(e){log('js-reject: '+(e&&e.reason?String(e.reason).slice(0,120):''));});"
            + "var XO=XMLHttpRequest.prototype.open;var XS=XMLHttpRequest.prototype.send;"
            + "XMLHttpRequest.prototype.open=function(m,u){try{this.__kiaM=m;this.__kiaU=String(u);}catch(e){}return XO.apply(this,arguments);};"
            + "XMLHttpRequest.prototype.send=function(b){var x=this;try{if(!x.__kiaH){x.__kiaH=true;x.addEventListener('loadend',function(){var t='';try{t=(x.responseType===''||x.responseType==='text')?String(x.responseText||'').slice(0,200):'(non-text)';}catch(e){t='(unreadable)';}log('xhr '+x.__kiaM+' '+x.__kiaU+' -> '+x.status+' '+t);});}}catch(e){}return XS.apply(this,arguments);};"
            + "if(window.fetch&&!window.__kiaFetch){window.__kiaFetch=true;var F=window.fetch;window.fetch=function(i,o){var u=typeof i==='string'?i:((i&&i.url)||'');return F.apply(this,arguments).then(function(r){log('fetch '+u+' -> '+r.status);return r;}).catch(function(e){log('fetch '+u+' fail '+e);throw e;});};}"
            + "try{var mo=new MutationObserver(function(){['myModal','myModal2','myModal3','myModal4','myModal5'].forEach(function(id){var el=document.getElementById(id);if(el&&el.style&&el.style.display!=='none'&&el.style.display!==''){if(!el.__kiaSeen){el.__kiaSeen=true;log('modal shown: #'+id);}}});});if(document.body){mo.observe(document.body,{attributes:true,subtree:true,attributeFilter:['style']});}}catch(e){}"
            + "log('probe-ready');"
            + "}catch(e){try{window.AndroidKia&&window.AndroidKia.log('probe-err: '+e);}catch(e2){}}})();";

    // 2.5.1: for other pages on the Kia host (error pages etc.), log the first 250 chars of visible text.
    private static final String BODY_TEXT_JS =
            "(function(){try{"
            + "var b=(document.body&&document.body.innerText)?String(document.body.innerText):'';"
            + "b=b.replace(/\\s+/g,' ').trim().slice(0,250);"
            + "window.AndroidKia&&window.AndroidKia.log('body: '+b);"
            + "}catch(e){try{window.AndroidKia&&window.AndroidKia.log('body-err: '+e);}catch(e2){}}})();";

    // 2.5.2: result of the native consent POST (HttpURLConnection, redirects NOT followed automatically).
    private static class PostResult {
        int status = -1;
        String location = "";
        String contentType = "";
        String body = "";
        String error = "";
        final List<String> setCookies = new ArrayList<String>();
    }

    private PluginCall pendingCall;
    private Dialog dialog;
    private WebView webView;
    private String redirectPrefix = "";
    private boolean responded = false;
    private final List<String> logs = Collections.synchronizedList(new ArrayList<String>());

    // 2.5: JS -> Java diagnostic log bridge (exposed to the WebView as window.AndroidKia)
    public class LogBridge {
        @JavascriptInterface
        public void log(String s) {
            addLog("js: " + (s == null ? "" : s));
        }
    }

    @PluginMethod
    public void authorize(PluginCall call) {
        String url = call.getString("url", "");
        String prefix = call.getString("redirectPrefix", "");
        String title = call.getString("title", "기아 커넥트 로그인");
        if (url == null || url.isEmpty()) {
            call.reject("로그인 주소가 없습니다.");
            return;
        }
        openFlow(call, url, prefix, title, null);
    }

    @PluginMethod
    public void postForm(PluginCall call) {
        String action = call.getString("action", "");
        String prefix = call.getString("redirectPrefix", "");
        String title = call.getString("title", "기아 커넥트 데이터 이용 동의");
        if (action == null || action.isEmpty()) {
            call.reject("동의 요청 주소가 없습니다.");
            return;
        }
        final Activity activity = getActivity();
        if (activity == null) {
            call.reject("화면을 열 수 없습니다.");
            return;
        }
        if (pendingCall != null) {
            call.reject("이미 로그인 창이 열려 있습니다.");
            return;
        }
        JSObject fields = call.getObject("fields", new JSObject());
        // 2.5.2: send the POST ourselves with HttpURLConnection in a background thread (redirects OFF).
        // 2.5.1 used WebView.postUrl, but on the device the WebView then issued GET on the same URL -> 404 Cannot GET.
        StringBuilder sb = new StringBuilder();
        List<String> names = new ArrayList<String>();
        if (fields != null) {
            Iterator<String> keys = fields.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                String value = fields.optString(key, "");
                names.add(key);
                if (sb.length() > 0) sb.append('&');
                try {
                    sb.append(URLEncoder.encode(key == null ? "" : key, "UTF-8"));
                    sb.append('=');
                    sb.append(URLEncoder.encode(value == null ? "" : value, "UTF-8"));
                } catch (Exception ignored) {}
            }
        }
        final String actionUrl = action;
        final byte[] body = sb.toString().getBytes(StandardCharsets.UTF_8);
        final String userAgent = normalizedUserAgent(activity);
        pendingCall = call;
        responded = false;
        redirectPrefix = (prefix == null) ? "" : prefix;
        synchronized (logs) {
            logs.clear();
        }
        addLog("http-post-req: POST " + actionUrl + " fields=" + names);
        final String safeTitle = (title == null) ? "" : title;
        call.setKeepAlive(true);

        new Thread(new Runnable() {
            @Override
            public void run() {
                final PostResult r = httpPost(actionUrl, body, userAgent);
                activity.runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        onPostResult(activity, safeTitle, actionUrl, r);
                    }
                });
            }
        }, "KiaConsentPost").start();
    }

    private void openFlow(final PluginCall call, final String url, String prefix, String title, String note) {
        final Activity activity = getActivity();
        if (activity == null) {
            call.reject("화면을 열 수 없습니다.");
            return;
        }
        if (pendingCall != null) {
            call.reject("이미 로그인 창이 열려 있습니다.");
            return;
        }
        pendingCall = call;
        responded = false;
        redirectPrefix = (prefix == null) ? "" : prefix;
        synchronized (logs) {
            logs.clear();
        }
        if (note != null) addLog(note);
        final String safeTitle = (title == null) ? "" : title;
        call.setKeepAlive(true);

        activity.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                    showWebDialog(activity, safeTitle, url, null);
                } catch (Exception e) {
                    finishWithError("로그인 창을 열지 못했습니다: " + e.getMessage());
                }
            }
        });
    }

    // 2.5.2: the same User-Agent the WebView sends (without the "; wv" WebView marker).
    private String normalizedUserAgent(Activity activity) {
        String ua = null;
        try {
            ua = WebSettings.getDefaultUserAgent(activity);
        } catch (Exception ignored) {}
        if (ua == null || ua.isEmpty()) {
            try {
                WebView probe = new WebView(activity);
                ua = probe.getSettings().getUserAgentString();
                probe.destroy();
            } catch (Exception ignored) {}
        }
        if (ua == null) ua = "";
        if (ua.contains("; wv")) ua = ua.replace("; wv", "");
        return ua;
    }

    // 2.5.2: native POST (background thread). Never follows redirects: 302 Location is handled by the WebView loadUrl.
    private PostResult httpPost(String action, byte[] body, String userAgent) {
        PostResult r = new PostResult();
        HttpURLConnection conn = null;
        try {
            URL u = new URL(action);
            String origin = originOf(action);
            if (origin == null) origin = "https://dev.kr-ccapi.kia.com";
            conn = (HttpURLConnection) u.openConnection();
            conn.setRequestMethod("POST");
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(POST_TIMEOUT_MS);
            conn.setReadTimeout(POST_TIMEOUT_MS);
            conn.setDoOutput(true);
            conn.setDoInput(true);
            conn.setUseCaches(false);
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");
            if (userAgent != null && !userAgent.isEmpty()) {
                conn.setRequestProperty("User-Agent", userAgent);
            }
            conn.setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8");
            conn.setRequestProperty("Origin", origin);
            conn.setRequestProperty("Referer", origin + "/");
            try {
                String ck = CookieManager.getInstance().getCookie(action);
                if (ck != null && !ck.isEmpty()) conn.setRequestProperty("Cookie", ck);
            } catch (Exception ignored) {}
            conn.setFixedLengthStreamingMode(body.length);
            OutputStream os = conn.getOutputStream();
            try {
                os.write(body);
                os.flush();
            } finally {
                try {
                    os.close();
                } catch (Exception ignored) {}
            }

            r.status = conn.getResponseCode();
            Map<String, List<String>> hf = conn.getHeaderFields();
            if (hf != null) {
                for (Map.Entry<String, List<String>> e : hf.entrySet()) {
                    String k = e.getKey();
                    List<String> vs = e.getValue();
                    if (k == null || vs == null) continue;
                    if (k.equalsIgnoreCase("Set-Cookie")) {
                        r.setCookies.addAll(vs);
                    } else if (k.equalsIgnoreCase("Location")) {
                        if (!vs.isEmpty() && vs.get(0) != null) r.location = vs.get(0).trim();
                    } else if (k.equalsIgnoreCase("Content-Type")) {
                        if (!vs.isEmpty() && vs.get(0) != null) r.contentType = vs.get(0).trim();
                    }
                }
            }
            List<String> scNames = new ArrayList<String>();
            for (int i = 0; i < r.setCookies.size(); i++) {
                String n = setCookieName(r.setCookies.get(i));
                if (n != null && !n.isEmpty()) scNames.add(n);
            }
            addLog("set-cookie: [" + joinNames(scNames) + "]");

            InputStream is = null;
            try {
                is = (r.status >= 400) ? conn.getErrorStream() : conn.getInputStream();
                if (is != null) r.body = readText(is, MAX_POST_BODY_BYTES);
            } catch (Exception ignored) {
            } finally {
                if (is != null) {
                    try {
                        is.close();
                    } catch (Exception ignored) {}
                }
            }
        } catch (Exception e) {
            String m = e.getMessage();
            r.error = e.getClass().getSimpleName() + ((m == null || m.isEmpty()) ? "" : (": " + m));
        } finally {
            if (conn != null) {
                try {
                    conn.disconnect();
                } catch (Exception ignored) {}
            }
        }
        return r;
    }

    // 2.5.2: on the main thread — store cookies, then either open the consent page (302 Location) or report the result.
    private void onPostResult(final Activity activity, final String title, final String action, final PostResult r) {
        if (responded) return;
        String origin = originOf(action);
        if (origin == null) origin = "https://dev.kr-ccapi.kia.com";

        // Store every Set-Cookie header exactly as received, using the origin as the target URL, then flush.
        try {
            for (int i = 0; i < r.setCookies.size(); i++) {
                try {
                    CookieManager.getInstance().setCookie(origin, r.setCookies.get(i));
                } catch (Exception ignored) {}
            }
            CookieManager.getInstance().flush();
        } catch (Exception ignored) {}
        try {
            String ck = CookieManager.getInstance().getCookie(origin + "/web/v1/car-service");
            addLog("cookie@consent: " + cookieNames(ck));
        } catch (Exception ignored) {}

        String masked = maskSnippet(r.body, 250);
        boolean isRedirect = (r.status == 301 || r.status == 302 || r.status == 303 || r.status == 307 || r.status == 308);

        if (r.status < 0) {
            String errText = (r.error == null || r.error.isEmpty()) ? "네트워크 오류" : r.error;
            addLog("http-post-err: 0 body=" + maskSnippet(errText, 250));
            finishWithError("동의 요청에 실패했습니다: " + errText);
            return;
        }
        // 2.5.3: log the Location path with query VALUES masked but parameter key presence visible (e.g. hasUserId=true).
        addLog("http-post: " + r.status + " loc=" + maskedLocationForLog(r.location));

        if (isRedirect) {
            if (r.location.isEmpty()) {
                // 2.5.3 fallback: a redirect body may carry the target query in an HTML link,
                // e.g. <a href="?userId=...&state=...">. Extract userId/state from it safely.
                String bodyQuery = extractConsentQueryFromBody(r.body);
                if (bodyQuery != null) {
                    String built = buildConsentUrl(redirectPrefix, bodyQuery);
                    if (built == null) built = bodyQuery;
                    addLog("http-post-loc-missing: query found in body");
                    addLog("http-post-consent-ok: userId received (redirected with query-only location)");
                    finishWithResult(built);
                    return;
                }
                addLog("http-post-err: " + r.status + " body=" + masked);
                finishWithError("동의 화면 주소가 응답에 없습니다. (HTTP " + r.status + ")");
                return;
            }
            String resolved = resolveUrl(action, r.location);
            // 2.5.3: Kia answers an already-consented account with 302 + a query-only Location
            // ("?userId=<uuid>&state=<state>"). That means consent is DONE: build the completion URL
            // from redirectPrefix + query and resolve immediately, BEFORE the agreement-self loop check.
            String completeUrl = consentCompleteUrl(r.location, resolved);
            if (completeUrl != null) {
                addLog("http-post-consent-ok: userId received (redirected with query-only location)");
                finishWithResult(completeUrl);
                return;
            }
            if (resolved == null) {
                addLog("http-post-err: " + r.status + " body=" + masked);
                finishWithError("동의 화면 주소를 해석하지 못했습니다.");
                return;
            }
            if (isAgreementSelf(action, resolved)) {
                // Never load the agreement endpoint itself with GET: it would only produce "Cannot GET" (404) again.
                addLog("http-post-loop: " + pathOf(resolved));
                addLog("http-post-err: " + r.status + " body=" + masked);
                finishWithError("동의 요청이 같은 주소로 되돌아왔습니다. (" + pathOf(resolved) + ")");
                return;
            }
            addLog("http-post-go: " + pathOf(resolved));
            try {
                showWebDialog(activity, title, resolved, null);
            } catch (Exception e) {
                finishWithError("동의 창을 열지 못했습니다: " + e.getMessage());
            }
            return;
        }

        if (r.status >= 200 && r.status < 300) {
            String base = origin + "/web/v1/car-service/";
            String ct = (r.contentType == null) ? "" : r.contentType.toLowerCase();
            addLog("http-post-body: " + masked);
            try {
                if (ct.contains("text/html")) {
                    showWebDialog(activity, title, base, r.body);
                } else {
                    String html = "<!DOCTYPE html><html><head><meta charset=\"utf-8\">"
                            + "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">"
                            + "<style>body{background:#111827;color:#e5e7eb;font-family:sans-serif;padding:16px;}"
                            + "pre{white-space:pre-wrap;word-break:break-all;font-size:12px;}</style></head><body><pre>"
                            + escapeHtml(maskSnippet(r.body, 2000)) + "</pre></body></html>";
                    showWebDialog(activity, title, base, html);
                }
            } catch (Exception e) {
                finishWithError("동의 창을 열지 못했습니다: " + e.getMessage());
            }
            return;
        }

        addLog("http-post-err: " + r.status + " body=" + masked);
        finishWithError("동의 요청이 거부되었습니다. (HTTP " + r.status + ")");
    }

    private void showWebDialog(final Activity activity, String title, String url, final String htmlData) {
        final Dialog d = new Dialog(activity, android.R.style.Theme_DeviceDefault_Light_NoActionBar);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.WHITE);

        LinearLayout bar = new LinearLayout(activity);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(Color.parseColor("#111827"));
        bar.setPadding(dp(activity, 14), dp(activity, 8), dp(activity, 8), dp(activity, 8));

        TextView tv = new TextView(activity);
        tv.setText(title);
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(15f);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        bar.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button closeBtn = new Button(activity);
        closeBtn.setText("닫기");
        closeBtn.setAllCaps(false);
        closeBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finishWithCancel();
            }
        });
        bar.addView(closeBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final WebView wv = new WebView(activity);
        WebSettings s = wv.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        s.setSupportMultipleWindows(false);
        String ua = s.getUserAgentString();
        if (ua != null && ua.contains("; wv")) {
            s.setUserAgentString(ua.replace("; wv", ""));
        }
        try {
            CookieManager.getInstance().setAcceptCookie(true);
            CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true);
            CookieManager.getInstance().flush();
        } catch (Exception ignored) {}
        wv.addJavascriptInterface(new LogBridge(), "AndroidKia");

        wv.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                if (request != null && request.getUrl() != null) {
                    String ru = request.getUrl().toString();
                    String m = request.getMethod();
                    addLog("nav: " + (m == null || m.isEmpty() ? "" : m + " ") + pathOf(ru));
                    if (isRedirect(ru)) {
                        view.stopLoading();
                        return true;
                    }
                }
                return false;
            }

            @Override
            @SuppressWarnings("deprecation")
            public boolean shouldOverrideUrlLoading(WebView view, String u) {
                addLog("nav: " + pathOf(u));
                if (isRedirect(u)) {
                    view.stopLoading();
                    return true;
                }
                return false;
            }

            @Override
            public void onPageStarted(WebView view, String u, Bitmap favicon) {
                addLog("start: " + pathOf(u));
                if (isRedirect(u)) {
                    view.stopLoading();
                }
            }

            @Override
            public void onReceivedHttpError(WebView view, WebResourceRequest request, WebResourceResponse errorResponse) {
                try {
                    int status = (errorResponse == null) ? 0 : errorResponse.getStatusCode();
                    String ru = (request != null && request.getUrl() != null) ? request.getUrl().toString() : "";
                    addLog("http-err: " + status + " " + pathOf(ru));
                } catch (Exception ignored) {}
            }

            @Override
            public void onPageCommitVisible(WebView view, String u) {
                if (u != null && u.contains("/web/v1/car-service")) {
                    try {
                        view.evaluateJavascript(CONSENT_PROBE_JS, null);
                    } catch (Exception ignored) {}
                }
            }

            @Override
            public void onPageFinished(WebView view, String u) {
                if (isRedirect(u)) return;
                try {
                    addLog("page: " + pathOf(u));
                    if (u != null) {
                        String ck = CookieManager.getInstance().getCookie(u);
                        addLog("cookie names: " + cookieNames(ck));
                    }
                    CookieManager.getInstance().flush();
                } catch (Exception ignored) {}
                if (u != null && u.contains("/web/v1/car-service")) {
                    try {
                        view.evaluateJavascript(CONSENT_PROBE_JS, null);
                    } catch (Exception e) {
                        addLog("probe inject failed: " + e.getMessage());
                    }
                } else if (u != null && u.contains("dev.kr-ccapi.kia.com")) {
                    try {
                        view.evaluateJavascript(BODY_TEXT_JS, null);
                    } catch (Exception e) {
                        addLog("body probe failed: " + e.getMessage());
                    }
                }
            }
        });
        root.addView(wv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        d.setContentView(root);
        d.setCancelable(true);
        d.setOnCancelListener(new DialogInterface.OnCancelListener() {
            @Override
            public void onCancel(DialogInterface dialogInterface) {
                finishWithCancel();
            }
        });
        this.dialog = d;
        this.webView = wv;
        d.show();
        Window w = d.getWindow();
        if (w != null) {
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        }

        if (htmlData != null) {
            wv.loadDataWithBaseURL(url, htmlData, "text/html", "UTF-8", null);
        } else {
            // 2.5.2: cookies saved from the native POST's Set-Cookie are flushed right before loading the consent page.
            try {
                CookieManager.getInstance().flush();
            } catch (Exception ignored) {}
            wv.loadUrl(url);
        }
    }

    private String originOf(String action) {
        try {
            URL u = new URL(action);
            String scheme = u.getProtocol();
            String host = u.getHost();
            int port = u.getPort();
            if (scheme != null && host != null) {
                if (port > 0 && port != u.getDefaultPort()) return scheme + "://" + host + ":" + port;
                return scheme + "://" + host;
            }
        } catch (Exception ignored) {}
        return null;
    }

    private String resolveUrl(String base, String location) {
        try {
            return new URL(new URL(base), location).toString();
        } catch (Exception ignored) {}
        return null;
    }

    private boolean isAgreementSelf(String action, String resolved) {
        String ap = pathOf(action);
        String rp = pathOf(resolved);
        if (rp.equals(ap)) return true;
        if (rp.endsWith("/api/v1/car-service/terms/agreement")) return true;
        return false;
    }

    // 2.5.3: masked Location for logs. Keeps the path and shows only which query keys exist (values never logged).
    // e.g. "?userId=9855...&state=cbt..." -> "?hasUserId=true&hasState=true"
    private String maskedLocationForLog(String location) {
        if (location == null) return "(none)";
        String s = location.trim();
        if (s.isEmpty()) return "(none)";
        int hash = s.indexOf('#');
        if (hash >= 0) s = s.substring(0, hash);
        int q = s.indexOf('?');
        String path = (q >= 0) ? s.substring(0, q) : s;
        if (q < 0) return path.isEmpty() ? "(empty)" : path;
        String query = s.substring(q + 1);
        StringBuilder flags = new StringBuilder();
        String[] parts = query.split("&");
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            if (part.isEmpty()) continue;
            int eq = part.indexOf('=');
            String k = (eq >= 0) ? part.substring(0, eq) : part;
            if (k.isEmpty()) continue;
            if (flags.length() > 0) flags.append('&');
            flags.append("has").append(Character.toUpperCase(k.charAt(0))).append(k.substring(1)).append("=true");
        }
        if (path.isEmpty()) {
            return flags.length() == 0 ? "?(query)" : "?" + flags;
        }
        return flags.length() == 0 ? path : path + "?" + flags;
    }

    // 2.5.3: returns the query string (starting with '?') when url has a non-empty userId parameter, else null.
    private String queryWithUserId(String url) {
        if (url == null) return null;
        String s = url.trim();
        int hash = s.indexOf('#');
        if (hash >= 0) s = s.substring(0, hash);
        int q = s.indexOf('?');
        if (q < 0) return null;
        String query = s.substring(q);
        return queryHasParam(query, "userId") ? query : null;
    }

    private boolean queryHasParam(String query, String name) {
        if (query == null || name == null) return false;
        String s = query.startsWith("?") ? query.substring(1) : query;
        if (s.isEmpty()) return false;
        String[] parts = s.split("&");
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            if (part.isEmpty()) continue;
            int eq = part.indexOf('=');
            String k = (eq >= 0) ? part.substring(0, eq) : part;
            String v = (eq >= 0) ? part.substring(eq + 1) : "";
            if (k.equals(name) && !v.isEmpty()) return true;
        }
        return false;
    }

    // 2.5.3: query (with '?') from the Location or its resolved URL when it carries userId, else null.
    private String consentQueryOf(String location, String resolved) {
        String q = queryWithUserId(location);
        if (q == null) q = queryWithUserId(resolved);
        return q;
    }

    // 2.5.3: redirectPrefix + query, e.g. https://localhost/callback + ?userId=...&state=...
    private String buildConsentUrl(String prefix, String query) {
        if (prefix == null || prefix.isEmpty()) return null;
        String q = (query == null) ? "" : query.trim();
        if (q.startsWith("?")) q = q.substring(1);
        if (q.isEmpty()) return prefix;
        if (prefix.indexOf('?') >= 0) {
            char last = prefix.charAt(prefix.length() - 1);
            return prefix + ((last == '?' || last == '&') ? "" : "&") + q;
        }
        return prefix + "?" + q;
    }

    // 2.5.3: completion URL when the redirect carries a userId query (already-consented account), else null.
    private String consentCompleteUrl(String location, String resolved) {
        String q = consentQueryOf(location, resolved);
        if (q == null) return null;
        String built = buildConsentUrl(redirectPrefix, q);
        if (built != null) return built;
        return (resolved != null && !resolved.isEmpty()) ? resolved : location;
    }

    // 2.5.3: fallback when Location is empty — pull a "?userId=..." query out of an HTML body link (e.g. <a href="?userId=...">).
    private String extractConsentQueryFromBody(String body) {
        if (body == null || body.isEmpty()) return null;
        String b = body.replace("&amp;", "&").replace("&#38;", "&").replace("&#x26;", "&").replace("&#X26;", "&");
        try {
            Matcher hm = Pattern.compile("(?i)href\\s*=\\s*\"([^\"]*)\"|href\\s*=\\s*'([^']*)'").matcher(b);
            while (hm.find()) {
                String cand = (hm.group(1) != null) ? hm.group(1) : hm.group(2);
                String q = queryWithUserId(cand);
                if (q != null) return q;
            }
            Matcher qm = Pattern.compile("\\?(?:[^\\s\"'<>]*&)?userId=[^\\s\"'<>]*").matcher(b);
            if (qm.find()) {
                String q = queryWithUserId(qm.group());
                if (q != null) return q;
            }
        } catch (Exception ignored) {}
        return null;
    }

    private String setCookieName(String header) {
        if (header == null) return null;
        String s = header.trim();
        int semi = s.indexOf(';');
        if (semi >= 0) s = s.substring(0, semi);
        int eq = s.indexOf('=');
        if (eq <= 0) return null;
        return s.substring(0, eq).trim();
    }

    private String joinNames(List<String> names) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < names.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(names.get(i));
        }
        return sb.toString();
    }

    private String readText(InputStream is, int maxBytes) {
        if (is == null) return "";
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int total = 0;
        try {
            int n;
            while ((n = is.read(buf)) > 0) {
                int room = maxBytes - total;
                if (room <= 0) break;
                int take = Math.min(n, room);
                bos.write(buf, 0, take);
                total += take;
            }
        } catch (Exception ignored) {}
        String out = "";
        try {
            out = new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception ignored) {}
        return out;
    }

    private String maskSnippet(String s, int max) {
        if (s == null) return "";
        String out = redact(s);
        out = out.replaceAll("\\s+", " ").trim();
        if (out.length() > max) out = out.substring(0, max) + "...";
        return out;
    }

    private String escapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private String pathOf(String u) {
        if (u == null) return "";
        String out = u;
        int q = out.indexOf('?');
        if (q >= 0) out = out.substring(0, q);
        int h = out.indexOf('#');
        if (h >= 0) out = out.substring(0, h);
        return out;
    }

    private boolean isRedirect(String u) {
        if (u == null || redirectPrefix == null || redirectPrefix.isEmpty()) return false;
        if (!u.startsWith(redirectPrefix)) return false;
        finishWithResult(u);
        return true;
    }

    private void finishWithResult(final String finalUrl) {
        if (responded) return;
        responded = true;
        final PluginCall c = pendingCall;
        pendingCall = null;
        cleanupDialog();
        if (c == null) return;
        JSObject ret = new JSObject();
        ret.put("cancelled", false);
        ret.put("url", finalUrl);
        ret.put("log", buildLogText());
        c.resolve(ret);
    }

    private void finishWithCancel() {
        if (responded) return;
        responded = true;
        final PluginCall c = pendingCall;
        pendingCall = null;
        cleanupDialog();
        if (c == null) return;
        JSObject ret = new JSObject();
        ret.put("cancelled", true);
        ret.put("log", buildLogText());
        c.resolve(ret);
    }

    private void finishWithError(String msg) {
        if (responded) return;
        responded = true;
        final PluginCall c = pendingCall;
        pendingCall = null;
        cleanupDialog();
        if (c == null) return;
        JSObject data = new JSObject();
        data.put("log", buildLogText());
        c.reject(msg, "KIA_OAUTH_ERROR", data);
    }

    private void cleanupDialog() {
        final Dialog d = this.dialog;
        final WebView wv = this.webView;
        this.dialog = null;
        this.webView = null;
        try {
            CookieManager.getInstance().flush();
        } catch (Exception ignored) {}
        if (d != null) {
            try {
                d.setOnCancelListener(null);
                d.dismiss();
            } catch (Exception ignored) {}
        }
        if (wv != null) {
            try {
                wv.stopLoading();
                new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            wv.destroy();
                        } catch (Exception ignored) {}
                    }
                }, 600);
            } catch (Exception ignored) {}
        }
    }

    private void addLog(String line) {
        if (line == null) return;
        String s = line.replace('\r', ' ').replace('\n', ' ').trim();
        if (s.isEmpty()) return;
        s = redact(s);
        if (s.length() > 300) s = s.substring(0, 300) + "...";
        synchronized (logs) {
            logs.add(s);
            while (logs.size() > MAX_LOG_LINES) logs.remove(0);
        }
    }

    private String redact(String s) {
        String out = s;
        try {
            out = out.replaceAll("(?i)bearer\\s+[A-Za-z0-9._~+/=-]+", "Bearer ***");
            out = out.replaceAll("(?i)(access_token|refresh_token|token|session\\.sig|session|_ca_AOC)(=|%3D|\":\\s*\"?)[^&;\\s\"',}]+", "$1$2***");
        } catch (Exception ignored) {}
        return out;
    }

    private String cookieNames(String header) {
        if (header == null || header.trim().isEmpty()) return "(none)";
        StringBuilder sb = new StringBuilder();
        String[] parts = header.split(";");
        for (int i = 0; i < parts.length; i++) {
            String n = parts[i].trim();
            int eq = n.indexOf('=');
            if (eq > 0) n = n.substring(0, eq).trim();
            if (n.isEmpty()) continue;
            if (sb.length() > 0) sb.append(",");
            sb.append(n);
        }
        return sb.length() == 0 ? "(none)" : sb.toString();
    }

    private String buildLogText() {
        StringBuilder sb = new StringBuilder();
        synchronized (logs) {
            for (int i = 0; i < logs.size(); i++) {
                sb.append(logs.get(i)).append('\n');
            }
        }
        String s = sb.toString();
        if (s.length() > MAX_LOG_CHARS) {
            s = s.substring(s.length() - MAX_LOG_CHARS);
        }
        return s;
    }

    private int dp(Activity activity, int value) {
        return (int) (value * activity.getResources().getDisplayMetrics().density);
    }
}
