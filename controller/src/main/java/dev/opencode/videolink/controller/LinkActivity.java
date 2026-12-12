package dev.opencode.videolink.controller;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.widget.Toast;

/**
 * 处理 videolink://connect?... 深链。
 *
 * 开发板没有屏幕时，可以在板子的 HTTP 页面点「连接」直接打开 App，
 * 不需要另一台手机扫码。二维码和深链使用同一套参数。
 */
public class LinkActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent intent = getIntent();
        Uri data = intent == null ? null : intent.getData();
        String raw = data == null ? intent.getStringExtra("uri") : data.toString();
        QrPayload p = QrPayload.parse(raw);
        if (p != null) {
            p.save(this);
            QrPayload.startController(this);
        } else {
            Toast.makeText(this, "连接信息无效", Toast.LENGTH_SHORT).show();
        }
        finish();
    }
}
