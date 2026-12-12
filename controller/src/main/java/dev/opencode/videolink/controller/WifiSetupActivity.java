package dev.opencode.videolink.controller;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 被控端换 WiFi 的引导页（无屏幕开发板）。
 *
 * 自动化的部分：
 *   1. 如果当前还连得到板子，发 {"cmd":"wifi"} 让它停流、进强制配网热点；
 *   2. App 自动加入开放热点 VideoLink-Pi，并 bindProcessToNetwork，
 *      防止 Android 因为“无互联网”又切回移动数据；
 *   3. 从板子读取已保存的 WiFi 和扫描结果，用户选一个/输密码；
 *   4. POST /connect 让板子连接，轮询 /status.json；
 *   5. 板子切走后，App 自动切到同一个新 WiFi；
 *   6. 启动 ControllerActivity，自动发现/连接板子的新 IP。
 *
 * 需要人工确认的部分（系统限制）：Android 的 WiFi 连接弹窗、密码输入。
 */
public class WifiSetupActivity extends Activity {
    private static final String TAG = "VideoLinkWifi";
    private static final String AP_SSID = "VideoLink-Pi";
    private static final String AP_HOST = "10.42.0.1";
    private static final int NOTIFY_TIMEOUT_MS = 1600;
    private static final int JOIN_AP_TIMEOUT_MS = 30000;
    private static final int PROVISION_TIMEOUT_MS = 90000;
    private static final int JOIN_WIFI_TIMEOUT_MS = 30000;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();

    private TextView tvStatus;
    private TextView tvDetail;
    private Button btnStart;
    private Button btnCancel;

    private WifiManager wifi;
    private ConnectivityManager cm;
    private ConnectivityManager.NetworkCallback netCallback;
    private Network wifiNetwork;
    private boolean bindToWifi;
    private int oldNetId = -1;
    private String oldSsid = "";
    private String hotspotSsid = "";
    private boolean busy;

    private String targetSsid = "";
    private String targetPsk = "";
    private String targetCon = "";
    private boolean targetIsHotspot;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        wifi = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        WifiInfo info = wifi == null ? null : wifi.getConnectionInfo();
        if (info != null) {
            oldNetId = info.getNetworkId();
            oldSsid = cleanSsid(info.getSSID());
        }
        hotspotSsid = readHotspotSsid();
        registerWifiCallback();
        setContentView(buildUi());
        setStatus("被控端换 WiFi",
                "点「开始」后，App 会先通知板子进入配网热点，再引导你选择新 WiFi。\n\n"
                        + "如果板子已经离线，直接点「开始」；如果热点没出现，给板子断电重启，等 VideoLink-Pi 出现。");
    }

    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(0xFF0B0D12);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        root.setPadding(pad, pad, pad, pad);
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView title = new TextView(this);
        title.setText("被控端换 WiFi");
        title.setTextColor(Color.WHITE);
        title.setTextSize(24);
        title.setGravity(Gravity.START);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText("无屏幕开发板配网引导");
        sub.setTextColor(0xFF8AB4F8);
        sub.setTextSize(13);
        sub.setPadding(0, dp(4), 0, dp(18));
        root.addView(sub);

        tvStatus = new TextView(this);
        tvStatus.setTextColor(0xFFE8EAED);
        tvStatus.setTextSize(17);
        tvStatus.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        root.addView(tvStatus);

        tvDetail = new TextView(this);
        tvDetail.setTextColor(0xFF9AA0A6);
        tvDetail.setTextSize(14);
        tvDetail.setLineSpacing(dp(4), 1f);
        tvDetail.setPadding(0, dp(10), 0, dp(20));
        root.addView(tvDetail);

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setPadding(0, dp(8), 0, 0);

        btnStart = new Button(this);
        btnStart.setText("开始");
        btnStart.setTextSize(16);
        btnStart.setTextColor(Color.WHITE);
        btnStart.setAllCaps(false);
        btnStart.setBackground(round(0xFF2F6FED, dp(14)));
        btnStart.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startFlow();
            }
        });
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(0,
                dp(52), 1.4f);
        buttons.addView(btnStart, blp);

        btnCancel = new Button(this);
        btnCancel.setText("取消");
        btnCancel.setTextSize(16);
        btnCancel.setTextColor(Color.WHITE);
        btnCancel.setAllCaps(false);
        btnCancel.setBackground(round(0xFF232A36, dp(14)));
        btnCancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                confirmCancel();
            }
        });
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0,
                dp(52), 1f);
        clp.leftMargin = dp(10);
        buttons.addView(btnCancel, clp);

        root.addView(buttons);

        TextView note = new TextView(this);
        note.setText("说明：配网热点是开放的（VideoLink-Pi），只在板子旁边使用。"
                + "板子连上新 WiFi 后，App 会自动切过去并重新连接。");
        note.setTextColor(0xFF8E8E93);
        note.setTextSize(12);
        note.setPadding(0, dp(18), 0, 0);
        root.addView(note);
        return scroll;
    }

    private GradientDrawable round(int color, int radius) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(radius);
        return g;
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private void setStatus(String status, String detail) {
        if (tvStatus != null) tvStatus.setText(status);
        if (tvDetail != null) tvDetail.setText(detail);
    }

    private void registerWifiCallback() {
        if (cm == null) return;
        try {
            NetworkRequest req = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .build();
            netCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    wifiNetwork = network;
                    if (bindToWifi) bindProcess(true);
                }

                @Override
                public void onLost(Network network) {
                    if (network.equals(wifiNetwork)) wifiNetwork = null;
                }
            };
            cm.registerNetworkCallback(req, netCallback);
        } catch (Exception e) {
            Log.w(TAG, "register callback: " + e.getMessage());
        }
    }

    private void bindProcess(boolean bind) {
        if (Build.VERSION.SDK_INT < 23 || cm == null) return;
        try {
            cm.bindProcessToNetwork(bind ? wifiNetwork : null);
        } catch (Exception e) {
            Log.w(TAG, "bindProcess: " + e.getMessage());
        }
    }

    private void startFlow() {
        if (busy) return;
        busy = true;
        btnStart.setEnabled(false);
        btnStart.setText("进行中…");
        setStatus("正在通知被控端…", "如果板子已经离线，这一步会失败，不影响后面加入 VideoLink-Pi。");
        io.execute(new Runnable() {
            @Override
            public void run() {
                final String warn = notifyPi();
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (warn != null) setStatus("无法直接通知板子", warn + "\n\n继续尝试加入 VideoLink-Pi。");
                        joinAp();
                    }
                });
            }
        });
    }

    private String notifyPi() {
        SharedPreferences p = getSharedPreferences(QrPayload.PREFS, MODE_PRIVATE);
        String host = p.getString("host", "");
        int port = p.getInt("ctrlPort", 5001);
        String token = QrPayload.normalize(p.getString("token", ""));
        if (host.isEmpty() || token.isEmpty()) {
            return "还没有保存被控端地址/配对码。先回上一步用自动发现或扫码连接一次。";
        }
        DatagramSocket s = null;
        try {
            JSONObject body = new JSONObject();
            body.put("cmd", "wifi");
            body.put("seq", System.currentTimeMillis());
            body.put("ts", System.currentTimeMillis());
            String payload = body.toString();
            JSONObject env = new JSONObject();
            env.put("p", payload);
            env.put("sig", hmac(token, payload));
            byte[] msg = env.toString().getBytes("UTF-8");
            s = new DatagramSocket();
            s.setSoTimeout(NOTIFY_TIMEOUT_MS);
            s.send(new DatagramPacket(msg, msg.length,
                    InetAddress.getByName(host), port));
            byte[] buf = new byte[2048];
            DatagramPacket r = new DatagramPacket(buf, buf.length);
            s.receive(r);
            JSONObject j = new JSONObject(new String(r.getData(), 0, r.getLength(), "UTF-8"));
            if (j.optBoolean("ok", false)) return null;
            if ("auth".equals(j.optString("error"))) return "配对码不正确，先重新配对。";
            return "板子返回：" + j.optString("error", "未知错误");
        } catch (Exception e) {
            return "没收到板子回复（" + e.getMessage() + "）。";
        } finally {
            if (s != null) {
                try {
                    s.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private void joinAp() {
        setStatus("正在连接配网热点…",
                "目标：VideoLink-Pi（开放网络，无密码）。\n"
                        + "如果系统弹「无互联网连接」，请选择保持连接。");
        bindToWifi = true;
        io.execute(new Runnable() {
            @Override
            public void run() {
                // MIUI 的 getConnectionInfo/getAllNetworks 可能阻塞 10 秒，
                // 绝不能放在主线程；否则整个引导页会 ANR。
                boolean onAp = isOnApNetwork();
                if (onAp) {
                    // 已经在这个热点上：不要再 disconnect/addNetwork，
                    // MIUI 会拒绝 disconnect，还会弹“开启WIFI”权限框。
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            setStatus("已连接配网热点",
                                    "正在读取板子保存的 WiFi…");
                            fetchNetworks();
                        }
                    });
                    return;
                }
                try {
                    int netId = findConfigured(AP_SSID);
                    if (netId < 0) netId = addNetwork(AP_SSID, "", true);
                    if (netId < 0) {
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                showError("无法自动加入 VideoLink-Pi",
                                        "请到系统 WiFi 设置里手动连接 VideoLink-Pi，然后回来点「重试」。");
                            }
                        });
                        return;
                    }
                    wifi.enableNetwork(netId, true);
                    wifi.reconnect();
                } catch (Exception e) {
                    Log.w(TAG, "join ap: " + e.getMessage());
                }
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        pollAp(0);
                    }
                });
            }
        });
    }

    private void pollAp(final int tries) {
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                io.execute(new Runnable() {
                    @Override
                    public void run() {
                        final boolean onAp = isOnApNetwork();
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                if (onAp) {
                                    bindToWifi = true;
                                    setStatus("已连接配网热点",
                                            "正在读取板子保存的 WiFi 和附近网络…");
                                    fetchNetworks();
                                    return;
                                }
                                if (tries * 700 >= JOIN_AP_TIMEOUT_MS) {
                                    showError("没有连上 VideoLink-Pi",
                                            "请确认板子已进入配网模式（手机 WiFi 列表里能看到 VideoLink-Pi）。\n"
                                                    + "如果板子还没重启，先断电重启，等热点出现后再点「重试」。");
                                    return;
                                }
                                pollAp(tries + 1);
                            }
                        });
                    }
                });
            }
        }, 700);
    }

    private void fetchNetworks() {
        io.execute(new Runnable() {
            @Override
            public void run() {
                // AP 模式下单射频网卡通常扫不了附近 WiFi（/networks.json 会超时）。
                // 先拿板子已保存的网络，配合「手动输入 SSID」已经够用；
                // 扫描结果只作可选增强，不阻塞引导。
                final String saved = httpGet("http://" + AP_HOST + "/saved.json");
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        showChooser(saved, null);
                    }
                });
            }
        });
    }

    private void showChooser(String savedBody, String netsBody) {
        final List<Choice> choices = new ArrayList<Choice>();
        Set<String> savedNames = new HashSet<String>();
        try {
            if (savedBody != null) {
                JSONArray arr = new JSONObject(savedBody).optJSONArray("saved");
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject o = arr.optJSONObject(i);
                        if (o == null) continue;
                        String name = o.optString("name", "").trim();
                        if (name.isEmpty() || name.equals(AP_SSID)) continue;
                        String ssid = o.optString("ssid", name).trim();
                        if (ssid.isEmpty()) ssid = name;
                        savedNames.add(name);
                        choices.add(new Choice("已保存：" + name, ssid, name, "", true, false));
                    }
                }
            }
            if (netsBody != null) {
                JSONArray arr = new JSONObject(netsBody).optJSONArray("networks");
                if (arr != null) {
                    Set<String> seen = new HashSet<String>();
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject o = arr.optJSONObject(i);
                        if (o == null) continue;
                        String ssid = o.optString("ssid", "").trim();
                        if (ssid.isEmpty() || ssid.equals(AP_SSID) || !seen.add(ssid)) continue;
                        if (savedNames.contains(ssid)) continue;
                        String sec = o.optString("security", "");
                        int sig = o.optInt("signal", 0);
                        boolean hotspot = !hotspotSsid.isEmpty() && hotspotSsid.equals(ssid);
                        String label = ssid + "  (" + sig + "dBm"
                                + (sec.isEmpty() ? "" : ", " + sec) + ")"
                                + (hotspot ? " · 本机热点" : "");
                        choices.add(new Choice(label, ssid, "", sec, false, false));
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "parse networks: " + e.getMessage());
        }
        choices.add(new Choice("手动输入 SSID…", "", "", "", false, true));

        String[] labels = new String[choices.size()];
        for (int i = 0; i < choices.size(); i++) labels[i] = choices.get(i).label;
        new AlertDialog.Builder(this)
                .setTitle("选择新 WiFi")
                .setItems(labels, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        Choice c = choices.get(which);
                        if (c.manual) {
                            askSsid();
                        } else if (c.saved) {
                            targetSsid = c.ssid;
                            targetCon = c.con;
                            targetPsk = "";
                            targetIsHotspot = false;
                            provision();
                        } else {
                            targetSsid = c.ssid;
                            targetCon = "";
                            targetPsk = "";
                            targetIsHotspot = !hotspotSsid.isEmpty()
                                    && hotspotSsid.equals(c.ssid);
                            if (isOpen(c.security)) {
                                provision();
                            } else {
                                askPassword(c.ssid, "");
                            }
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void askSsid() {
        final EditText input = new EditText(this);
        input.setHint("WiFi 名称（SSID）");
        input.setSingleLine(true);
        int pad = dp(18);
        input.setPadding(pad, dp(8), pad, dp(8));
        new AlertDialog.Builder(this)
                .setTitle("手动输入 WiFi")
                .setMessage("输入板子要连接的网络名称。")
                .setView(input)
                .setPositiveButton("下一步", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        String ssid = input.getText().toString().trim();
                        if (ssid.isEmpty()) {
                            showError("SSID 为空", "请重新输入。");
                            return;
                        }
                        targetSsid = ssid;
                        targetCon = "";
                        targetPsk = "";
                        targetIsHotspot = !hotspotSsid.isEmpty() && hotspotSsid.equals(ssid);
                        askPassword(ssid, "");
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void askPassword(final String ssid, String preset) {
        final EditText input = new EditText(this);
        input.setHint("WiFi 密码（8–63 位，开放网络留空）");
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        if (!TextUtils.isEmpty(preset)) input.setText(preset);
        int pad = dp(18);
        input.setPadding(pad, dp(8), pad, dp(8));
        new AlertDialog.Builder(this)
                .setTitle("连接 " + ssid)
                .setMessage("输入 WiFi 密码。板子会用它连接；App 之后也会自动加入这个网络。")
                .setView(input)
                .setPositiveButton("连接", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        String psk = input.getText().toString();
                        if (!psk.isEmpty() && (psk.length() < 8 || psk.length() > 63)) {
                            showError("密码长度不对", "WPA/WPA2 密码应为 8–63 位。");
                            return;
                        }
                        targetPsk = psk;
                        provision();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void provision() {
        setStatus("正在让板子连接「" + targetSsid + "」…",
                "最多 90 秒。成功后热点会消失，手机会自动切到新 WiFi。");
        final String form = buildForm();
        io.execute(new Runnable() {
            @Override
            public void run() {
                httpPost("http://" + AP_HOST + "/connect", form);
            }
        });
        pollProvision(System.currentTimeMillis() + PROVISION_TIMEOUT_MS);
    }

    private String buildForm() {
        StringBuilder sb = new StringBuilder();
        if (!targetCon.isEmpty()) {
            sb.append("con=").append(enc(targetCon));
        } else {
            sb.append("ssid=").append(enc(targetSsid));
            if (!targetPsk.isEmpty()) sb.append("&psk=").append(enc(targetPsk));
        }
        return sb.toString();
    }

    private void pollProvision(final long deadline) {
        if (System.currentTimeMillis() > deadline) {
            showError("配网超时",
                    "板子一直没连上「" + targetSsid + "」。检查密码/信号后重试，或换一个网络。");
            return;
        }
        io.execute(new Runnable() {
            @Override
            public void run() {
                final String body = httpGet("http://" + AP_HOST + "/status.json");
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (body == null) {
                            if (!AP_SSID.equals(currentSsid())) {
                                // 热点已经消失，通常说明板子切到新网络了
                                onProvisioned();
                            } else {
                                ui.postDelayed(new Runnable() {
                                    @Override
                                    public void run() {
                                        pollProvision(deadline);
                                    }
                                }, 1000);
                            }
                            return;
                        }
                        try {
                            JSONObject j = new JSONObject(body);
                            String err = j.optString("error", "");
                            if (!err.isEmpty()) {
                                showError("板子连不上「" + targetSsid + "」", err);
                                return;
                            }
                            if (j.optBoolean("provisioned", false)
                                    && "connected".equals(j.optString("wlan"))) {
                                onProvisioned();
                                return;
                            }
                        } catch (Exception ignored) {
                        }
                        ui.postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                pollProvision(deadline);
                            }
                        }, 1000);
                    }
                });
            }
        });
    }

    private void onProvisioned() {
        bindToWifi = false;
        bindProcess(false);
        if (targetIsHotspot || (!hotspotSsid.isEmpty() && hotspotSsid.equals(targetSsid))) {
            setStatus("板子已连上本机热点", "正在启动控制端…");
            startController();
            return;
        }
        joinTargetWifi();
    }

    private void joinTargetWifi() {
        setStatus("正在切换到新 WiFi…",
                "目标：" + targetSsid + "。如果系统弹窗，请允许连接。");
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    if (wifi != null && !wifi.isWifiEnabled()) wifi.setWifiEnabled(true);
                    int netId = findConfigured(targetSsid);
                    if (netId < 0) netId = addNetwork(targetSsid, targetPsk, targetPsk.isEmpty());
                    if (netId < 0) {
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                manualJoinDialog("无法自动加入 WiFi「" + targetSsid + "」",
                                        "请到系统 WiFi 设置手动连接，然后回来点「已连接，继续」。");
                            }
                        });
                        return;
                    }
                    wifi.disconnect();
                    wifi.enableNetwork(netId, true);
                    wifi.reconnect();
                } catch (Exception e) {
                    Log.w(TAG, "join target: " + e.getMessage());
                }
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        pollTargetWifi(0);
                    }
                });
            }
        });
    }

    private void pollTargetWifi(final int tries) {
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                io.execute(new Runnable() {
                    @Override
                    public void run() {
                        final boolean onWifi = isOnAnyWifi() && !isOnApNetwork();
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                if (onWifi) {
                                    setStatus("已连接到 " + targetSsid,
                                            "正在启动控制端，自动发现板子…");
                                    startController();
                                    return;
                                }
                                if (tries * 700 >= JOIN_WIFI_TIMEOUT_MS) {
                                    manualJoinDialog("还没连上「" + targetSsid + "」",
                                            "可以到系统 WiFi 设置手动连接，然后回来点「已连接，继续」。");
                                    return;
                                }
                                pollTargetWifi(tries + 1);
                            }
                        });
                    }
                });
            }
        }, 700);
    }

    private void manualJoinDialog(String title, String msg) {
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(msg)
                .setPositiveButton("已连接，继续", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        startController();
                    }
                })
                .setNeutralButton("打开 WiFi 设置", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        try {
                            startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS));
                        } catch (Exception e) {
                            Toast.makeText(WifiSetupActivity.this,
                                    "无法打开 WiFi 设置", Toast.LENGTH_SHORT).show();
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void startController() {
        bindToWifi = false;
        bindProcess(false);
        Intent i = new Intent();
        i.setClassName(this, "dev.opencode.videolink.controller.ControllerActivity");
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        startActivity(i);
        finish();
    }

    private void confirmCancel() {
        new AlertDialog.Builder(this)
                .setTitle("停止配网？")
                .setMessage("会停止引导，并尝试恢复原来的 WiFi。")
                .setPositiveButton("停止", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        cancelFlow();
                    }
                })
                .setNegativeButton("继续配网", null)
                .show();
    }

    private void cancelFlow() {
        bindToWifi = false;
        bindProcess(false);
        try {
            if (oldNetId >= 0 && wifi != null) {
                wifi.enableNetwork(oldNetId, true);
                wifi.reconnect();
            } else if (wifi != null && !TextUtils.isEmpty(oldSsid)) {
                int id = findConfigured(oldSsid);
                if (id >= 0) {
                    wifi.enableNetwork(id, true);
                    wifi.reconnect();
                }
            }
        } catch (Exception ignored) {
        }
        finish();
    }

    private void showError(String title, String msg) {
        busy = false;
        btnStart.setEnabled(true);
        btnStart.setText("重试");
        setStatus(title, msg);
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(msg)
                .setPositiveButton("重试", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        startFlow();
                    }
                })
                .setNegativeButton("取消", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        cancelFlow();
                    }
                })
                .show();
    }

    private boolean isOnApNetwork() {
        if (cm == null) return false;
        try {
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities nc = cm.getNetworkCapabilities(n);
                if (nc == null || !nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    continue;
                }
                LinkProperties lp = cm.getLinkProperties(n);
                if (lp == null) continue;
                for (LinkAddress la : lp.getLinkAddresses()) {
                    InetAddress a = la.getAddress();
                    if (a instanceof Inet4Address
                            && a.getHostAddress().startsWith("10.42.0.")) {
                        wifiNetwork = n;
                        return true;
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "isOnAp: " + e.getMessage());
        }
        return false;
    }

    private boolean isOnAnyWifi() {
        if (cm == null) return false;
        try {
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities nc = cm.getNetworkCapabilities(n);
                if (nc == null || !nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    continue;
                }
                LinkProperties lp = cm.getLinkProperties(n);
                if (lp != null && !lp.getLinkAddresses().isEmpty()) return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    /** 找到当前 WiFi 的 Network 对象（Android 9 没有 WifiNetworkSpecifier 的返回值）。 */
    private Network findWifiNetwork() {
        if (cm == null) return null;
        try {
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities nc = cm.getNetworkCapabilities(n);
                if (nc == null || !nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    continue;
                }
                LinkProperties lp = cm.getLinkProperties(n);
                if (lp != null && "wlan0".equals(lp.getInterfaceName())) return n;
            }
        } catch (Exception e) {
            Log.w(TAG, "find wifi network: " + e.getMessage());
        }
        return null;
    }

    private String currentSsid() {
        try {
            if (wifi == null) return "";
            WifiInfo info = wifi.getConnectionInfo();
            return info == null ? "" : cleanSsid(info.getSSID());
        } catch (Exception e) {
            return "";
        }
    }

    private int findConfigured(String ssid) {
        try {
            List<WifiConfiguration> list = wifi.getConfiguredNetworks();
            if (list == null) return -1;
            for (WifiConfiguration c : list) {
                if (cleanSsid(c.SSID).equals(ssid)) return c.networkId;
            }
        } catch (Exception e) {
            Log.w(TAG, "configured: " + e.getMessage());
        }
        return -1;
    }

    private int addNetwork(String ssid, String psk, boolean open) {
        try {
            WifiConfiguration c = new WifiConfiguration();
            c.SSID = "\"" + ssid + "\"";
            if (open || TextUtils.isEmpty(psk)) {
                c.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE);
            } else {
                c.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK);
                c.preSharedKey = "\"" + psk + "\"";
            }
            return wifi.addNetwork(c);
        } catch (Exception e) {
            Log.w(TAG, "addNetwork: " + e.getMessage());
            return -1;
        }
    }

    private String readHotspotSsid() {
        try {
            java.lang.reflect.Method m = WifiManager.class.getMethod("getWifiApConfiguration");
            Object o = m.invoke(wifi);
            if (o instanceof WifiConfiguration) {
                return cleanSsid(((WifiConfiguration) o).SSID);
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    private static String cleanSsid(String s) {
        if (s == null) return "";
        s = s.trim();
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            s = s.substring(1, s.length() - 1);
        }
        if (s.equals("<unknown ssid>") || s.equals("0x")) return "";
        return s;
    }

    private static boolean isOpen(String security) {
        if (security == null || security.isEmpty()) return true;
        String s = security.toUpperCase(Locale.US);
        return s.contains("OPEN") || s.contains("NONE") || s.contains("--");
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s == null ? "" : s, "UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    private static String hmac(String key, String msg) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes("UTF-8"), "HmacSHA256"));
            byte[] out = mac.doFinal(msg.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (byte b : out) sb.append(String.format(Locale.US, "%02x", b & 0xFF));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private HttpURLConnection open(String url) throws Exception {
        // 直接用默认路由：手机已经连在 VideoLink-Pi 上，浏览器能打开
        // 10.42.0.1；强行 bind 到某个 Network 反而可能选到旧 Router。
        return (HttpURLConnection) new URL(url).openConnection();
    }

    private String httpGet(String url) {
        HttpURLConnection c = null;
        try {
            c = open(url);
            c.setConnectTimeout(4000);
            c.setReadTimeout(8000);
            c.setRequestMethod("GET");
            int code = c.getResponseCode();
            if (code != 200) {
                Log.w(TAG, "httpGet " + url + " -> " + code);
                return null;
            }
            String body = read(c.getInputStream());
            Log.i(TAG, "httpGet " + url + " -> " + body.length() + " bytes");
            return body;
        } catch (Exception e) {
            Log.w(TAG, "httpGet " + url + " failed: " + e);
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private String httpPost(String url, String form) {
        HttpURLConnection c = null;
        try {
            c = open(url);
            c.setConnectTimeout(4000);
            c.setReadTimeout(8000);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            byte[] data = form.getBytes("UTF-8");
            c.setFixedLengthStreamingMode(data.length);
            OutputStream out = c.getOutputStream();
            out.write(data);
            out.close();
            return read(c.getInputStream());
        } catch (Exception e) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static String read(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        in.close();
        return out.toString("UTF-8");
    }

    @Override
    protected void onDestroy() {
        if (cm != null && netCallback != null) {
            try {
                cm.unregisterNetworkCallback(netCallback);
            } catch (Exception ignored) {
            }
        }
        bindProcess(false);
        io.shutdownNow();
        super.onDestroy();
    }

    private static final class Choice {
        final String label;
        final String ssid;
        final String con;
        final String security;
        final boolean saved;
        final boolean manual;

        Choice(String label, String ssid, String con, String security,
               boolean saved, boolean manual) {
            this.label = label;
            this.ssid = ssid;
            this.con = con;
            this.security = security;
            this.saved = saved;
            this.manual = manual;
        }
    }
}
