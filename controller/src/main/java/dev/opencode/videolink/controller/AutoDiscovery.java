package dev.opencode.videolink.controller;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.EditText;
import android.widget.TextView;

import org.json.JSONObject;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 同 WiFi 自动发现。
 *
 * 做法和 KDE Connect / LocalSend / QGroundControl 的 UDP 发现类似：
 *   1. 向 255.255.255.255 和每个网卡的定向广播地址发 discover；
 *   2. 同时向“上次连过的地址”发一份单播，路由器禁止广播/AP 隔离时仍有机会；
 *   3. 1.6 秒内收多台设备的回复，去重；只有一台就直接连，多台弹选择框；
 *   4. 没找到就每 3 秒重试（自动发现最多 1 分钟，手动发现 15 秒）。
 *
 * 发现只负责填 IP 和调用现有的 connect()；配对仍走原来的逻辑：
 * 没令牌时 connect() 会自动 pair，令牌失效时 onAuthError 也会自动 pair。
 * 这样开发板没有屏幕也能完成首次连接。
 */
public final class AutoDiscovery {
    private static final String TAG = "VideoLinkDisc";
    private static final int SCAN_MS = 1600;
    private static final int RETRY_MS = 3000;
    private static final int AUTO_ATTEMPTS = 20;
    private static final int MANUAL_ATTEMPTS = 5;

    private static final Handler UI = new Handler(Looper.getMainLooper());
    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);
    private static int attempts = 0;

    private AutoDiscovery() {
    }

    public static void start(Activity activity) {
        start(activity, false);
    }

    public static void start(Activity activity, boolean manual) {
        if (activity == null || activity.isFinishing()) return;
        if (!RUNNING.compareAndSet(false, true)) return;
        attempts = 0;
        scan(activity, manual);
    }

    private static void scan(final Activity activity, final boolean manual) {
        if (activity == null || activity.isFinishing()) {
            RUNNING.set(false);
            return;
        }
        final int port = readPort(activity);
        setState(activity, manual ? "正在扫描同 WiFi 设备…" : "正在自动发现被控端…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                final List<Device> found = discover(activity, port);
                UI.post(new Runnable() {
                    @Override
                    public void run() {
                        onFound(activity, found, manual, port);
                    }
                });
            }
        }, "VideoLinkDiscovery").start();
    }

    private static void onFound(final Activity activity, List<Device> found,
                                boolean manual, final int port) {
        RUNNING.set(false);
        if (activity == null || activity.isFinishing()) return;

        if (found.isEmpty()) {
            attempts++;
            int max = manual ? MANUAL_ATTEMPTS : AUTO_ATTEMPTS;
            if (attempts < max) {
                setState(activity, "未发现设备，3 秒后重试…（" + attempts + "/" + max + "）");
                UI.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        if (activity.isFinishing()) return;
                        if (!RUNNING.compareAndSet(false, true)) return;
                        scan(activity, manual);
                    }
                }, RETRY_MS);
            } else {
                setState(activity, "未发现设备。若路由器开了 AP 隔离，请用「扫描二维码」或直连热点。");
            }
            return;
        }

        if (found.size() == 1) {
            connect(activity, found.get(0), port);
            return;
        }
        showPicker(activity, found, port);
    }

    private static void showPicker(final Activity activity, final List<Device> found,
                                   final int port) {
        final String[] labels = new String[found.size()];
        for (int i = 0; i < found.size(); i++) labels[i] = found.get(i).label();
        new AlertDialog.Builder(activity)
                .setTitle("发现 " + found.size() + " 台设备")
                .setItems(labels, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        connect(activity, found.get(which), port);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private static void connect(Activity activity, Device d, int port) {
        setHost(activity, d.host, port);
        // 没有令牌就先自动配对。这样即使控制端源码里的 connect() 不带
        // pairAndConnect（老版本），无屏幕设备也能首次连上。
        if (readToken(activity).isEmpty()) {
            setState(activity, "发现 " + d.label() + "，自动配对中…");
            String token = autoPair(d.host, port);
            if (token != null && token.length() >= 6) {
                setToken(activity, token);
            } else {
                Log.i(TAG, "auto pair not available, will prompt if needed");
            }
        }
        setState(activity, "发现 " + d.label() + "，连接中…");
        try {
            java.lang.reflect.Method m = activity.getClass().getDeclaredMethod("connect");
            m.setAccessible(true);
            m.invoke(activity);
        } catch (Throwable t) {
            Log.w(TAG, "connect failed", t);
            setState(activity, "连接失败：" + t.getMessage());
        }
    }

    private static String readToken(Activity activity) {
        try {
            EditText e = (EditText) activity.findViewById(id(activity, "etToken"));
            if (e != null) return QrPayload.normalize(e.getText().toString());
        } catch (Exception ignored) {
        }
        return QrPayload.normalize(activity.getSharedPreferences(
                QrPayload.PREFS, Context.MODE_PRIVATE).getString("token", ""));
    }

    private static void setToken(Activity activity, String token) {
        String t = QrPayload.normalize(token);
        try {
            EditText e = (EditText) activity.findViewById(id(activity, "etToken"));
            if (e != null) e.setText(t);   // TextWatcher 会保存
        } catch (Exception ignored) {
        }
        activity.getSharedPreferences(QrPayload.PREFS, Context.MODE_PRIVATE)
                .edit().putString("token", t).apply();
    }

    /** 发一条无签名的 pair，拿到令牌；失败返回 null。 */
    private static String autoPair(String host, int port) {
        DatagramSocket socket = null;
        try {
            socket = new DatagramSocket();
            socket.setSoTimeout(1500);
            JSONObject req = new JSONObject();
            req.put("cmd", "pair");
            req.put("seq", System.currentTimeMillis());
            req.put("ts", System.currentTimeMillis());
            byte[] msg = req.toString().getBytes("UTF-8");
            socket.send(new DatagramPacket(msg, msg.length,
                    InetAddress.getByName(host), port));
            byte[] buf = new byte[2048];
            DatagramPacket p = new DatagramPacket(buf, buf.length);
            socket.receive(p);
            JSONObject j = new JSONObject(new String(p.getData(), 0, p.getLength(), "UTF-8"));
            if (j.optBoolean("ok", false)) {
                String token = QrPayload.normalize(j.optString("token", ""));
                if (token.length() >= 6) return token;
            }
            Log.i(TAG, "pair refused: " + j.optString("error"));
        } catch (Exception e) {
            Log.i(TAG, "pair failed: " + e.getMessage());
        } finally {
            if (socket != null) {
                try {
                    socket.close();
                } catch (Exception ignored) {
                }
            }
        }
        return null;
    }

    /**
     * 扫描一轮。返回按 IP 去重后的设备列表。
     */
    private static List<Device> discover(Context context, int port) {
        final Map<String, Device> out = new LinkedHashMap<String, Device>();
        DatagramSocket socket = null;
        try {
            socket = new DatagramSocket();
            socket.setBroadcast(true);
            socket.setSoTimeout(200);
            byte[] msg = buildDiscover().getBytes("UTF-8");

            List<InetAddress> targets = new ArrayList<InetAddress>();
            try {
                targets.add(InetAddress.getByName("255.255.255.255"));
            } catch (Exception ignored) {
            }
            try {
                Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
                if (nis != null) {
                    for (NetworkInterface ni : Collections.list(nis)) {
                        if (ni == null || !ni.isUp() || ni.isLoopback()) continue;
                        for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                            InetAddress b = ia.getBroadcast();
                            if (b != null) targets.add(b);
                        }
                    }
                }
            } catch (Exception e) {
                Log.d(TAG, "interfaces: " + e.getMessage());
            }
            // 上次连过的地址：广播被禁时仍然可用
            try {
                SharedPreferences p = context.getSharedPreferences(
                        QrPayload.PREFS, Context.MODE_PRIVATE);
                String last = p.getString("host", "");
                if (last != null && !last.isEmpty()) {
                    targets.add(InetAddress.getByName(last));
                }
            } catch (Exception ignored) {
            }

            long start = System.currentTimeMillis();
            long nextSend = start;
            while (System.currentTimeMillis() - start < SCAN_MS) {
                long now = System.currentTimeMillis();
                if (now >= nextSend) {
                    for (InetAddress target : targets) {
                        try {
                            socket.send(new DatagramPacket(msg, msg.length, target, port));
                        } catch (Exception ignored) {
                        }
                    }
                    nextSend = now + 500;
                }
                try {
                    byte[] buf = new byte[2048];
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    socket.receive(p);
                    String text = new String(p.getData(), 0, p.getLength(), "UTF-8");
                    JSONObject j = new JSONObject(text);
                    if (!looksLikeReply(j)) continue;
                    String ip = p.getAddress().getHostAddress();
                    Device d = out.get(ip);
                    if (d == null) {
                        d = new Device();
                        d.host = ip;
                        out.put(ip, d);
                    }
                    d.name = j.optString("name", d.name);
                    d.mode = j.optString("mode", d.mode);
                    d.state = j.optString("state", d.state);
                    d.status = j.optString("status", d.status);
                    d.pairing = j.optBoolean("pairing", d.pairing);
                    d.autoPair = j.optBoolean("auto_pair", d.autoPair);
                } catch (java.net.SocketTimeoutException ignored) {
                } catch (Exception e) {
                    // 局域网里的其它 JSON 广播，忽略
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "discover failed: " + e.getMessage());
        } finally {
            if (socket != null) {
                try {
                    socket.close();
                } catch (Exception ignored) {
                }
            }
        }
        return new ArrayList<Device>(out.values());
    }

    private static String buildDiscover() {
        try {
            JSONObject j = new JSONObject();
            j.put("cmd", "discover");
            j.put("seq", System.currentTimeMillis());
            j.put("ts", System.currentTimeMillis());
            return j.toString();
        } catch (Exception e) {
            return "{\"cmd\":\"discover\"}";
        }
    }

    private static boolean looksLikeReply(JSONObject j) {
        if (j == null) return false;
        if (j.optBoolean("ok", false)) return true;
        return j.has("pairing") || j.has("name") || j.has("state")
                || j.has("status") || j.has("paired");
    }

    private static int readPort(Activity activity) {
        try {
            EditText e = (EditText) activity.findViewById(
                    id(activity, "etCtrlPort"));
            if (e != null) {
                int p = Integer.parseInt(e.getText().toString().trim());
                if (p > 0 && p < 65536) return p;
            }
        } catch (Exception ignored) {
        }
        return 5001;
    }

    private static void setHost(Activity activity, String host, int port) {
        try {
            EditText e = (EditText) activity.findViewById(id(activity, "etSource"));
            if (e != null) e.setText(host);
            EditText p = (EditText) activity.findViewById(id(activity, "etCtrlPort"));
            if (p != null) p.setText(String.valueOf(port));
        } catch (Exception e) {
            Log.w(TAG, "setHost: " + e.getMessage());
        }
    }

    private static void setState(Activity activity, String text) {
        try {
            TextView t = (TextView) activity.findViewById(id(activity, "tvState"));
            if (t != null) t.setText(text);
        } catch (Exception ignored) {
        }
    }

    private static int id(Context context, String name) {
        return context.getResources().getIdentifier(name, "id", context.getPackageName());
    }

    private static final class Device {
        String host = "";
        String name = "";
        String mode = "";
        String state = "";
        String status = "";
        boolean pairing;
        boolean autoPair;

        String label() {
            StringBuilder sb = new StringBuilder();
            if (!name.isEmpty()) sb.append(name);
            if (!host.isEmpty()) {
                if (sb.length() > 0) sb.append(" · ");
                sb.append(host);
            }
            if (!mode.isEmpty()) {
                if (sb.length() > 0) sb.append(" · ");
                sb.append(mode);
            }
            String st = !state.isEmpty() ? state : status;
            if (!st.isEmpty()) {
                if (sb.length() > 0) sb.append(" · ");
                sb.append(st);
            }
            return sb.length() == 0 ? host : sb.toString();
        }
    }
}
