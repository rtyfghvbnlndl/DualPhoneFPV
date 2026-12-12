package dev.opencode.videolink.controller;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.view.View;

/**
 * 「发现」按钮的连接入口：
 *   同 WiFi 自动发现 / 扫描二维码 / 手动输入。
 *
 * 开发板没有屏幕时，二维码可以由板子上的 HTTP 页面显示，或者打印成贴纸；
 * 同 WiFi 自动发现则完全不需要配对码（首次连接自动 pair）。
 */
public final class ConnectionUi {
    private ConnectionUi() {
    }

    public static void show(final Activity activity) {
        if (activity == null || activity.isFinishing()) return;
        final String[] items = new String[]{
                "同 WiFi 自动发现",
                "扫描二维码",
                "被控端换 WiFi（引导）",
                "手动输入 IP / 配对码"
        };
        new AlertDialog.Builder(activity)
                .setTitle("连接被控端")
                .setItems(items, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        if (which == 0) {
                            AutoDiscovery.start(activity, true);
                        } else if (which == 1) {
                            activity.startActivity(new Intent(activity, QrScanActivity.class));
                        } else if (which == 2) {
                            activity.startActivity(new Intent(activity, WifiSetupActivity.class));
                        } else {
                            View panel = activity.findViewById(
                                    activity.getResources().getIdentifier(
                                            "settingsPanel", "id", activity.getPackageName()));
                            if (panel != null) panel.setVisibility(View.VISIBLE);
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }
}
