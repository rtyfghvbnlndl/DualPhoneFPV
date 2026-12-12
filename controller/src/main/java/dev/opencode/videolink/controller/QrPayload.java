package dev.opencode.videolink.controller;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.text.TextUtils;
import android.util.Log;

import org.json.JSONObject;

import java.util.Locale;

/**
 * 二维码 / 深链里的连接信息。
 *
 * 支持：
 *   videolink://connect?host=192.168.10.105&port=5001&token=LPZ2CXW4&ssid=VideoLink-Pi&pass=
 *   vl://connect?...
 *   {"host":"...","port":5001,"token":"...","ssid":"...","pass":"..."}
 *   WIFI:S:VideoLink-Pi;T:nopass;P:;;
 *   192.168.10.105:5001:LPZ2CXW4
 *   192.168.10.105:5001
 *   192.168.10.105
 *
 * host 可以为空：这时只保存配对码，让 App 自己广播发现主机。
 * 这样开发板没有屏幕时，可以贴一张只含配对码的二维码。
 */
public final class QrPayload {
    private static final String TAG = "VideoLinkQr";
    public static final String PREFS = "videolink_ctl";

    public String host = "";
    public int port = 5001;
    public String token = "";
    public String ssid = "";
    public String pass = "";
    public String mode = "";
    public String name = "";

    public static QrPayload parse(String raw) {
        if (raw == null) return null;
        String text = raw.trim();
        if (text.isEmpty()) return null;

        if (text.startsWith("{")) {
            try {
                return fromJson(new JSONObject(text));
            } catch (Exception e) {
                Log.w(TAG, "bad json qr: " + e.getMessage());
                return null;
            }
        }
        if (text.startsWith("WIFI:")) {
            return fromWifi(text);
        }
        if (text.startsWith("videolink://") || text.startsWith("vl://")
                || text.startsWith("http://") || text.startsWith("https://")) {
            return fromUri(Uri.parse(text));
        }
        // 兼容手输：host[:port[:token]]
        String[] parts = text.split("[|:]");
        if (parts.length >= 1 && isHostLike(parts[0])) {
            QrPayload p = new QrPayload();
            p.host = parts[0].trim();
            if (parts.length >= 2) {
                try {
                    p.port = Integer.parseInt(parts[1].trim());
                } catch (Exception ignored) {
                }
            }
            if (parts.length >= 3) p.token = normalize(parts[2]);
            return p;
        }
        return null;
    }

    private static QrPayload fromUri(Uri uri) {
        QrPayload p = new QrPayload();
        String host = uri.getQueryParameter("host");
        if ((host == null || host.isEmpty())
                && uri.getScheme() != null && uri.getScheme().startsWith("http")) {
            // http(s)://<host>:<port>/... 这种页面地址
            host = uri.getHost();
        }
        p.host = host == null ? "" : host.trim();
        p.port = parseInt(uri.getQueryParameter("port"), 5001);
        p.token = normalize(first(uri.getQueryParameter("token"),
                uri.getQueryParameter("code")));
        p.ssid = first(uri.getQueryParameter("ssid"),
                uri.getQueryParameter("wifi"));
        p.pass = first(uri.getQueryParameter("pass"),
                uri.getQueryParameter("password"));
        p.mode = first(uri.getQueryParameter("mode"), "");
        p.name = first(uri.getQueryParameter("name"), "");
        if (p.host.isEmpty() && p.token.isEmpty()) return null;
        return p;
    }

    private static QrPayload fromJson(JSONObject j) {
        QrPayload p = new QrPayload();
        p.host = j.optString("host", "").trim();
        p.port = j.optInt("port", 5001);
        p.token = normalize(j.optString("token", j.optString("code", "")));
        p.ssid = j.optString("ssid", j.optString("wifi", ""));
        p.pass = j.optString("pass", j.optString("password", ""));
        p.mode = j.optString("mode", "");
        p.name = j.optString("name", "");
        if (p.host.isEmpty() && p.token.isEmpty()) return null;
        return p;
    }

    private static QrPayload fromWifi(String text) {
        // WIFI:S:SSID;T:WPA;P:pass;;
        QrPayload p = new QrPayload();
        String body = text.substring(5);
        for (String part : body.split(";")) {
            int i = part.indexOf(':');
            if (i <= 0) continue;
            String k = part.substring(0, i).toUpperCase(Locale.US);
            String v = part.substring(i + 1);
            if (k.equals("S")) p.ssid = v;
            else if (k.equals("P")) p.pass = v;
        }
        if (p.ssid.isEmpty()) return null;
        p.host = "10.42.0.1";   // VideoLink 直连热点的固定地址
        return p;
    }

    public void save(Context context) {
        SharedPreferences p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        SharedPreferences.Editor e = p.edit();
        if (host != null && !host.isEmpty()) {
            e.putString("host", host);
            e.putInt("ctrlPort", port > 0 ? port : 5001);
        } else {
            e.remove("host");       // 只给了配对码：让 App 广播发现
        }
        if (token != null && !token.isEmpty()) e.putString("token", token);
        e.putBoolean("auto_connect", true);
        e.apply();
    }

    public static void startController(Activity activity) {
        // 不直接引用 ControllerActivity，避免这个辅助类必须和主 dex 一起编译。
        Intent i = new Intent();
        i.setClassName(activity, "dev.opencode.videolink.controller.ControllerActivity");
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        activity.startActivity(i);
    }

    private static String first(String a, String b) {
        if (a != null && !a.isEmpty()) return a;
        return b == null ? "" : b;
    }

    private static int parseInt(String s, int def) {
        try {
            int v = Integer.parseInt(s);
            return v > 0 && v < 65536 ? v : def;
        } catch (Exception e) {
            return def;
        }
    }

    public static String normalize(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            char c = Character.toUpperCase(raw.charAt(i));
            if ((c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')) sb.append(c);
        }
        return sb.toString();
    }

    private static boolean isHostLike(String s) {
        if (s == null || s.isEmpty()) return false;
        if (s.equals("localhost")) return true;
        return s.matches("[0-9a-zA-Z._-]+");
    }

    public String label() {
        StringBuilder sb = new StringBuilder();
        if (!TextUtils.isEmpty(name)) sb.append(name);
        if (!TextUtils.isEmpty(host)) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append(host);
        }
        if (!TextUtils.isEmpty(mode)) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append(mode);
        }
        return sb.length() == 0 ? "被控端" : sb.toString();
    }
}
