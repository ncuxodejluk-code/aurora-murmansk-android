package ru.murmansk.aurora;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Insets;
import android.os.Build;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.webkit.WebView;
import android.widget.FrameLayout;
import android.widget.TextView;

/** Единственный экран: прогноз сияния в WebView. */
public class MainActivity extends Activity {
    private static final int REQ_NOTIFICATIONS = 7;
    private static final int MAX_WEBVIEW_RECOVERIES = 3;
    private static final long RECOVERY_WINDOW_MS = 60_000L;
    private WebView web;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Logs.init(this);
        Store.init(this);
        // После сбоя сначала показываем журнал, чтобы его можно было отправить.
        if (Logs.hasNewCrash()) {
            openLogs(true);
            return;
        }
        drawBehindSystemBars();

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(WebHost.BACKGROUND);
        try {
            web = new WebView(this);
        } catch (RuntimeException e) {
            Logs.e("AuroraMain", "не удалось создать WebView", e);
            openLogs(true);
            return;
        }
        String problem = WebHost.webViewProblem(web, this);
        if (problem != null) {
            Logs.w("AuroraMain", "WebView старой версии: " + problem);
            WebHost.dispose(web);
            web = null;
            showMessage(problem);
            return;
        }
        root.addView(web, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
        padForSystemBars(root);

        WebHost.configure(web, new Bridge(this, web, null), new Runnable() {
            @Override
            public void run() {
                // WebHost уже убрал и уничтожил сломанный WebView.
                web = null;
                recoverAfterRenderCrash();
            }
        }, new WebHost.PageListener() {
            @Override
            public void onPageFinished(boolean ok) {
                // Счётчик попыток здесь не сбрасываем: если кривой WebView успел
                // загрузить страницу, но снова упал в пределах окна, это тот же
                // цикл сбоев. Счётчик сам истекает по времени в recoverAfterRenderCrash().
            }

            @Override
            public void onPageError(String reason) {
                Logs.w("AuroraMain", "страница не загрузилась: " + reason);
            }
        });
        WebHub.register(web);
        web.loadUrl(WebHost.BASE + "index.html");
        Logs.i("AuroraMain", "экран открыт");

        askForNotificationsOnce();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (web != null) {
            web.onResume();
            web.evaluateJavascript("window.__auroraResume&&window.__auroraResume()", null);
        }
    }

    @Override
    protected void onPause() {
        if (web != null) web.onPause();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (web != null) {
            WebHost.dispose(web);
            web = null;
        }
        super.onDestroy();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (web != null && web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code == REQ_NOTIFICATIONS && web != null) {
            web.evaluateJavascript("window.__auroraResume&&window.__auroraResume()", null);
        }
    }

    private void openLogs(boolean afterCrash) {
        startActivity(new Intent(this, LogActivity.class).putExtra(LogActivity.EXTRA_AFTER_CRASH, afterCrash));
        finish();
    }

    /** Повторный сбой процесса WebView: пересоздаём экран, но не бесконечно. */
    private void recoverAfterRenderCrash() {
        SharedPreferences prefs = getSharedPreferences("app", MODE_PRIVATE);
        long now = System.currentTimeMillis();
        long last = prefs.getLong("webRecoveryAt", 0L);
        int attempts = now - last > RECOVERY_WINDOW_MS ? 0 : prefs.getInt("webRecoveries", 0);
        if (attempts >= MAX_WEBVIEW_RECOVERIES) {
            Logs.e("AuroraMain", "WebView падает повторно — открываю журнал", null);
            openLogs(true);
            return;
        }
        prefs.edit().putInt("webRecoveries", attempts + 1).putLong("webRecoveryAt", now).apply();
        recreate();
    }

    /** Понятное сообщение вместо пустого экрана (например, на старом WebView). */
    private void showMessage(String message) {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(WebHost.BACKGROUND);
        TextView text = new TextView(this);
        text.setText(message);
        text.setTextColor(0xFFE8EEF7);
        text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        text.setLineSpacing(0, 1.25f);
        int pad = Math.round(24 * getResources().getDisplayMetrics().density);
        text.setPadding(pad, pad, pad, pad);
        root.addView(text, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
        padForSystemBars(root);
    }

    /** Единственное разрешение приложения — уведомления; спрашиваем один раз при первом запуске. */
    private void askForNotificationsOnce() {
        if (Build.VERSION.SDK_INT < 33) return;
        SharedPreferences prefs = getSharedPreferences("app", MODE_PRIVATE);
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
            // Разрешение уже выдано — при смене состояния (например, после
            // восстановления данных) флаг не должен мешать спросить ещё раз.
            if (prefs.getBoolean("askedNotifications", false)) {
                prefs.edit().putBoolean("askedNotifications", false).apply();
            }
            return;
        }
        if (prefs.getBoolean("askedNotifications", false)) return;
        prefs.edit().putBoolean("askedNotifications", true).apply();
        requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFICATIONS);
    }

    @SuppressWarnings("deprecation")
    private void drawBehindSystemBars() {
        Window w = getWindow();
        w.setStatusBarColor(Color.TRANSPARENT);
        w.setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(false);
        } else {
            w.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
    }

    /** Отступы под строку состояния, панель навигации, вырез экрана и клавиатуру. */
    private void padForSystemBars(View root) {
        root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            @SuppressWarnings("deprecation")
            public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                int left;
                int top;
                int right;
                int bottom;
                if (Build.VERSION.SDK_INT >= 30) {
                    Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                    Insets ime = insets.getInsets(WindowInsets.Type.ime());
                    left = bars.left;
                    top = bars.top;
                    right = bars.right;
                    bottom = Math.max(bars.bottom, ime.bottom);
                } else {
                    left = insets.getSystemWindowInsetLeft();
                    top = insets.getSystemWindowInsetTop();
                    right = insets.getSystemWindowInsetRight();
                    bottom = insets.getSystemWindowInsetBottom();
                }
                v.setPadding(left, top, right, bottom);
                return insets;
            }
        });
        root.requestApplyInsets();
    }
}
