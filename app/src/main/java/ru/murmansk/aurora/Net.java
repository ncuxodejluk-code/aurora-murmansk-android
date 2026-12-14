package ru.murmansk.aurora;

import android.net.Uri;
import android.os.SystemClock;
import android.webkit.WebResourceResponse;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * Загружает данные NOAA, NASA, Open-Meteo и MET Norway по просьбе страницы.
 * Запросы идут из приложения, поэтому браузерные ограничения CORS не мешают.
 * Разрешены только сайты-источники.
 */
final class Net {
    private static final String TAG = "AuroraNet";
    private static final Set<String> ALLOWED = new HashSet<>(Arrays.asList(
            "services.swpc.noaa.gov", "ccmc.gsfc.nasa.gov", "api.open-meteo.com", "api.met.no"));
    // MET Norway просит указывать в запросах приложение и контакт.
    private static final String USER_AGENT =
            "AuroraMurmansk/1.0 Android (+https://github.com/ncuxodejluk-code/aurora-murmansk-android)";
    // В JS запросы обрываются через 15/25 с. Java должна успеть раньше, иначе
    // поток shouldInterceptRequest продолжает висеть уже после отмены запроса.
    private static final int CONNECT_TIMEOUT_MS = 3000;
    private static final int READ_TIMEOUT_MS = 4000;
    private static final long TOTAL_TIMEOUT_MS = 10000L;
    private static final int MAX_REDIRECTS = 5;
    private static final int MAX_BODY_BYTES = 8 * 1024 * 1024;
    private static final ScheduledExecutorService WATCHDOG = Executors.newSingleThreadScheduledExecutor(
            new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "AuroraNetWatchdog");
                    t.setDaemon(true);
                    return t;
                }
            });

    private Net() {
    }

    static WebResourceResponse proxy(String target) {
        if (target == null) return error(400, "Bad Request", null);
        long deadline = SystemClock.elapsedRealtime() + TOTAL_TIMEOUT_MS;
        String current = target;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            Uri u = Uri.parse(current);
            if (!allowed(u)) {
                if (hop == 0) return error(403, "Forbidden", null);
                Logs.w(TAG, "редирект на неразрешённый адрес: " + u);
                return error(502, "Bad Gateway", "redirect");
            }
            HttpURLConnection c = null;
            InputStream body = null;
            ScheduledFuture<?> killer = null;
            try {
                long left = deadline - SystemClock.elapsedRealtime();
                if (left <= 0) return error(502, "Bad Gateway", "network");
                c = (HttpURLConnection) new URL(current).openConnection();
                // Редиректы разбираем сами и проверяем каждый адрес по allowlist.
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout((int) Math.min(CONNECT_TIMEOUT_MS, left));
                c.setReadTimeout((int) Math.min(READ_TIMEOUT_MS, left));
                c.setUseCaches(false);
                c.setRequestProperty("Accept", "application/json");
                c.setRequestProperty("User-Agent", USER_AGENT);
                final HttpURLConnection watched = c;
                killer = WATCHDOG.schedule(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            watched.disconnect();
                        } catch (RuntimeException ignored) {
                            // соединение уже закрыто
                        }
                    }
                }, left, TimeUnit.MILLISECONDS);
                int code = c.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String location = c.getHeaderField("Location");
                    if (location == null || location.trim().isEmpty()) {
                        Logs.w(TAG, u.getHost() + u.getPath() + ": редирект без Location");
                        return error(502, "Bad Gateway", "redirect");
                    }
                    String next;
                    try {
                        next = new URL(new URL(current), location.trim()).toString();
                    } catch (IOException e) {
                        Logs.w(TAG, u.getHost() + u.getPath() + ": плохой адрес редиректа " + location);
                        return error(502, "Bad Gateway", "redirect");
                    }
                    Uri nu = Uri.parse(next);
                    if (!allowed(nu)) {
                        Logs.w(TAG, "редирект на неразрешённый адрес: " + nu);
                        return error(502, "Bad Gateway", "redirect");
                    }
                    if (hop == MAX_REDIRECTS) {
                        Logs.w(TAG, u.getHost() + u.getPath() + ": слишком много редиректов");
                        return error(502, "Bad Gateway", "redirect");
                    }
                    current = next;
                    continue;
                }
                if (code != 200) Logs.w(TAG, u.getHost() + u.getPath() + " → " + code);
                body = code >= 400 ? c.getErrorStream() : c.getInputStream();
                if (body == null) body = new ByteArrayInputStream(new byte[0]);
                byte[] data = readBody(body, deadline);
                if (data == null) {
                    Logs.w(TAG, "не успел загрузить: " + u.getHost() + u.getPath());
                    return error(502, "Bad Gateway", "network");
                }
                if (code < 200 || (code >= 300 && code < 400) || code > 599) code = 502;
                String reason = c.getResponseMessage();
                if (reason == null || reason.trim().isEmpty()) reason = code < 400 ? "OK" : "Error";
                Map<String, String> headers = new HashMap<>();
                headers.put("Cache-Control", "no-store");
                return new WebResourceResponse("application/json", "utf-8", code, reason, headers,
                        new ByteArrayInputStream(data));
            } catch (IOException e) {
                Logs.w(TAG, "нет связи: " + u.getHost() + u.getPath() + " — " + describe(e));
                return error(502, "Bad Gateway", "network");
            } finally {
                if (killer != null) killer.cancel(false);
                if (body != null) {
                    try {
                        body.close();
                    } catch (IOException ignored) {
                        // нечего делать
                    }
                }
                if (c != null) c.disconnect();
            }
        }
        return error(502, "Bad Gateway", "redirect");
    }

    private static boolean allowed(Uri u) {
        String host = u.getHost();
        return "https".equals(u.getScheme()) && host != null
                && ALLOWED.contains(host.toLowerCase(Locale.ROOT));
    }

    /** Читает тело целиком и укладывается в общий срок запроса. */
    private static byte[] readBody(InputStream in, long deadline) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] chunk = new byte[16384];
        while (true) {
            if (SystemClock.elapsedRealtime() > deadline) return null;
            int n = in.read(chunk);
            if (n < 0) break;
            if (n == 0) continue;
            if (buf.size() + n > MAX_BODY_BYTES) throw new IOException("слишком большой ответ");
            buf.write(chunk, 0, n);
        }
        return buf.toByteArray();
    }

    /** Понятное описание сетевой ошибки для журнала: по нему видно, блокируют ли сайт. */
    private static String describe(IOException e) {
        String kind;
        if (e instanceof java.net.UnknownHostException) kind = "адрес сайта не найден (DNS)";
        else if (e instanceof java.net.SocketTimeoutException) kind = "сервер не ответил вовремя";
        else if (e instanceof java.net.ConnectException) kind = "соединение отклонено";
        else if (e instanceof javax.net.ssl.SSLException) kind = "сбой защищённого соединения";
        else kind = "сетевая ошибка";
        return kind + " (" + e + ")";
    }

    private static WebResourceResponse error(int code, String reason, String mark) {
        Map<String, String> headers = new HashMap<>();
        headers.put("Cache-Control", "no-store");
        if (mark != null) headers.put("X-Aurora-Error", mark);
        InputStream body = new ByteArrayInputStream(reason.getBytes(StandardCharsets.UTF_8));
        return new WebResourceResponse("text/plain", "utf-8", code, reason, headers, body);
    }
}
