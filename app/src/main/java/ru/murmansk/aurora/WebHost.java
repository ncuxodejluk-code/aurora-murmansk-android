package ru.murmansk.aurora;

import android.annotation.SuppressLint;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.graphics.Bitmap;
import android.net.Uri;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.webkit.ConsoleMessage;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.util.Map;

/**
 * Настраивает WebView: страницы приложения открываются с адреса
 * https://appassets.androidplatform.net/ и берутся из assets/web,
 * запросы к /net идут в Net, внешние ссылки открываются в браузере.
 */
final class WebHost {
    static final String HOST = "appassets.androidplatform.net";
    static final String BASE = "https://" + HOST + "/";
    static final int BACKGROUND = 0xFF161B3D;
    /** Минимальная версия Chromium в WebView, на которой работает JS интерфейса. */
    static final int MIN_WEBVIEW_MAJOR = 86;
    private static final String TAG = "AuroraWeb";

    /** События загрузки основной страницы (для фоновой проверки и восстановления). */
    interface PageListener {
        void onPageFinished(boolean ok);
        void onPageError(String reason);
    }

    private WebHost() {
    }

    /**
     * Понятное сообщение, если WebView слишком старый (JS интерфейса требует
     * примерно Chromium 86: replaceChildren, ||=, optional chaining и т. п.).
     * Возвращает null, если версия подходит или её не удалось определить.
     */
    static String webViewProblem(WebView view, Context ctx) {
        int major = majorAfter(view.getSettings().getUserAgentString(), "Chrome/");
        if (major <= 0) major = majorAfter(view.getSettings().getUserAgentString(), "Version/");
        if (major <= 0) major = packageMajor();
        if (major > 0 && major < MIN_WEBVIEW_MAJOR) return ctx.getString(R.string.webview_old, major);
        return null;
    }

    private static int majorAfter(String text, String token) {
        if (text == null) return 0;
        int i = text.indexOf(token);
        if (i < 0) return 0;
        i += token.length();
        int end = i;
        while (end < text.length() && Character.isDigit(text.charAt(end))) end++;
        if (end == i) return 0;
        try {
            return Integer.parseInt(text.substring(i, end));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static int packageMajor() {
        try {
            PackageInfo p = WebView.getCurrentWebViewPackage();
            if (p == null || p.versionName == null) return 0;
            int end = 0;
            while (end < p.versionName.length() && Character.isDigit(p.versionName.charAt(end))) end++;
            if (end == 0) return 0;
            return Integer.parseInt(p.versionName.substring(0, end));
        } catch (RuntimeException e) {
            return 0;
        }
    }

    /** Безопасно убирает и уничтожает WebView. Только из главного потока. */
    static void dispose(WebView v) {
        if (v == null) return;
        WebHub.unregister(v);
        ViewParent parent = v.getParent();
        if (parent instanceof ViewGroup) {
            try {
                ((ViewGroup) parent).removeView(v);
            } catch (RuntimeException e) {
                Logs.w(TAG, "не удалось убрать WebView: " + e);
            }
        }
        try {
            v.stopLoading();
        } catch (RuntimeException ignored) {
            // представление уже сломано
        }
        try {
            v.destroy();
        } catch (RuntimeException ignored) {
            // представление уже сломано
        }
    }

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    static void configure(WebView view, Bridge bridge, final Runnable onCrash) {
        configure(view, bridge, onCrash, null);
    }

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    static void configure(WebView view, Bridge bridge, final Runnable onCrash,
                          final PageListener pageListener) {
        final Context app = view.getContext().getApplicationContext();
        WebSettings s = view.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setSupportMultipleWindows(false);
        s.setSupportZoom(false);
        s.setMediaPlaybackRequiresUserGesture(true);
        view.setBackgroundColor(BACKGROUND);
        view.addJavascriptInterface(bridge, "AuroraBridge");

        view.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest req) {
                Uri u = req.getUrl();
                if (!HOST.equals(u.getHost())) return null;
                try {
                    if ("/net".equals(u.getPath())) return Net.proxy(u.getQueryParameter("u"));
                    return Assets.serve(app, u.getPath(), ifNoneMatch(req));
                } catch (RuntimeException e) {
                    Logs.e(TAG, "запрос " + u.getPath(), e);
                    return Assets.notFound();
                }
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) {
                Uri u = req.getUrl();
                if (HOST.equals(u.getHost())) return false;
                String scheme = u.getScheme();
                if ("https".equals(scheme) || "http".equals(scheme)) {
                    try {
                        app.startActivity(new Intent(Intent.ACTION_VIEW, u).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                    } catch (ActivityNotFoundException e) {
                        Logs.w(TAG, "нет браузера для " + u);
                    }
                }
                return true;
            }

            @Override
            public void onPageStarted(WebView v, String url, Bitmap favicon) {
                mainFrameFailed = false;
            }

            private boolean mainFrameFailed;

            @Override
            public void onReceivedError(WebView v, WebResourceRequest req, WebResourceError err) {
                if (!req.isForMainFrame()) return;
                mainFrameFailed = true;
                String reason = err.getDescription() + " (" + err.getErrorCode() + ")";
                Logs.w(TAG, "страница не загрузилась " + req.getUrl() + ": " + reason);
                if (pageListener != null) pageListener.onPageError(reason);
            }

            @Override
            public void onReceivedHttpError(WebView v, WebResourceRequest req, WebResourceResponse res) {
                Uri u = req.getUrl();
                if (!req.isForMainFrame()) {
                    // Недоступный JS-модуль ломает страницу так же, как ошибка
                    // основной страницы: фоновая проверка не должна ждать таймаута.
                    if (pageListener != null && HOST.equals(u.getHost())
                            && u.getPath() != null && u.getPath().endsWith(".js")
                            && res.getStatusCode() >= 400) {
                        String reason = "ресурс " + u.getPath() + ": HTTP " + res.getStatusCode();
                        Logs.w(TAG, reason);
                        pageListener.onPageError(reason);
                    }
                    return;
                }
                mainFrameFailed = true;
                String reason = "HTTP " + res.getStatusCode() + " " + res.getReasonPhrase();
                Logs.w(TAG, "страница " + u + ": " + reason);
                if (pageListener != null) pageListener.onPageError(reason);
            }

            @Override
            public void onPageFinished(WebView v, String url) {
                if (pageListener != null) pageListener.onPageFinished(!mainFrameFailed);
            }

            @Override
            public boolean onRenderProcessGone(WebView v, RenderProcessGoneDetail detail) {
                Logs.w(TAG, "процесс WebView завершился" + (detail.didCrash() ? " со сбоем" : " (нехватка памяти)"));
                dispose(v);
                if (onCrash != null) onCrash.run();
                return true;
            }
        });

        view.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage m) {
                String src = m.sourceId() == null ? "" : m.sourceId().replace(BASE, "");
                String text = "JS " + m.message() + " (" + src + ":" + m.lineNumber() + ")";
                if (m.messageLevel() == ConsoleMessage.MessageLevel.ERROR) Logs.e(TAG, text, null);
                else if (m.messageLevel() == ConsoleMessage.MessageLevel.WARNING) Logs.w(TAG, text);
                else Logs.i(TAG, text);
                return true;
            }
        });
    }

    private static String ifNoneMatch(WebResourceRequest req) {
        Map<String, String> headers = req.getRequestHeaders();
        if (headers == null) return null;
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if ("if-none-match".equalsIgnoreCase(e.getKey())) return e.getValue();
        }
        return null;
    }
}
