package dev.opencode.videolink

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.RadioButton
import android.widget.TextView
import org.json.JSONObject
import java.util.Locale

class MainActivity : Activity() {

    private lateinit var etHost: EditText
    private lateinit var etPort: EditText
    private lateinit var rbTcp: RadioButton
    private lateinit var rb1080: RadioButton
    private lateinit var rbUltra: RadioButton
    private lateinit var btnToggle: Button
    private lateinit var tvStatus: TextView
    private lateinit var tvGps: TextView
    private lateinit var tvPair: TextView

    private var streamer: RtpStreamer? = null
    private val compatCamera = BuildConfig.FLAVOR == "compat"
    private var pendingStart: (() -> Unit)? = null
    private var previewTexture: SurfaceTexture? = null
    private var previewWaitCount = 0
    private var lastStatus = "idle"
    private var controlServer: ControlServer? = null
    private var usbEsp: UsbEsp32? = null
    private var carLink: CarLink? = null
    private var carMode = false
    private var lastStatAt = 0L
    private var lastRestartAt = 0L
    private var fgRunning = false
    @Volatile
    private var starting = false
    private var stopReceiver: BroadcastReceiver? = null
    private val watchdogHandler = Handler(Looper.getMainLooper())

    private val locTick = object : Runnable {
        override fun run() {
            if (hasLocationPermission()) {
                PhoneLocation.onPermissionGranted()
                PhoneLocation.retryIfNeeded()
            }
            val f = PhoneLocation.snapshot()
            tvGps.text = when {
                !hasLocationPermission() ->
                    "GPS：未授权定位（点这里去系统设置授权）"
                !PhoneLocation.isEnabled() ->
                    "GPS：系统定位已关闭，请在通知栏/设置中开启定位"
                f == null ->
                    "GPS：等待定位（室内可能无信号，地图会使用上次位置）"
                else -> {
                    val ageSec = f.ageMs() / 1000L
                    val sats = PhoneLocation.satellitesUsed
                    if (ageSec <= 30L) {
                        val sat = if (sats > 0) "  ${sats}星" else ""
                        String.format(
                            Locale.US,
                            "GPS：%.6f, %.6f  ±%.0fm%s",
                            f.lat, f.lon, f.accuracyM, sat
                        )
                    } else {
                        "GPS：上次位置（${ageSec / 60} 分钟前），等待新定位"
                    }
                }
            }
            watchdogHandler.postDelayed(this, 2000)
        }
    }


    private val streamWatchdog = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            if (streamer != null && now - lastStatAt > 5000 && now - lastRestartAt > 6000) {
                lastRestartAt = now
                android.util.Log.i("VideoLink", "stream watchdog: restarting")
                stopStream(stopService = false)
                tvStatus.text = "自动恢复推流…"
                startStream()
                lastStatAt = System.currentTimeMillis()
            }
            watchdogHandler.postDelayed(this, 2000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        etHost = findViewById(R.id.etHost)
        etPort = findViewById(R.id.etPort)
        rbTcp = findViewById(R.id.rbTcp)
        rb1080 = findViewById(R.id.rb1080)
        rbUltra = findViewById(R.id.rbUltra)
        if (compatCamera) {
            // Camera1 兼容版上限 720p；1080p/高速档按钮置灰，避免误解。
            rb1080.isEnabled = false
            rbUltra.isEnabled = false
        }
        if (intent?.getBooleanExtra("ultra", false) == true) rbUltra.isChecked = true
        btnToggle = findViewById(R.id.btnToggle)
        tvStatus = findViewById(R.id.tvStatus)
        tvGps = findViewById(R.id.tvGps)
        tvPair = findViewById(R.id.tvPair)
        if (intent?.getBooleanExtra("probe", false) == true) {
            CameraProbe.dump(this)
            tvStatus.text = "相机 probe 已写入 logcat（VideoLinkProbe）"
        }

        // 启动即定位：不再等开始推流才请求 GPS
        PhoneLocation.init(this)
        tvGps.setOnClickListener {
            if (!hasLocationPermission()) {
                try {
                    startActivity(
                        Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:$packageName")
                        )
                    )
                } catch (_: Exception) {
                }
            }
        }
        refreshPairText()
        findViewById<Button>(R.id.btnPairReset).setOnClickListener { confirmResetPairing() }
        registerStopReceiver()
        requestStartupPermissions()
        watchdogHandler.post(locTick)

        val startIntent = intent
        etHost.setText(startIntent?.getStringExtra("host") ?: "")
        etPort.setText((startIntent?.getIntExtra("port", 5000) ?: 5000).toString())
        if (startIntent?.getBooleanExtra("tcp", false) == true) rbTcp.isChecked = true

        val preview = findViewById<TextureView>(R.id.preview)
        val qualityGroup = findViewById<android.widget.RadioGroup>(R.id.rgQuality)
        qualityGroup.setOnCheckedChangeListener { _, _ ->
            preview.visibility = if (rbUltra.isChecked) View.VISIBLE else View.GONE
        }
        preview.visibility = if (rbUltra.isChecked) View.VISIBLE else View.GONE
        preview.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                st.setDefaultBufferSize(720, 480)
                previewTexture = st
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {}

            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                previewTexture = null
                return true
            }

            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }

        btnToggle.setOnClickListener {
            if (streamer == null) startStream() else stopStream()
        }

        carLink = CarLink { data -> usbEsp?.write(data) == true }

        val modeGroup = findViewById<android.widget.RadioGroup>(R.id.rgMode)
        val rbDrone = findViewById<RadioButton>(R.id.rbDroneMode)
        val rbCar = findViewById<RadioButton>(R.id.rbCarMode)
        val carPanel = findViewById<View>(R.id.carPanel)
        val btnEsp = findViewById<Button>(R.id.btnEspConnect)
        val tvEsp = findViewById<TextView>(R.id.tvEspStatus)
        val spProto = findViewById<android.widget.Spinner>(R.id.spProto)
        val protoNames = listOf("PWM + PPM（默认）", "SBUS", "CRSF", "iBUS")
        spProto.adapter = android.widget.ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            protoNames
        )
        spProto.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                val proto = when (position) {
                    1 -> "sbus"
                    2 -> "crsf"
                    3 -> "ibus"
                    else -> "off"
                }
                getSharedPreferences("videolink", MODE_PRIVATE).edit()
                    .putInt("esp_proto", position).apply()
                carLink?.sendProto(proto)
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }
        spProto.setSelection(getSharedPreferences("videolink", MODE_PRIVATE).getInt("esp_proto", 0))

        carMode = getSharedPreferences("videolink", MODE_PRIVATE).getBoolean("car_mode", false)
        if (carMode) rbCar.isChecked = true else rbDrone.isChecked = true
        carPanel.visibility = if (carMode) View.VISIBLE else View.GONE
        AppMode.car = carMode

        modeGroup.setOnCheckedChangeListener { _, _ ->
            carMode = rbCar.isChecked
            carPanel.visibility = if (carMode) View.VISIBLE else View.GONE
            AppMode.car = carMode
            getSharedPreferences("videolink", MODE_PRIVATE).edit()
                .putBoolean("car_mode", carMode).apply()
            if (!carMode) carLink?.drive(0f, 0f)
        }

        btnEsp.setOnClickListener {
            val esp = usbEsp ?: UsbEsp32(this).also { usbEsp = it }
            tvEsp.text = "请求 USB 权限…"
            esp.connect(this) { ok, msg ->
                runOnUiThread {
                    tvEsp.text = msg
                    if (ok) {
                        // 连接后同步当前协议选择
                        val pos = getSharedPreferences("videolink", MODE_PRIVATE).getInt("esp_proto", 0)
                        val proto = when (pos) {
                            1 -> "sbus"
                            2 -> "crsf"
                            3 -> "ibus"
                            else -> "off"
                        }
                        carLink?.sendProto(proto)
                    }
                }
            }
        }

        if (savedInstanceState == null && startIntent?.getBooleanExtra("autostart", false) == true) {
            ensurePermission { startStream() }
        }

        startControlServer()
        watchdogHandler.post(streamWatchdog)
    }

    private fun applyQuality(quality: String) {
        when (quality) {
            "1080p" -> rb1080.isChecked = true
            "ultra" -> rbUltra.isChecked = true
            else -> findViewById<RadioButton>(R.id.rb720).isChecked = true
        }
    }

    private fun startControlServer() {
        try {
            controlServer = ControlServer(
                ctrlPort = 5001,
                tokenProvider = { Pairing.token(this) },
                onStart = { host, streamPort, quality, tcp ->
                    runOnUiThread {
                        if (streamer != null) stopStream(stopService = false)
                        etHost.setText(host)
                        etPort.setText(streamPort.toString())
                        rbTcp.isChecked = tcp
                        applyQuality(quality)
                        previewWaitCount = 0
                        startStream()
                    }
                },
                onStop = { runOnUiThread { stopStream() } },
                onTorch = { on -> runOnUiThread { streamer?.setTorch(on) } },
                onQuality = { quality ->
                    runOnUiThread {
                        if (streamer != null) {
                            stopStream(stopService = false)
                            applyQuality(quality)
                            startStream()
                        } else {
                            applyQuality(quality)
                        }
                    }
                },
                onBitrate = { bps -> runOnUiThread { streamer?.setBitrate(bps) } },
                onCtrl = { x, y, r, z -> DroneControl.setSticks(x, y, r, z) },
                onArm = { on -> DroneControl.setArmed(on) },
                onCar = { t, s ->
                    if (carMode) {
                        carLink?.drive(t, s)
                        android.util.Log.i(
                            "VideoLink",
                            "car cmd t=$t s=$s esp=${carLink?.connected}"
                        )
                        if (kotlin.math.abs(t) > 0.05f || kotlin.math.abs(s) > 0.05f) {
                            AiCompanion.setAutonomy(false)
                        }
                    }
                },
                onAi = { enabled, autonomy ->
                    AiCompanion.setEnabled(enabled)
                    AiCompanion.setAutonomy(autonomy)
                    android.util.Log.i("VideoLink", "ai enabled=$enabled autonomy=$autonomy")
                },
                onAiPtt = { on -> AiCompanion.setPtt(on) },
                onAiStop = {
                    AiCompanion.stopAll()
                    if (carMode) carLink?.drive(0f, 0f)
                    android.util.Log.i("VideoLink", "ai stop")
                },
                statusProvider = {
                    JSONObject()
                        .put("state", if (streamer != null) "streaming" else "idle")
                        .put("status", lastStatus)
                }
            )
        } catch (e: Exception) {
            tvStatus.text = "控制服务启动失败: ${e.message}"
        }
    }

    private fun requestStartupPermissions() {
        val wanted = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 23 &&
            checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            wanted.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= 23 &&
            checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            wanted.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            wanted.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT >= 23 && wanted.isNotEmpty()) {
            requestPermissions(wanted.toTypedArray(), 3)
        }
    }

    private fun hasLocationPermission(): Boolean {
        if (Build.VERSION.SDK_INT < 23) return true
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
            checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun refreshPairText() {
        tvPair.text = "配对码：${Pairing.display(Pairing.token(this))}"
    }

    private fun confirmResetPairing() {
        AlertDialog.Builder(this)
            .setTitle("重置配对码")
            .setMessage("所有已配对的控制端都需要重新输入新配对码，正在推流不受影响。")
            .setPositiveButton("重置") { _, _ ->
                Pairing.reset(this)
                refreshPairText()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    @android.annotation.SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun registerStopReceiver() {
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == StreamService.ACTION_REQUEST_STOP) {
                    stopStream()
                }
            }
        }
        stopReceiver = r
        val filter = IntentFilter(StreamService.ACTION_REQUEST_STOP)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(r, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(r, filter)
        }
    }

    override fun onResume() {
        super.onResume()
        if (hasLocationPermission()) PhoneLocation.onPermissionGranted()
    }

    override fun onDestroy() {
        watchdogHandler.removeCallbacksAndMessages(null)
        stopReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (_: Exception) {
            }
        }
        stopReceiver = null
        StreamService.stop(this)
        fgRunning = false
        controlServer?.close()
        controlServer = null
        carLink?.close()
        carLink = null
        usbEsp?.close()
        usbEsp = null
        stopStream()
        super.onDestroy()
    }

    private fun ensurePermission(action: () -> Unit) {
        if (Build.VERSION.SDK_INT < 23 ||
            checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        ) {
            action()
            return
        }
        pendingStart = action
        requestPermissions(
            arrayOf(
                Manifest.permission.CAMERA,
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            ),
            1
        )
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        if (requestCode == 3) {
            if (hasLocationPermission()) PhoneLocation.onPermissionGranted()
            return
        }
        val action = pendingStart
        pendingStart = null
        if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            if (hasLocationPermission()) PhoneLocation.onPermissionGranted()
            action?.invoke()
        } else {
            tvStatus.text = "没有相机权限"
        }
    }

    private fun startStream() {
        if (starting) return
        val host = etHost.text.toString().trim()
        val port = etPort.text.toString().trim().toIntOrNull() ?: 5000
        val maxW = intent?.getIntExtra("maxw", 0) ?: 0
        val maxH = intent?.getIntExtra("maxh", 0) ?: 0
        val maxPixels = when {
            maxW > 0 && maxH > 0 -> maxW.toLong() * maxH
            rb1080.isChecked -> 1920L * 1080
            else -> 1280L * 720
        }
        if (rbUltra.isChecked && previewTexture == null && previewWaitCount < 10) {
            previewWaitCount++
            tvStatus.text = "等待预览就绪…"
            tvStatus.postDelayed({ startStream() }, 300)
            return
        }
        if (host.isEmpty()) {
            tvStatus.text = "先填接收端 IP（电脑的局域网地址）"
            return
        }
        ensurePermission {
            if (starting) return@ensurePermission
            // 先启动前台服务；相机初始化放到后台线程，避免阻塞主线程导致
            // startForegroundService 5 秒内没有 startForeground 而被系统杀进程。
            ensureStreamService()
            tvStatus.text = "正在启动…"
            starting = true
            btnToggle.isEnabled = false
            val useCbr = intent?.getBooleanExtra("cbr", true) ?: true
            val useLl = intent?.getBooleanExtra("ll", true) ?: true
            val s = StreamerFactory.create(
                this, host, port, rbTcp.isChecked, maxPixels, useCbr, useLl,
                rbUltra.isChecked, previewTexture
            ) { text ->
                lastStatus = text
                lastStatAt = System.currentTimeMillis()
                runOnUiThread { tvStatus.text = text }
            }
            Thread({
                try {
                    s.start()
                    runOnUiThread {
                        if (starting) {
                            starting = false
                            streamer = s
                            lastStatAt = System.currentTimeMillis()
                            btnToggle.text = "停止推流"
                            btnToggle.isEnabled = true
                        } else {
                            s.stop()
                        }
                    }
                } catch (e: Exception) {
                    s.stop()
                    android.util.Log.e("VideoLink", "stream start failed", e)
                    runOnUiThread {
                        starting = false
                        btnToggle.isEnabled = true
                        StreamService.stop(this)
                        fgRunning = false
                        val reason = e.message ?: e.javaClass.simpleName
                        tvStatus.text = "启动失败：$reason"
                    }
                }
            }, "VideoLinkStart").start()
        }
    }

    private fun ensureStreamService() {
        if (!fgRunning) {
            fgRunning = StreamService.start(this, hasLocationPermission())
        }
    }

    private fun stopStream(stopService: Boolean = true) {
        starting = false
        btnToggle.isEnabled = true
        streamer?.stop()
        streamer = null
        btnToggle.text = "开始推流"
        tvStatus.text = "已停止"
        if (stopService) {
            StreamService.stop(this)
            fgRunning = false
        }
    }
}
