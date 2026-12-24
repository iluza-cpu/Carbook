package com.mycarbook.app;

import android.app.Activity;
import android.app.Dialog;
import android.content.DialogInterface;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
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

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;

@CapacitorPlugin(name = "KiaOAuth")
public class KiaOAuthPlugin extends Plugin {

    private static final int MAX_LOG_LINES = 90;
    private static final int MAX_LOG_CHARS = 6000;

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
        openFlow(call, url, null, null, prefix, title);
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
        JSObject fields = call.getObject("fields", new JSObject());
        String html = buildAutoSubmitForm(action, fields);
        String baseUrl = originOf(action);
        if (baseUrl != null) {
            // 2.5: use the consent page URL itself as the base URL (was just the origin)
            baseUrl = baseUrl + "/web/v1/car-service/";
        }
        openFlow(call, null, html, baseUrl, prefix, title);
    }

    private void openFlow(final PluginCall call, final String url, final String html, final String baseUrl, String prefix, String title) {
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
        final String safeTitle = (title == null) ? "" : title;
        call.setKeepAlive(true);

        activity.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                    showWebDialog(activity, safeTitle, url, html, baseUrl);
                } catch (Exception e) {
                    finishWithError("로그인 창을 열지 못했습니다: " + e.getMessage());
                }
            }
        });
    }

    private void showWebDialog(final Activity activity, String title, String url, String html, String baseUrl) {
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
        } catch (Exception ignored) {}
        wv.addJavascriptInterface(new LogBridge(), "AndroidKia");

        wv.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                if (request != null && request.getUrl() != null) {
                    if (isRedirect(request.getUrl().toString())) {
                        view.stopLoading();
                        return true;
                    }
                }
                return false;
            }

            @Override
            @SuppressWarnings("deprecation")
            public boolean shouldOverrideUrlLoading(WebView view, String u) {
                if (isRedirect(u)) {
                    view.stopLoading();
                    return true;
                }
                return false;
            }

            @Override
            public void onPageStarted(WebView view, String u, Bitmap favicon) {
                if (isRedirect(u)) {
                    view.stopLoading();
                }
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
                    String path = (u == null) ? "" : u.split("\\?")[0];
                    addLog("page: " + path);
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

        if (html != null) {
            wv.loadDataWithBaseURL(baseUrl, html, "text/html", "UTF-8", null);
        } else {
            wv.loadUrl(url);
        }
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

    private String originOf(String action) {
        try {
            Uri uri = Uri.parse(action);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme != null && host != null) return scheme + "://" + host;
        } catch (Exception ignored) {}
        return null;
    }

    private String buildAutoSubmitForm(String action, JSObject fields) {
        StringBuilder sb = new StringBuilder();
        sb.append("<!DOCTYPE html><html><head><meta charset=\"utf-8\">");
        sb.append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">");
        sb.append("<style>body{background:#111827;color:#e5e7eb;font-family:sans-serif;text-align:center;padding:60px 20px;}</style>");
        sb.append("</head><body><p>기아 커넥트 데이터 이용 동의 화면으로 이동 중입니다...</p>");
        sb.append("<form id=\"kiaForm\" method=\"POST\" action=\"").append(escapeAttr(action)).append("\">");
        if (fields != null) {
            Iterator<String> keys = fields.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                String value = fields.optString(key, "");
                sb.append("<input type=\"hidden\" name=\"").append(escapeAttr(key)).append("\" value=\"").append(escapeAttr(value)).append("\" />");
            }
        }
        sb.append("</form><script>document.getElementById('kiaForm').submit();</script></body></html>");
        return sb.toString();
    }

    private String escapeAttr(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
