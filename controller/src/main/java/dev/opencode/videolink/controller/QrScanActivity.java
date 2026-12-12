package dev.opencode.videolink.controller;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.drawable.GradientDrawable;
import android.hardware.Camera;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.LuminanceSource;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.Result;
import com.google.zxing.common.HybridBinarizer;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 轻量二维码扫描：Camera1 预览 + ZXing core 解码。
 *
 * 不依赖 ZXing Android Embedded / Play Services，避免给控制端加一堆资源；
 * 扫到 videolink:// 后保存连接信息并重启 ControllerActivity（它会自动连接）。
 * 二维码里如果带 ssid/pass，会提示用户加入直连热点（开发板没有屏幕时用）。
 */
public class QrScanActivity extends Activity
        implements SurfaceHolder.Callback, Camera.PreviewCallback {
    private static final String TAG = "VideoLinkQrScan";
    private static final int REQ_CAMERA = 41;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final AtomicBoolean decoding = new AtomicBoolean(false);
    private final AtomicBoolean handled = new AtomicBoolean(false);

    private SurfaceView surfaceView;
    private TextView hint;
    private Camera camera;
    private MultiFormatReader reader;
    private int previewW;
    private int previewH;
    private long lastDecodeAt;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(buildUi());

        reader = new MultiFormatReader();
        Map<DecodeHintType, Object> hints = new EnumMap<DecodeHintType, Object>(DecodeHintType.class);
        hints.put(DecodeHintType.POSSIBLE_FORMATS, EnumSet.of(BarcodeFormat.QR_CODE));
        hints.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
        reader.setHints(hints);

        surfaceView.getHolder().addCallback(this);
    }

    private View buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        surfaceView = new SurfaceView(this);
        root.addView(surfaceView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 取景框
        View frame = new View(this);
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(0x00000000);
        gd.setStroke(dp(2), 0xCC30D158);
        gd.setCornerRadius(dp(18));
        frame.setBackground(gd);
        FrameLayout.LayoutParams flp = new FrameLayout.LayoutParams(dp(270), dp(270), Gravity.CENTER);
        root.addView(frame, flp);

        // 顶部标题 + 取消
        TextView title = new TextView(this);
        title.setText("扫描二维码");
        title.setTextColor(Color.WHITE);
        title.setTextSize(17);
        title.setGravity(Gravity.CENTER_VERTICAL);
        title.setPadding(dp(18), dp(12), dp(18), dp(12));
        FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.START);
        root.addView(title, tlp);

        TextView cancel = new TextView(this);
        cancel.setText("取消");
        cancel.setTextColor(0xFFFFFFFF);
        cancel.setTextSize(15);
        cancel.setPadding(dp(18), dp(12), dp(18), dp(12));
        cancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.END);
        root.addView(cancel, clp);

        hint = new TextView(this);
        hint.setText("把二维码放进框内");
        hint.setTextColor(0xFFFFFFFF);
        hint.setTextSize(14);
        hint.setGravity(Gravity.CENTER);
        hint.setShadowLayer(4, 0, 1, 0x99000000);
        FrameLayout.LayoutParams hlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM);
        hlp.bottomMargin = dp(54);
        root.addView(hint, hlp);
        return root;
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (hasCameraPermission() && surfaceView.getHolder().getSurface().isValid()) {
            openCamera();
        }
    }

    @Override
    protected void onPause() {
        closeCamera();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        closeCamera();
        worker.shutdownNow();
        super.onDestroy();
    }

    private boolean hasCameraPermission() {
        if (Build.VERSION.SDK_INT < 23) return true;
        return checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestCameraPermission() {
        if (Build.VERSION.SDK_INT >= 23) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_CAMERA) return;
        if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            if (surfaceView.getHolder().getSurface().isValid()) openCamera();
        } else {
            Toast.makeText(this, "需要相机权限才能扫码", Toast.LENGTH_LONG).show();
            finish();
        }
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        if (!hasCameraPermission()) {
            requestCameraPermission();
            return;
        }
        openCamera();
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        closeCamera();
    }

    private synchronized void openCamera() {
        if (camera != null) return;
        try {
            camera = Camera.open();
            if (camera == null) {
                toast("没有可用相机");
                finish();
                return;
            }
            Camera.Parameters p = camera.getParameters();
            p.setPreviewFormat(ImageFormat.NV21);
            Camera.Size size = choosePreviewSize(p.getSupportedPreviewSizes());
            if (size != null) {
                p.setPreviewSize(size.width, size.height);
                previewW = size.width;
                previewH = size.height;
            }
            List<String> focus = p.getSupportedFocusModes();
            if (focus != null && focus.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO)) {
                p.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO);
            }
            camera.setParameters(p);
            camera.setDisplayOrientation(90);
            camera.setPreviewDisplay(surfaceView.getHolder());
            camera.startPreview();
            camera.setPreviewCallback(this);
        } catch (Exception e) {
            Log.w(TAG, "openCamera: " + e.getMessage());
            toast("相机打开失败：" + e.getMessage());
            closeCamera();
            finish();
        }
    }

    private Camera.Size choosePreviewSize(List<Camera.Size> sizes) {
        if (sizes == null || sizes.isEmpty()) return null;
        Camera.Size best = null;
        long bestScore = Long.MAX_VALUE;
        for (Camera.Size s : sizes) {
            if (s.width < 640 || s.height < 480) continue;
            long pixels = (long) s.width * s.height;
            if (pixels > 1920L * 1080L) continue;
            long score = Math.abs(pixels - 1280L * 720L);
            if (score < bestScore) {
                bestScore = score;
                best = s;
            }
        }
        return best != null ? best : sizes.get(0);
    }

    private synchronized void closeCamera() {
        Camera c = camera;
        camera = null;
        if (c != null) {
            try {
                c.setPreviewCallback(null);
                c.stopPreview();
            } catch (Exception ignored) {
            }
            try {
                c.release();
            } catch (Exception ignored) {
            }
        }
    }

    @Override
    public void onPreviewFrame(final byte[] data, Camera cam) {
        if (handled.get() || previewW <= 0 || previewH <= 0) return;
        long now = System.currentTimeMillis();
        if (now - lastDecodeAt < 140) return;
        if (!decoding.compareAndSet(false, true)) return;
        lastDecodeAt = now;

        final byte[] copy = data.clone();
        final int w = previewW;
        final int h = previewH;
        worker.execute(new Runnable() {
            @Override
            public void run() {
                Result result = null;
                try {
                    PlanarYUVLuminanceSource src = new PlanarYUVLuminanceSource(
                            copy, w, h, 0, 0, w, h, false);
                    result = decode(src);
                    if (result == null) result = decode(rotated(copy, w, h, true));
                    if (result == null) result = decode(rotated(copy, w, h, false));
                } catch (Throwable t) {
                    Log.d(TAG, "decode: " + t.getMessage());
                } finally {
                    decoding.set(false);
                }
                if (result != null) {
                    final String text = result.getText();
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            onQr(text);
                        }
                    });
                }
            }
        });
    }

    /** 手动旋转 Y 平面：Camera1 的预览是横向的，竖屏扫码需要转 90°。 */
    private static LuminanceSource rotated(byte[] data, int w, int h, boolean cw) {
        byte[] out = new byte[w * h];
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                int nx = cw ? (h - 1 - y) : y;
                int ny = cw ? x : (w - 1 - x);
                out[ny * h + nx] = data[row + x];
            }
        }
        return new PlanarYUVLuminanceSource(out, h, w, 0, 0, h, w, false);
    }

    private Result decode(LuminanceSource src) {
        try {
            return reader.decodeWithState(new BinaryBitmap(new HybridBinarizer(src)));
        } catch (Exception e) {
            return null;
        } finally {
            reader.reset();
        }
    }

    private void onQr(String text) {
        if (handled.getAndSet(true)) return;
        closeCamera();
        final QrPayload p = QrPayload.parse(text);
        if (p == null) {
            handled.set(false);
            toast("二维码不是 VideoLink 连接信息");
            openCamera();
            return;
        }
        if (TextUtils.isEmpty(p.ssid)) {
            p.save(this);
            toast("已识别：" + p.label());
            QrPayload.startController(this);
            finish();
            return;
        }

        String msg = "二维码包含直连热点「" + p.ssid + "」。\n"
                + (TextUtils.isEmpty(p.pass) ? "这是开放网络，不需要密码。" : "密码：" + p.pass)
                + "\n\n加入该热点后点「已加入，连接」。";
        new AlertDialog.Builder(this)
                .setTitle("连接直连热点")
                .setMessage(msg)
                .setPositiveButton("已加入，连接", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        p.save(QrScanActivity.this);
                        QrPayload.startController(QrScanActivity.this);
                        finish();
                    }
                })
                .setNeutralButton("打开 WiFi 设置", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        try {
                            startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS));
                        } catch (Exception e) {
                            toast("无法打开 WiFi 设置");
                        }
                        handled.set(false);
                        openCamera();
                    }
                })
                .setNegativeButton("取消", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        handled.set(false);
                        openCamera();
                    }
                })
                .setCancelable(false)
                .show();
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
