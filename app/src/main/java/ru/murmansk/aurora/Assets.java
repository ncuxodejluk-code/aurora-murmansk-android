package ru.murmansk.aurora;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.webkit.WebResourceResponse;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;

/** Отдаёт страницы интерфейса из папки assets/web с правильными типами файлов. */
final class Assets {
    private static volatile String version;

    private Assets() {
    }

    /**
     * Отдаёт файл из assets. ETag привязан к версии установленного APK:
     * при обновлении приложения страницы получат новые файлы, а не старые из кэша.
     */
    static WebResourceResponse serve(Context ctx, String path, String ifNoneMatch) {
        if (path == null || path.isEmpty() || "/".equals(path)) path = "/index.html";
        if (path.contains("..") || path.contains("\\")) return notFound();
        String mime = mime(path);
        boolean text = mime.startsWith("text/") || mime.endsWith("json") || mime.endsWith("svg+xml");
        String etag = "\"" + assetVersion(ctx) + "\"";
        Map<String, String> headers = new HashMap<>();
        headers.put("Cache-Control", "no-cache");
        headers.put("ETag", etag);
        if (ifNoneMatch != null && etag.equals(ifNoneMatch.trim())) {
            return new WebResourceResponse(mime, text ? "utf-8" : null, 304, "Not Modified", headers,
                    new ByteArrayInputStream(new byte[0]));
        }
        try {
            InputStream in = ctx.getAssets().open("web" + path);
            return new WebResourceResponse(mime, text ? "utf-8" : null, 200, "OK", headers, in);
        } catch (IOException e) {
            return notFound();
        }
    }

    private static String assetVersion(Context ctx) {
        String v = version;
        if (v != null) return v;
        try {
            PackageInfo p = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            long code = Build.VERSION.SDK_INT >= 28 ? p.getLongVersionCode() : legacyVersionCode(p);
            v = code + "-" + p.lastUpdateTime;
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            v = "1";
        }
        version = v;
        return v;
    }

    @SuppressWarnings("deprecation")
    private static long legacyVersionCode(PackageInfo p) {
        return p.versionCode;
    }

    static WebResourceResponse notFound() {
        Map<String, String> headers = new HashMap<>();
        return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", headers,
                new ByteArrayInputStream(new byte[0]));
    }

    private static String mime(String path) {
        String p = path.toLowerCase();
        if (p.endsWith(".html")) return "text/html";
        if (p.endsWith(".js")) return "text/javascript";
        if (p.endsWith(".css")) return "text/css";
        if (p.endsWith(".json")) return "application/json";
        if (p.endsWith(".woff2")) return "font/woff2";
        if (p.endsWith(".woff")) return "font/woff";
        if (p.endsWith(".png")) return "image/png";
        if (p.endsWith(".svg")) return "image/svg+xml";
        if (p.endsWith(".txt")) return "text/plain";
        return "application/octet-stream";
    }
}
