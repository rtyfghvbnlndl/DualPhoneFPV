package dev.opencode.videolink.controller

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.text.Editable
import android.text.TextWatcher
import org.json.JSONObject
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min

/**
 * 地面站：图传画面为背景的主页 + 可折叠设置面板 + 无设备演示模式。
 */
class ControllerActivity : Activity(), SurfaceHolder.Callback {

    private lateinit var etSource: EditText
    private lateinit var etCtrlPort: EditText
    private lateinit var etToken: EditText
    private lateinit var rgQuality: RadioGroup
    private lateinit var rb720: RadioButton
    private lateinit var rb1080: RadioButton
    private lateinit var rbUltra: RadioButton
    private lateinit var rgMode: RadioGroup
    private lateinit var rbDroneMode: RadioButton
    private lateinit var rbCarMode: RadioButton
    private lateinit var tvSummary: TextView
    private lateinit var tvState: TextView
    private lateinit var tvOsd: TextView
    private lateinit var surfaceView: SurfaceView
    private lateinit var demoFeed: DemoFeedView
    private lateinit var videoContainer: FrameLayout
    private lateinit var topBar: View
    private lateinit var dock: View
    private lateinit var scrimTop: View
    private lateinit var scrimBottom: View
    private lateinit var settingsPanel: View
    private lateinit var btnSettings: Button
    private lateinit var btnSettingsClose: Button
    private lateinit var btnFullscreen: Button
    private lateinit var btnControl: Button
    private lateinit var btnRecord: Button
    private lateinit var btnAiQuick: Button
    private lateinit var btnDiscover: Button
    private lateinit var btnConnect: Button
    private lateinit var btnStop: Button
    private lateinit var btnTorch: Button
    private lateinit var btnArm: Button
    private lateinit var btnHover: Button
    private lateinit var btnHoverOverlay: Button
    private lateinit var btnAiPtt: Button
    private lateinit var btnAiStop: Button
    private lateinit var aiCard: View
    private lateinit var swAi: android.widget.Switch
    private lateinit var swAutonomy: android.widget.Switch
    private lateinit var swDemo: android.widget.Switch
    private lateinit var swMinimap: android.widget.Switch
    private lateinit var swGcj: android.widget.Switch
    private lateinit var minimap: MiniMapView
    private lateinit var cbAbr: android.widget.Switch
    private lateinit var tvAiState: TextView
    private lateinit var tvAiTranscript: TextView
    private lateinit var stickLeft: JoystickView
    private lateinit var stickRight: JoystickView

    private var surface: Surface? = null
    private var viewer: RtpViewer? = null
    private var telemetryReceiver: TelemetryReceiver? = null
    private val ui = Handler(Looper.getMainLooper())
    private val osdHandler = Handler(Looper.getMainLooper())

    private var autoStart = false
    private var autoConnect = false
    private var fullscreen = false
    private var demoMode = false
    private val legacyUi = android.os.Build.VERSION.SDK_INT < 21
    private val warnPrefix = if (legacyUi) "! " else "⚠ "

    // 控制鉴权
    @Volatile
    private var controlToken = ""
    private val seq = AtomicLong(System.currentTimeMillis())
    private var pairingPromptShown = false

    // 自动恢复
    private var desiredConnected = false
    private var lastRecoveryAt = 0L
    private var recoveryAttempts = 0
    private var recoveryInterval = 3000L
    private var recoveryCooldownUntil = 0L

    private var videoW = 1280
    private var videoH = 720

    // 遥测
    private var droneBat = -1
    private var droneChg = false
    private var droneTemp = 0f
    private var droneRssi = -127
    private var droneLink = 0
    private var gpsLat = Double.NaN
    private var gpsLon = Double.NaN
    private var gpsSpeed = 0f
    private var gpsAlt = 0f
    private var gpsHeading = 0f
    private var gpsAcc = 0f
    private var gpsAgeSec = 0L
    private var gpsSats = -1
    private var homeSet = false
    private var homeLat = Double.NaN
    private var homeLon = Double.NaN
    private var mapDialog: Dialog? = null
    private var fullMap: MiniMapView? = null
    private var lastTeleAt = 0L

    // PX4（预留）
    private var fcPresent = false
    private var fcVolt = 0f
    private var fcBatPct = -1
    private var fcAlt = 0f
    private var fcSpeed = 0f
    private var fcHeading = 0f
    private var fcSats = -1
    private var fcMode = ""
    private var fcArmed = false

    // 链路
    private var rxFps = 0
    private var rxKbps = 0
    private var rxLoss = 0f
    private var lastFrameAt = 0L
    private var teleFps = 0

    // 本地
    private var localBat = -1
    private var localRssi = -127

    // 控制
    private var controlMode = false
    private var armed = false
    private var carMode = false
    private var stickX = 0f
    private var stickY = 0f
    private var stickR = 0f
    private var stickZ = 0f
    private var recordingFile: File? = null
    private var torchOn = false

    // AI 回显
    private var aiEnabled = false
    private var aiAutonomy = false
    private var aiState = "idle"
    private var aiEmotion = "neutral"
    private var aiUser = ""
    private var aiReply = ""
    private var aiUpdating = false

    // ABR
    private var abrEnabled = true
    private var abrBitrate = 0
    private var lastAbrChange = 0L
    private var badCount = 0
    private var goodCount = 0
    private var abrCooldownUntil = 0L
    private var programmaticQuality = false

    // 全屏 OSD 告警闪烁
    private var osdLines: List<Pair<String, Float>> = emptyList()
    private var warningActive = false
    private var warningText = ""
    private var blinkOn = false
    private val blinkRunnable = object : Runnable {
        override fun run() {
            blinkOn = !blinkOn
            if (warningActive) renderOsd()
            osdHandler.postDelayed(this, 380)
        }
    }

    private val prefs by lazy { getSharedPreferences("videolink_ctl", MODE_PRIVATE) }

    private val osdTick = object : Runnable {
        override fun run() {
            if (demoMode) {
                val t = (android.os.SystemClock.elapsedRealtime() % 120000L) / 1000.0
                gpsLat = 39.9042 + kotlin.math.sin(t / 8.0) * 0.00035
                gpsLon = 116.4074 + kotlin.math.cos(t / 8.0) * 0.00045
                gpsSpeed = 3.2f
                gpsHeading = ((t * 18.0) % 360.0).toFloat()
                gpsAcc = 2.5f
                gpsAgeSec = 0L
                gpsSats = 12
                if (!homeSet) {
                    homeSet = true
                    homeLat = 39.9042
                    homeLon = 116.4074
                    minimap.setHome(homeLat, homeLon)
                    fullMap?.setHome(homeLat, homeLon)
                }
                minimap.accuracyM = gpsAcc
                minimap.update(gpsLat, gpsLon, gpsHeading, gpsSpeed)
                fullMap?.let {
                    it.accuracyM = gpsAcc
                    it.update(gpsLat, gpsLon, gpsHeading, gpsSpeed)
                }
            }
            updateOsd()
            osdHandler.postDelayed(this, 1000)
        }
    }

    private val ctrlTick = object : Runnable {
        override fun run() {
            if (controlMode) {
                if (carMode) {
                    val cmd = JSONObject()
                        .put("cmd", "car")
                        .put("t", stickY.toDouble())
                        .put("s", stickX.toDouble())
                    if (!demoMode) Thread { sendControl(cmd) }.start()
                } else if (!demoMode) {
                    sendSticksOnce()
                }
            }
            osdHandler.postDelayed(this, 100)
        }
    }

    private val reconnectTick = object : Runnable {
        override fun run() {
            if (!demoMode && desiredConnected) {
                val now = System.currentTimeMillis()
                val silent = now - lastFrameAt
                if (silent > 3000 && now > recoveryCooldownUntil && now - lastRecoveryAt > recoveryInterval) {
                    lastRecoveryAt = now
                    recoveryAttempts++
                    recoveryInterval = min(15000L, 3000L * recoveryAttempts)
                    tvState.text = "连接断开，自动重连中…（第 $recoveryAttempts 次）"
                    viewer?.stop()
                    viewer = null
                    startViewer(videoW, videoH)
                    Thread { sendControl(buildStartCommand(), waitReply = true) }.start()
                }
            } else {
                recoveryAttempts = 0
                recoveryInterval = 3000L
            }
            osdHandler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_controller)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (android.os.Build.VERSION.SDK_INT >= 21) {
            window.statusBarColor = 0xFF000000.toInt()
            window.navigationBarColor = 0xFF000000.toInt()
        }

        bindViews()
        if (legacyUi) {
            // 4.4 字体没有 ⚙ 字形，用中文替代
            btnSettings.text = "设置"
            btnSettings.textSize = 12f
        }

        val hostExtra = intent?.getStringExtra("host")
        etSource.setText(hostExtra ?: prefs.getString("host", "") ?: "")
        val storedPort = prefs.getInt("ctrlPort", 5001)
        etCtrlPort.setText((if (storedPort in 1..65535) storedPort else 5001).toString())

        val tokenExtra = intent?.getStringExtra("token")
        controlToken = Pairing.normalize(
            if (!tokenExtra.isNullOrBlank()) tokenExtra
            else prefs.getString("token", "") ?: ""
        )
        if (!tokenExtra.isNullOrBlank()) Pairing.save(this, controlToken)
        etToken.setText(controlToken)
        etToken.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val t = Pairing.normalize(s?.toString() ?: "")
                if (t != controlToken) {
                    controlToken = t
                    Pairing.save(this@ControllerActivity, t)
                }
            }
        })

        carMode = prefs.getBoolean("car_mode", false)
        if (carMode) rbCarMode.isChecked = true else rbDroneMode.isChecked = true
        demoMode = prefs.getBoolean("demo_mode", false) ||
            (intent?.getBooleanExtra("demo", false) == true)
        swDemo.isChecked = demoMode
        minimap.visibility = if (prefs.getBoolean("minimap", true)) View.VISIBLE else View.GONE
        swMinimap.isChecked = prefs.getBoolean("minimap", true)
        val gcj = prefs.getBoolean("gcj", true)
        swGcj.isChecked = gcj
        minimap.setGcjEnabled(gcj)
        minimap.setFallback(
            prefs.getFloat("last_lat", 39.9042f).toDouble(),
            prefs.getFloat("last_lon", 116.4074f).toDouble()
        )
        minimap.alpha = 0.88f
        minimap.onTap = { showFullMap() }
        ensureLocalLocationPermission()
        loadLocalFallback()
        abrEnabled = prefs.getBoolean("abr", true)
        cbAbr.isChecked = abrEnabled
        val qIndex = prefs.getInt("quality", 0)
        if (qIndex == 1) rb1080.isChecked = true else if (qIndex == 2) rbUltra.isChecked = true

        autoStart = intent?.getBooleanExtra("autostart", false) == true
        autoConnect = intent?.getBooleanExtra("autoconnect", false) == true ||
            prefs.getBoolean("auto_connect", false)

        setupListeners()
        applyMode(carMode)
        applyDemo(demoMode, initial = true)
        setControlMode(false)

        tvOsd.text = ""
        osdHandler.post(osdTick)
        osdHandler.post(ctrlTick)
        osdHandler.post(reconnectTick)
        osdHandler.post(blinkRunnable)
        applyOsdStyle()
    }

    private fun bindViews() {
        etSource = findViewById(R.id.etSource)
        etCtrlPort = findViewById(R.id.etCtrlPort)
        etToken = findViewById(R.id.etToken)
        rgQuality = findViewById(R.id.rgQuality)
        rb720 = findViewById(R.id.rb720c)
        rb1080 = findViewById(R.id.rb1080c)
        rbUltra = findViewById(R.id.rbUltraC)
        rgMode = findViewById(R.id.rgMode)
        rbDroneMode = findViewById(R.id.rbDroneModeC)
        rbCarMode = findViewById(R.id.rbCarModeC)
        tvSummary = findViewById(R.id.tvSummary)
        tvState = findViewById(R.id.tvState)
        tvOsd = findViewById(R.id.tvOsd)
        surfaceView = findViewById(R.id.surface)
        demoFeed = findViewById(R.id.demoFeed)
        videoContainer = findViewById(R.id.videoContainer)
        topBar = findViewById(R.id.topBar)
        dock = findViewById(R.id.dock)
        scrimTop = findViewById(R.id.scrimTop)
        scrimBottom = findViewById(R.id.scrimBottom)
        settingsPanel = findViewById(R.id.settingsPanel)
        btnSettings = findViewById(R.id.btnSettings)
        btnSettingsClose = findViewById(R.id.btnSettingsClose)
        btnFullscreen = findViewById(R.id.btnFullscreen)
        btnControl = findViewById(R.id.btnControl)
        btnRecord = findViewById(R.id.btnRecord)
        btnAiQuick = findViewById(R.id.btnAiQuick)
        btnDiscover = findViewById(R.id.btnDiscover)
        btnConnect = findViewById(R.id.btnConnect)
        btnStop = findViewById(R.id.btnStop)
        btnTorch = findViewById(R.id.btnTorch)
        btnArm = findViewById(R.id.btnArm)
        btnHover = findViewById(R.id.btnHover)
        btnHoverOverlay = findViewById(R.id.btnHoverOverlay)
        btnAiPtt = findViewById(R.id.btnAiPtt)
        btnAiStop = findViewById(R.id.btnAiStop)
        aiCard = findViewById(R.id.aiCard)
        swAi = findViewById(R.id.swAi)
        swAutonomy = findViewById(R.id.swAutonomy)
        swDemo = findViewById(R.id.swDemo)
        swMinimap = findViewById(R.id.swMinimap)
        swGcj = findViewById(R.id.swGcj)
        minimap = findViewById(R.id.minimap)
        cbAbr = findViewById(R.id.cbAbr)
        tvAiState = findViewById(R.id.tvAiState)
        tvAiTranscript = findViewById(R.id.tvAiTranscript)
        stickLeft = findViewById(R.id.stickLeft)
        stickRight = findViewById(R.id.stickRight)
        surfaceView.holder.addCallback(this)
    }

    private fun setupListeners() {
        btnSettings.setOnClickListener { settingsPanel.visibility = View.VISIBLE }
        btnSettingsClose.setOnClickListener { settingsPanel.visibility = View.GONE }
        btnFullscreen.setOnClickListener { toggleFullscreen() }
        videoContainer.setOnClickListener {
            if (settingsPanel.visibility != View.VISIBLE) toggleFullscreen()
        }

        btnDiscover.setOnClickListener { ConnectionUi.show(this) }
        btnConnect.setOnClickListener { connect() }
        btnStop.setOnClickListener { stopAll() }
        btnControl.setOnClickListener { setControlMode(!controlMode) }
        btnRecord.setOnClickListener { toggleRecording() }
        btnAiQuick.setOnClickListener { toggleAiQuick() }
        btnTorch.setOnClickListener { toggleTorch() }
        btnArm.setOnClickListener { toggleArm() }
        btnHover.setOnClickListener { hover() }
        btnHoverOverlay.setOnClickListener { hover() }

        rgMode.setOnCheckedChangeListener { _, _ ->
            if (programmaticQuality) return@setOnCheckedChangeListener
            applyMode(rbCarMode.isChecked)
            prefs.edit().putBoolean("car_mode", carMode).apply()
        }
        rgQuality.setOnCheckedChangeListener { _, _ ->
            if (programmaticQuality) return@setOnCheckedChangeListener
            prefs.edit().putInt("quality", qualityIndex()).apply()
            if (viewer != null && !demoMode) switchQuality(quality())
        }
        cbAbr.setOnCheckedChangeListener { _, checked ->
            abrEnabled = checked
            prefs.edit().putBoolean("abr", checked).apply()
        }
        swDemo.setOnCheckedChangeListener { _, checked ->
            if (!programmaticQuality) applyDemo(checked)
        }
        swMinimap.setOnCheckedChangeListener { _, checked ->
            minimap.visibility = if (checked) View.VISIBLE else View.GONE
            prefs.edit().putBoolean("minimap", checked).apply()
        }
        swGcj.setOnCheckedChangeListener { _, checked ->
            minimap.setGcjEnabled(checked)
            fullMap?.setGcjEnabled(checked)
            prefs.edit().putBoolean("gcj", checked).apply()
        }

        swAi.setOnCheckedChangeListener { _, checked ->
            if (!aiUpdating) {
                swAutonomy.isEnabled = checked
                sendAi()
            }
        }
        swAutonomy.setOnCheckedChangeListener { _, _ ->
            if (!aiUpdating) sendAi()
        }
        btnAiPtt.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> sendAiPtt(true)
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL -> sendAiPtt(false)
            }
            true
        }
        btnAiStop.setOnClickListener {
            Thread { sendControl(JSONObject().put("cmd", "aistop"), waitReply = true) }.start()
            hover()
        }

        stickLeft.onChange = { x, y ->
            stickX = x
            stickY = y
        }
        stickRight.onChange = { r, z ->
            stickR = r
            stickZ = z
        }
    }

    private fun qualityIndex(): Int = when {
        rb1080.isChecked -> 1
        rbUltra.isChecked -> 2
        else -> 0
    }

    private fun quality(): String = when {
        rb1080.isChecked -> "1080p"
        rbUltra.isChecked -> "ultra"
        else -> "720p"
    }

    private fun expectedSize(q: String): Pair<Int, Int> = when (q) {
        "1080p" -> 1920 to 1080
        "ultra" -> 720 to 480
        else -> 1280 to 720
    }

    private fun modeLabel(): String = if (carMode) "遥控车" else "无人机"

    private fun myIp(): String {
        try {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback) continue
                for (a in ni.inetAddresses) {
                    if (!a.isLoopbackAddress && a is Inet4Address) return a.hostAddress ?: ""
                }
            }
        } catch (_: Exception) {
        }
        return ""
    }

    private fun controlTarget(): Pair<String, Int>? {
        val host = etSource.text.toString().trim()
        if (host.isEmpty()) return null
        val port = etCtrlPort.text.toString().toIntOrNull() ?: 5001
        return host to port
    }

    private fun envelope(cmd: JSONObject): String {
        val payload = JSONObject(cmd.toString())
        if (!payload.has("seq")) payload.put("seq", seq.incrementAndGet())
        payload.put("ts", System.currentTimeMillis())
        val body = payload.toString()
        val token = controlToken
        return if (token.isEmpty()) {
            body
        } else {
            JSONObject().put("p", body).put("sig", Pairing.sign(token, body)).toString()
        }
    }

    /**
     * 发送控制命令。waitReply=true 用于 start/stop 等低频动作，
     * 可立即发现配对码错误；10Hz 的 ctrl/car 不等待、不回复。
     */
    private fun sendControl(cmd: JSONObject, waitReply: Boolean = false): Boolean {
        val target = controlTarget() ?: return false
        val packet = envelope(cmd)
        return try {
            DatagramSocket().use { s ->
                s.soTimeout = 900
                val bytes = packet.toByteArray()
                s.send(DatagramPacket(bytes, bytes.size, InetAddress.getByName(target.first), target.second))
                if (waitReply) {
                    try {
                        val buf = ByteArray(2048)
                        val p = DatagramPacket(buf, buf.size)
                        s.receive(p)
                        val j = JSONObject(String(p.data, 0, p.length))
                        when (j.optString("error")) {
                            "auth" -> {
                                ui.post { onAuthError() }
                                return false
                            }
                            "replay" -> return false
                        }
                        return j.optBoolean("ok", true)
                    } catch (_: java.net.SocketTimeoutException) {
                        return true // 旧版本/丢包：交给自动重连
                    }
                }
            }
            true
        } catch (e: Exception) {
            ui.post { tvState.text = "控制失败: ${e.message}" }
            false
        }
    }

    private fun onAuthError() {
        desiredConnected = false
        prefs.edit().putBoolean("auto_connect", false).apply()
        try {
            viewer?.stop()
        } catch (_: Exception) {
        }
        viewer = null
        tvState.text = "配对码不正确，已停止连接"
        if (!pairingPromptShown) {
            pairingPromptShown = true
            promptPairing()
        }
    }

    private fun promptPairing() {
        if (isFinishing || isDestroyed) return
        val input = EditText(this).apply {
            hint = "8 位配对码"
            setText(controlToken)
            isSingleLine = true
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
        }
        val pad = (18 * resources.displayMetrics.density).toInt()
        val box = FrameLayout(this).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(input, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ))
        }
        AlertDialog.Builder(this)
            .setTitle("配对控制")
            .setMessage("输入被控端（推流手机）首页显示的 8 位配对码。")
            .setView(box)
            .setPositiveButton("保存并重连") { _, _ ->
                val t = Pairing.normalize(input.text.toString())
                if (t.length < 6) {
                    tvState.text = "配对码长度不足"
                    return@setPositiveButton
                }
                controlToken = t
                Pairing.save(this, t)
                etToken.setText(t)
                pairingPromptShown = false
                connect()
            }
            .setNegativeButton("稍后", null)
            .setOnDismissListener { pairingPromptShown = false }
            .show()
    }

    private fun discover() {
        val port = etCtrlPort.text.toString().toIntOrNull() ?: 5001
        Thread {
            try {
                DatagramSocket().use { s ->
                    s.broadcast = true
                    s.soTimeout = 1500
                    val msg = envelope(JSONObject().put("cmd", "discover")).toByteArray()
                    s.send(DatagramPacket(msg, msg.size, InetAddress.getByName("255.255.255.255"), port))
                    val buf = ByteArray(2048)
                    val p = DatagramPacket(buf, buf.size)
                    s.receive(p)
                    val j = JSONObject(String(p.data, 0, p.length))
                    val pairing = j.optBoolean("pairing", false)
                    val authError = j.optString("error") == "auth"
                    ui.post {
                        etSource.setText(p.address.hostAddress)
                        when {
                            pairing -> {
                                tvState.text = "发现被控端：需要配对码"
                                promptPairing()
                            }
                            authError -> {
                                tvState.text = "发现被控端：配对码不正确"
                                promptPairing()
                            }
                            else -> tvState.text =
                                "发现: ${j.optString("state")} ${j.optString("status")}"
                        }
                    }
                }
            } catch (e: Exception) {
                ui.post { tvState.text = "未发现被控端（${e.message}）" }
            }
        }.start()
    }

    private fun connect() {
        if (demoMode) {
            tvState.text = "演示模式：无需连接"
            return
        }
        controlToken = Pairing.normalize(etToken.text.toString())
        Pairing.save(this, controlToken)
        val q = quality()
        val (w, h) = expectedSize(q)
        videoW = w
        videoH = h
        applyVideoLayout()

        desiredConnected = true
        recoveryAttempts = 0
        recoveryInterval = 3000L
        prefs.edit().putBoolean("auto_connect", true).apply()

        startTelemetry()
        val my = myIp()
        tvState.text = "请求推流到 $my:5000 …"
        startViewer(w, h)

        controlTarget()?.let { (host, port) ->
            prefs.edit().putString("host", host).putInt("ctrlPort", port).apply()
        }

        if (my.isNullOrEmpty()) {
            tvState.text = "本机没有可用 WiFi IP"
            return
        }
        Thread { sendControl(buildStartCommand(), waitReply = true) }.start()
    }

    private fun buildStartCommand(): JSONObject {
        val my = myIp()
        return JSONObject()
            .put("cmd", "start")
            .put("host", my)
            .put("port", 5000)
            .put("quality", quality())
            .put("tcp", false)
    }

    private fun startTelemetry() {
        if (telemetryReceiver != null) return
        telemetryReceiver = try {
            TelemetryReceiver(5002) { json -> ui.post { applyTelemetry(json) } }
        } catch (e: Exception) {
            null
        }
    }

    private fun startViewer(w: Int, h: Int) {
        if (demoMode || viewer != null) return
        val s = surface ?: return
        val v = RtpViewer(5000, s, onState = { state ->
            ui.post { tvState.text = state }
        }, onSize = { vw, vh ->
            ui.post {
                if (vw > 0 && vh > 0) {
                    videoW = vw
                    videoH = vh
                    applyVideoLayout()
                }
            }
        }, onStats = { fps, kbps, loss, _ ->
            ui.post {
                rxFps = fps
                rxKbps = kbps
                rxLoss = loss
                if (fps > 0) {
                    lastFrameAt = System.currentTimeMillis()
                    recoveryAttempts = 0
                    recoveryInterval = 3000L
                }
                abrEvaluate(fps, loss)
            }
        }, queueFrames = intent?.getIntExtra("queue_frames", 1) ?: 1,
            debugDecodeDelayMs = intent?.getIntExtra("decode_delay", 0) ?: 0
        )
        v.width = w
        v.height = h
        viewer = v
        v.start()
        lastFrameAt = System.currentTimeMillis()
        lastAbrChange = System.currentTimeMillis()
        abrCooldownUntil = System.currentTimeMillis() + 5000
    }

    private fun switchQuality(q: String) {
        Thread { sendControl(JSONObject().put("cmd", "quality").put("quality", q), waitReply = true) }.start()
        recordingFile = null
        btnRecord.text = "录制"
        viewer?.stop()
        viewer = null
        val (w, h) = expectedSize(q)
        videoW = w
        videoH = h
        applyVideoLayout()
        tvState.text = "切换画质: $q …"
        lastFrameAt = System.currentTimeMillis()
        recoveryCooldownUntil = System.currentTimeMillis() + 4000
        ui.postDelayed({ startViewer(w, h) }, 2000)
    }

    private fun stopAll() {
        if (!demoMode) {
            Thread { sendControl(JSONObject().put("cmd", "stop"), waitReply = true) }.start()
        }
        viewer?.stop()
        viewer = null
        recordingFile = null
        btnRecord.text = "录制"
        torchOn = false
        btnTorch.text = "灯光"
        tvOsd.text = ""
        desiredConnected = false
        prefs.edit().putBoolean("auto_connect", false).apply()
        tvState.text = if (demoMode) "演示模式" else "已断开"
        updateSummary()
    }

    private fun toggleRecording() {
        if (demoMode) {
            recordingFile = if (recordingFile == null) File(cacheDir, "demo.mp4") else null
            btnRecord.text = if (recordingFile != null) "停止录制" else "录制"
            return
        }
        val v = viewer
        if (v == null) {
            tvState.text = "先连接再录制"
            return
        }
        val current = recordingFile
        if (current == null) {
            val dir = getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: filesDir
            val name = "VideoLink_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
            val file = File(dir, name)
            v.startRecording(file)
            recordingFile = file
            btnRecord.text = "停止录制"
            tvState.text = "录制中…（从关键帧开始）"
        } else {
            val saved = v.stopRecording()
            recordingFile = null
            btnRecord.text = "录制"
            tvState.text = if (saved != null) "已保存: ${saved.absolutePath}" else "录制失败"
        }
    }

    private fun toggleAiQuick() {
        if (demoMode) {
            aiEnabled = !aiEnabled
            aiState = if (aiEnabled) "idle" else "idle"
            updateOsd()
            return
        }
        val enable = !aiEnabled
        val cmd = JSONObject()
            .put("cmd", "ai")
            .put("enabled", enable)
            .put("autonomy", if (enable) aiAutonomy else false)
        Thread { sendControl(cmd, waitReply = true) }.start()
    }

    private fun toggleTorch() {
        if (demoMode) {
            torchOn = !torchOn
            btnTorch.text = if (torchOn) "灯光关" else "灯光"
            return
        }
        torchOn = !torchOn
        btnTorch.text = if (torchOn) "灯光关" else "灯光"
        Thread { sendControl(JSONObject().put("cmd", "torch").put("on", torchOn), waitReply = true) }.start()
    }

    private fun toggleArm() {
        armed = !armed
        btnArm.text = if (armed) "上锁" else "解锁"
        if (!demoMode) {
            Thread { sendControl(JSONObject().put("cmd", "arm").put("on", armed), waitReply = true) }.start()
        }
    }

    private fun setControlMode(enabled: Boolean) {
        controlMode = enabled
        btnControl.text = when {
            carMode && enabled -> "退出驾驶"
            carMode -> "驾驶"
            enabled -> "退出控制"
            else -> "控制"
        }
        btnControl.setBackgroundResource(
            if (enabled) R.drawable.bg_button_primary else R.drawable.bg_button_secondary
        )
        stickLeft.visibility = if (enabled) View.VISIBLE else View.GONE
        stickRight.visibility = if (enabled && !carMode) View.VISIBLE else View.GONE
        btnHoverOverlay.visibility = if (enabled && !carMode) View.VISIBLE else View.GONE
        if (!enabled) {
            stickLeft.reset()
            stickRight.reset()
            stickX = 0f
            stickY = 0f
            stickR = 0f
            stickZ = 0f
            if (!demoMode) sendSticksOnce()
        }
        updateSummary()
    }

    private fun hover() {
        stickLeft.reset()
        stickRight.reset()
        stickX = 0f
        stickY = 0f
        stickR = 0f
        stickZ = 0f
        if (!demoMode) sendSticksOnce()
    }

    private fun sendSticksOnce() {
        val cmd = JSONObject()
            .put("cmd", "ctrl")
            .put("x", stickX.toDouble())
            .put("y", stickY.toDouble())
            .put("r", stickR.toDouble())
            .put("z", stickZ.toDouble())
        Thread { sendControl(cmd) }.start()
    }

    private fun sendAi() {
        val enabled = swAi.isChecked
        val autonomy = swAutonomy.isChecked && enabled
        if (demoMode) {
            aiEnabled = enabled
            aiAutonomy = autonomy
            updateOsd()
            return
        }
        Thread {
            sendControl(
                JSONObject().put("cmd", "ai").put("enabled", enabled).put("autonomy", autonomy),
                waitReply = true
            )
        }.start()
    }

    private fun sendAiPtt(on: Boolean) {
        if (!demoMode) {
            Thread { sendControl(JSONObject().put("cmd", "aiptt").put("on", on), waitReply = true) }.start()
        } else if (aiEnabled) {
            aiState = if (on) "listening" else "idle"
            updateOsd()
        }
    }

    private fun applyMode(car: Boolean) {
        carMode = car
        aiCard.visibility = if (car) View.VISIBLE else View.GONE
        btnArm.visibility = if (car) View.GONE else View.VISIBLE
        btnHover.visibility = if (car) View.GONE else View.VISIBLE
        btnHoverOverlay.visibility = if (!car && controlMode) View.VISIBLE else View.GONE
        stickRight.visibility = if (!car && controlMode) View.VISIBLE else View.GONE
        setControlMode(controlMode)
        updateSummary()
    }

    private fun applyDemo(enabled: Boolean, initial: Boolean = false) {
        demoMode = enabled
        programmaticQuality = true
        swDemo.isChecked = enabled
        programmaticQuality = false
        prefs.edit().putBoolean("demo_mode", enabled).apply()
        if (enabled) {
            desiredConnected = false
            viewer?.stop()
            viewer = null
            telemetryReceiver?.close()
            telemetryReceiver = null
            demoFeed.visibility = View.VISIBLE
            surfaceView.visibility = View.GONE
            tvState.text = "演示模式 · 无设备"
            // 造一组遥测，便于看效果
            droneBat = 78
            droneRssi = -46
            droneLink = 866
            droneTemp = 33.5f
            droneChg = true
            rxKbps = 3400
            rxFps = 30
            rxLoss = 0f
            updateOsd()
        } else if (!initial) {
            demoFeed.visibility = View.GONE
            surfaceView.visibility = View.VISIBLE
            tvState.text = "未连接"
            resetTelemetry()
        }
        updateSummary()
    }

    private fun resetTelemetry() {
        droneBat = -1
        droneRssi = -127
        droneLink = 0
        rxKbps = 0
        rxFps = 0
        rxLoss = 0f
        aiEnabled = false
        updateOsd()
    }

    private fun applyTelemetry(j: JSONObject) {
        lastTeleAt = System.currentTimeMillis()
        droneBat = j.optInt("bat", -1)
        droneChg = j.optBoolean("chg", false)
        droneTemp = j.optDouble("temp", 0.0).toFloat()
        droneRssi = j.optInt("rssi", -127)
        droneLink = j.optInt("link", 0)
        teleFps = j.optInt("fps", 0)
        if (j.has("lat")) {
            gpsLat = j.optDouble("lat")
            gpsLon = j.optDouble("lon")
            gpsSpeed = j.optDouble("speed", 0.0).toFloat()
            gpsAlt = j.optDouble("alt", 0.0).toFloat()
            gpsHeading = j.optDouble("course", 0.0).toFloat()
            gpsAcc = j.optDouble("acc", 0.0).toFloat()
            gpsAgeSec = j.optLong("age", 0L)
            gpsSats = j.optInt("sats", -1)
            prefs.edit().putFloat("last_lat", gpsLat.toFloat()).putFloat("last_lon", gpsLon.toFloat()).apply()
            minimap.setFallback(gpsLat, gpsLon)
            fullMap?.setFallback(gpsLat, gpsLon)
            if (gpsAgeSec <= 30L) {
                if (!homeSet && gpsAcc in 0.1f..25f) {
                    homeSet = true
                    homeLat = gpsLat
                    homeLon = gpsLon
                    minimap.setHome(gpsLat, gpsLon)
                    fullMap?.setHome(gpsLat, gpsLon)
                }
                minimap.accuracyM = gpsAcc
                minimap.update(gpsLat, gpsLon, gpsHeading, gpsSpeed)
                fullMap?.let {
                    it.accuracyM = gpsAcc
                    it.update(gpsLat, gpsLon, gpsHeading, gpsSpeed)
                }
            }
        }
        val fc = j.optJSONObject("fc")
        if (fc != null) {
            fcPresent = fc.optBoolean("connected", false)
            fcVolt = fc.optDouble("volt", 0.0).toFloat()
            fcBatPct = fc.optInt("bat", -1)
            fcAlt = fc.optDouble("altRel", 0.0).toFloat()
            fcSpeed = fc.optDouble("gs", 0.0).toFloat()
            fcHeading = fc.optDouble("hdg", 0.0).toFloat()
            fcSats = fc.optInt("sats", -1)
            fcMode = fc.optString("mode", "")
            fcArmed = fc.optBoolean("armed", false)
        }
        val ai = j.optJSONObject("ai")
        if (ai != null) {
            aiEnabled = ai.optBoolean("enabled", false)
            aiAutonomy = ai.optBoolean("autonomy", false)
            aiState = ai.optString("state", "idle")
            aiEmotion = ai.optString("emotion", "neutral")
            aiUser = ai.optString("user", "")
            aiReply = ai.optString("reply", "")
            aiUpdating = true
            swAi.isChecked = aiEnabled
            swAutonomy.isChecked = aiAutonomy
            swAutonomy.isEnabled = aiEnabled
            aiUpdating = false
        }
    }

    private fun updateSummary() {
        val q = when {
            rb1080.isChecked -> "1080p"
            rbUltra.isChecked -> "240fps"
            else -> "720p"
        }
        val link = when {
            demoMode -> "演示"
            viewer == null -> "未连接"
            else -> "${rxFps}fps · ${"%.1f".format(Locale.US, rxKbps / 1000f)}M"
        }
        val ai = if (carMode && aiEnabled) " · AI $aiState" else ""
        tvSummary.text = "${modeLabel()} · $q · $link$ai"
        if (recordingFile != null) tvSummary.text = tvSummary.text.toString() + " · REC"
    }

    private fun updateOsd() {
        localBat = readBattery()
        localRssi = readWifiRssi()
        updateSummary()

        val now = System.currentTimeMillis()
        val videoLost = !demoMode && viewer != null &&
            (lastFrameAt == 0L || now - lastFrameAt > 2000)

        val connected = viewer != null
        val teleLive = demoMode || (connected && lastTeleAt > 0 && now - lastTeleAt < 5000)
        warningText = when {
            videoLost -> "SIGNAL LOST"
            !connected && !demoMode -> ""
            !teleLive -> "TELEMETRY LOST"
            droneBat in 0..20 -> "LOW BATTERY ${droneBat}%"
            droneRssi < -75 -> "WEAK LINK ${droneRssi}dBm"
            rxLoss > 3f -> "PACKET LOSS ${String.format(Locale.US, "%.1f", rxLoss)}%"
            else -> ""
        }
        warningActive = warningText.isNotEmpty()

        val lines = ArrayList<Pair<String, Float>>()

        lines.add(
            buildString {
                append("DRONE  BAT ").append(if (droneBat in 0..100) "$droneBat%" else "--")
                if (droneChg) append(" CHG")
                if (droneTemp > 0) append(String.format(Locale.US, " %.1fC", droneTemp))
                append("  RSSI ").append(if (droneRssi < 0) "$droneRssi" else "--").append("dBm")
                if (droneLink > 0) append("  ${droneLink}M")
            } to 0.95f
        )

        if (fcPresent) {
            lines.add(
                buildString {
                    append("FC     ")
                    if (fcVolt > 0) append(String.format(Locale.US, "%.1fV ", fcVolt))
                    if (fcBatPct in 0..100) append("$fcBatPct% ")
                    append("ALT ${fcAlt.toInt()}m  SPD ${fcSpeed.toInt()}m/s  HDG ${fcHeading.toInt()}°")
                    if (fcSats >= 0) append("  SAT $fcSats")
                    if (fcMode.isNotEmpty()) append("  $fcMode")
                    if (fcArmed) append("  ARMED")
                } to 0.95f
            )
        } else {
            lines.add(
                buildString {
                    append("PHONE  GPS ")
                    if (!gpsLat.isNaN()) {
                        append(
                            String.format(
                                Locale.US, "%.6f, %.6f  %.0fm/s  %.0fm",
                                gpsLat, gpsLon, gpsSpeed, gpsAlt
                            )
                        )
                        if (gpsAcc > 0f) append(String.format(Locale.US, "  ±%.1fm", gpsAcc))
                        if (gpsSats >= 0) append("  ${gpsSats}SAT")
                        if (gpsAgeSec > 30L) append("  STALE ${gpsAgeSec}s")
                        append("  (参考)")
                    } else {
                        append(if (demoMode) "39.904200, 116.407400  0m/s  45m (模拟)" else "--（无定位，仅参考）")
                    }
                } to 0.30f
            )
        }

        lines.add(
            buildString {
                append("VIDEO  ${rxFps}fps  ${rxKbps}kbps  LOST ")
                    .append(String.format(Locale.US, "%.1f", rxLoss)).append('%')
                if (recordingFile != null) append("  REC")
                if (abrEnabled && abrBitrate > 0) {
                    append("  ABR ").append(String.format(Locale.US, "%.1fM", abrBitrate / 1_000_000f))
                }
            } to 0.70f
        )

        if (carMode && aiEnabled) {
            lines.add(
                buildString {
                    append("AI     ").append(aiState)
                    if (aiEmotion != "neutral") append(" · ").append(aiEmotion)
                    if (aiAutonomy) append(" · AUTO")
                } to 0.55f
            )
        }

        if (carMode && controlMode) {
            lines.add(
                ("CAR  T " + fmtSigned(stickY) + "  S " + fmtSigned(stickX) + "  (差速)") to 0.85f
            )
        } else if (!carMode && (controlMode || armed)) {
            lines.add(
                buildString {
                    append("CTRL  F ").append(fmtSigned(stickY))
                        .append("  S ").append(fmtSigned(stickX))
                        .append("  Y ").append(fmtSigned(stickR))
                        .append("  Z ").append(fmtSigned(stickZ))
                    if (armed) append("  ARMED")
                    if (!fcPresent) append("  (PX4 未连接)")
                } to 0.85f
            )
        }

        lines.add("GND    BAT ${localBat}%  RSSI ${localRssi}dBm" to 0.45f)

        if (warningText == "SIGNAL LOST") {
            lines.add("SIGNAL LOST" to 1f)
        } else if (warningActive) {
            lines.add("$warnPrefix$warningText" to 1f)
        }

        osdLines = lines
        renderOsd()

        if (videoLost) tvState.text = "信号丢失，等待恢复…"

        tvAiState.text = if (aiEnabled) {
            "AI: $aiState" + (if (aiEmotion != "neutral") " · $aiEmotion" else "") +
                (if (aiAutonomy) " · 自主" else "")
        } else {
            "AI: 关闭"
        }
        tvAiTranscript.text = if (aiUser.isNotEmpty() || aiReply.isNotEmpty()) {
            (if (aiUser.isNotEmpty()) "你: $aiUser\n" else "") +
                (if (aiReply.isNotEmpty()) "AI: $aiReply" else "")
        } else {
            "—"
        }
        btnAiQuick.text = if (aiEnabled) "AI 开" else "AI"
        btnAiQuick.setBackgroundResource(
            if (aiEnabled) R.drawable.bg_button_primary else R.drawable.bg_button_secondary
        )
    }

    private fun fmtSigned(v: Float): String = String.format(Locale.US, "%+.2f", v)

    /** 全屏：无背景、半透明；告警时红色闪烁。非全屏：正常卡片样式。 */
    private fun showFullMap() {
        if (mapDialog != null) return
        val dialogTheme = if (android.os.Build.VERSION.SDK_INT >= 21) {
            android.R.style.Theme_Material_NoActionBar_Fullscreen
        } else {
            android.R.style.Theme_Holo_NoActionBar_Fullscreen
        }
        val dialog = Dialog(this, dialogTheme)
        val root = FrameLayout(this).apply { setBackgroundColor(0xFF020A0E.toInt()) }

        val map = MiniMapView(this).apply {
            interactive = true
            fullscreenMode = true
            alpha = 1f
            setGcjEnabled(swGcj.isChecked)
            accuracyM = gpsAcc
            setFallback(
                prefs.getFloat("last_lat", 39.9042f).toDouble(),
                prefs.getFloat("last_lon", 116.4074f).toDouble()
            )
        }
        minimap.syncStateTo(map)
        if (!gpsLat.isNaN()) {
            map.setHome(homeLat, homeLon)
            map.update(gpsLat, gpsLon, gpsHeading, gpsSpeed)
        }
        root.addView(map, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))

        val d = resources.displayMetrics.density
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((14 * d).toInt(), (12 * d).toInt(), (14 * d).toInt(), (12 * d).toInt())
        }
        val title = TextView(this).apply {
            text = "MAP"
            textSize = 18f
            setTextColor(0xFFFFFFFF.toInt())
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        bar.addView(title)

        fun pill(label: String, action: () -> Unit) {
            val b = Button(this)
            b.text = label
            b.textSize = 14f
            b.isAllCaps = false
            b.setTextColor(0xFFFFFFFF.toInt())
            b.background = resources.getDrawable(R.drawable.bg_osd)
            b.minWidth = 0
            b.setPadding((12 * d).toInt(), 0, (12 * d).toInt(), 0)
            b.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                (40 * d).toInt()
            ).apply { marginStart = (8 * d).toInt() }
            b.setOnClickListener { action() }
            bar.addView(b)
        }
        pill("+") { map.zoomBy(1) }
        pill("-") { map.zoomBy(-1) }
        pill(if (legacyUi) "中" else "◎") { map.recenter() }
        pill("关闭") { dialog.dismiss() }

        root.addView(bar, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP
        ))

        dialog.setContentView(root)
        dialog.setOnDismissListener {
            mapDialog = null
            fullMap = null
        }
        dialog.show()
        dialog.window?.setBackgroundDrawableResource(android.R.color.black)
        mapDialog = dialog
        fullMap = map
    }

    private fun ensureLocalLocationPermission() {
        if (android.os.Build.VERSION.SDK_INT >= 23 &&
            checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(
                    android.Manifest.permission.ACCESS_FINE_LOCATION,
                    android.Manifest.permission.ACCESS_COARSE_LOCATION
                ),
                2
            )
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        if (requestCode == 2 && grantResults.isNotEmpty() &&
            grantResults[0] == PackageManager.PERMISSION_GRANTED
        ) {
            loadLocalFallback()
        }
    }

    /** 无被控端 GPS 时，用地面手机自己的位置作为地图中心（青岛等当地位置）。 */
    private fun loadLocalFallback() {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 23 &&
                checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
            var best: Location? = null
            for (p in listOf(
                LocationManager.GPS_PROVIDER,
                LocationManager.NETWORK_PROVIDER,
                LocationManager.PASSIVE_PROVIDER
            )) {
                val l = try {
                    lm.getLastKnownLocation(p)
                } catch (_: Exception) {
                    null
                }
                if (l != null && (best == null || l.time > best.time)) best = l
            }
            if (best != null) {
                minimap.setFallback(best.latitude, best.longitude)
                minimap.recenter()
                fullMap?.setFallback(best.latitude, best.longitude)
                if (viewer == null && gpsLat.isNaN()) {
                    tvState.text = "本机位置（暂无被控端 GPS）"
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun applyOsdStyle() {
        val density = resources.displayMetrics.density
        val lp = tvOsd.layoutParams as FrameLayout.LayoutParams
        if (fullscreen) {
            tvOsd.setBackgroundColor(0x00000000)
            tvOsd.setPadding(0, 0, 0, 0)
            tvOsd.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 9.5f)
            lp.topMargin = (12 * density).toInt()
        } else {
            tvOsd.setBackgroundResource(R.drawable.bg_osd)
            val p = (10 * density).toInt()
            tvOsd.setPadding(p, p, p, p)
            tvOsd.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 11f)
            lp.topMargin = (70 * density).toInt()
        }
        tvOsd.layoutParams = lp
        renderOsd()
    }

    private fun renderOsd() {
        if (osdLines.isEmpty()) {
            tvOsd.text = ""
            return
        }
        if (!fullscreen) {
            tvOsd.text = osdLines.joinToString("\n") { it.first }
            tvOsd.setTextColor(if (warningActive) 0xFFFF453A.toInt() else 0xFF30D158.toInt())
            tvOsd.alpha = 1f
            return
        }
        val sb = android.text.SpannableStringBuilder()
        for (i in osdLines.indices) {
            val (textContent, alpha) = osdLines[i]
            val isWarning = warningActive &&
                (textContent == "SIGNAL LOST" || textContent.startsWith(warnPrefix))
            val base = if (isWarning) 0xFFFF453A.toInt() else 0xFF30D158.toInt()
            val a = if (isWarning) (if (blinkOn) 1f else 0.25f) else alpha
            val start = sb.length
            sb.append(textContent)
            sb.setSpan(
                android.text.style.ForegroundColorSpan(applyAlpha(base, a)),
                start,
                sb.length,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            if (i < osdLines.lastIndex) sb.append('\n')
        }
        tvOsd.text = sb
        tvOsd.alpha = 1f
    }

    private fun applyAlpha(color: Int, alpha: Float): Int {
        val a = (alpha.coerceIn(0f, 1f) * 255f).toInt()
        return (color and 0x00FFFFFF) or (a shl 24)
    }

    private fun readBattery(): Int {
        return try {
            val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return -1
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            if (level >= 0 && scale > 0) level * 100 / scale else -1
        } catch (e: Exception) {
            -1
        }
    }

    @Suppress("DEPRECATION")
    private fun readWifiRssi(): Int {
        return try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val r = wm.connectionInfo.rssi
            if (r < 0) r else -127
        } catch (e: Exception) {
            -127
        }
    }

    /** 图传作为背景：等比放大填满屏幕（cover），居中裁切。 */
    private fun applyVideoLayout() {
        if (videoW <= 0 || videoH <= 0) return
        val cw = videoContainer.width
        val ch = videoContainer.height
        if (cw <= 0 || ch <= 0) return
        val scale = max(cw.toFloat() / videoW, ch.toFloat() / videoH)
        val w = (videoW * scale).toInt()
        val h = (videoH * scale).toInt()
        surfaceView.layoutParams = FrameLayout.LayoutParams(w, h, Gravity.CENTER)
    }

    private fun toggleFullscreen() {
        fullscreen = !fullscreen
        if (fullscreen) {
            settingsPanel.visibility = View.GONE
            topBar.visibility = View.GONE
            dock.visibility = View.GONE
            scrimTop.visibility = View.GONE
            scrimBottom.visibility = View.GONE
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                )
            btnFullscreen.text = "退出全屏"
        } else {
            topBar.visibility = View.VISIBLE
            dock.visibility = View.VISIBLE
            scrimTop.visibility = View.VISIBLE
            scrimBottom.visibility = View.VISIBLE
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
            btnFullscreen.text = "全屏"
        }
        applyOsdStyle()
        updateOsd()
        videoContainer.post { applyVideoLayout() }
    }

    private fun abrEvaluate(fps: Int, loss: Float) {
        if (!abrEnabled || viewer == null || demoMode) return
        val now = System.currentTimeMillis()
        if (now < abrCooldownUntil) return

        val expected = if (teleFps > 0) teleFps else 30
        val ratio = if (expected > 0) fps.toFloat() / expected else 1f

        when {
            loss > 2f || ratio < 0.75f -> {
                badCount++
                goodCount = 0
            }
            loss < 0.5f && ratio > 0.95f -> {
                goodCount++
                badCount = 0
            }
            else -> {
            }
        }

        val mode = quality()
        val (minB, maxB) = modeRange(mode)
        val current = if (abrBitrate > 0) abrBitrate else maxOf(minB, rxKbps * 1000)

        if (badCount >= 2) {
            badCount = 0
            var target = (current * 0.7).toInt()
            if (target < minB) {
                if (mode == "1080p") {
                    programmaticQuality = true
                    rb720.isChecked = true
                    programmaticQuality = false
                    abrBitrate = 0
                    abrCooldownUntil = now + 8000
                    if (!demoMode) switchQuality("720p")
                    return
                }
                target = minB
            }
            if (!demoMode) sendBitrate(target) else abrBitrate = target
            lastAbrChange = now
            abrCooldownUntil = now + 2500
        } else if (goodCount >= 6) {
            goodCount = 0
            var target = (current * 1.15).toInt().coerceAtMost(maxB)
            if (target >= maxB && mode == "720p" && now - lastAbrChange > 15000) {
                programmaticQuality = true
                rb1080.isChecked = true
                programmaticQuality = false
                abrBitrate = 0
                abrCooldownUntil = now + 10000
                if (!demoMode) switchQuality("1080p")
                return
            }
            if (!demoMode) sendBitrate(target) else abrBitrate = target
            lastAbrChange = now
            abrCooldownUntil = now + 2000
        }
    }

    private fun modeRange(q: String): Pair<Int, Int> = when (q) {
        "1080p" -> 2_000_000 to 8_000_000
        "ultra" -> 2_000_000 to 6_000_000
        else -> 1_200_000 to 4_000_000
    }

    private fun sendBitrate(bps: Int) {
        abrBitrate = bps
        Thread { sendControl(JSONObject().put("cmd", "bitrate").put("bps", bps), waitReply = true) }.start()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surface = holder.surface
        if (demoMode) return
        if (autoConnect) {
            autoConnect = false
            if (etSource.text.toString().trim().isEmpty()) {
                AutoDiscovery.start(this)
            } else {
                connect()
            }
        } else if (autoStart) {
            autoStart = false
            val (w, h) = expectedSize(quality())
            videoW = w
            videoH = h
            applyVideoLayout()
            startTelemetry()
            startViewer(w, h)
        } else if (!demoMode && etSource.text.toString().trim().isEmpty()) {
            // 开发板没有屏幕：打开 App 先自动发现，首次连接会自动配对。
            AutoDiscovery.start(this)
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        applyVideoLayout()
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        viewer?.stop()
        viewer = null
        surface = null
    }

    override fun onDestroy() {
        osdHandler.removeCallbacksAndMessages(null)
        mapDialog?.dismiss()
        mapDialog = null
        fullMap = null
        telemetryReceiver?.close()
        telemetryReceiver = null
        viewer?.stop()
        viewer = null
        super.onDestroy()
    }
}
