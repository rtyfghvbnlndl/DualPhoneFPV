package dev.opencode.videolink

import org.json.JSONObject

/**
 * 车机 AI 入口（车模式，仅地面站可控）。
 *
 * 现状：状态机 + 控制面已实现，真实大模型会话留插槽：
 *  - 语音：Realtime API（WebSocket，16k PCM 上行 / 24k 下行）；
 *  - 视觉：1-2fps JPEG 按需上传；
 *  - 动作：只输出受限动作，交给安全层钳制后走 CarLink；
 *  - 手动控制/急停永远优先，AI 立即让权。
 */
object AiCompanion {
    @Volatile
    var enabled = false
        private set

    @Volatile
    var autonomy = false
        private set

    /** idle / listening / thinking / speaking / autonomy */
    @Volatile
    var state = "idle"
        private set

    @Volatile
    var emotion = "neutral"
        private set

    @Volatile
    var lastUser = ""
        private set

    @Volatile
    var lastReply = ""
        private set

    private var ptt = false

    fun setEnabled(on: Boolean) {
        if (on) {
            enabled = true
            state = "idle"
        } else {
            stopAll()
        }
    }

    fun setAutonomy(on: Boolean) {
        autonomy = on && enabled
        state = when {
            autonomy -> "autonomy"
            enabled -> "idle"
            else -> "idle"
        }
    }

    /** 地面站「按住说话」：按下开始拾音，松开进入思考/回复。 */
    fun setPtt(on: Boolean) {
        if (!enabled) return
        ptt = on
        if (on) {
            state = "listening"
            lastUser = ""
            return
        }
        if (state == "listening") {
            state = "thinking"
            lastUser = "（本地语音输入占位）"
            Thread({
                try {
                    Thread.sleep(700)
                    state = "speaking"
                    emotion = "happy"
                    lastReply = "我在，已听到你。接入大模型后这里会显示真实回复。"
                    Thread.sleep(1600)
                    state = if (autonomy) "autonomy" else "idle"
                    emotion = "neutral"
                } catch (_: InterruptedException) {
                }
            }, "AiStub").start()
        }
    }

    fun stopAll() {
        enabled = false
        autonomy = false
        ptt = false
        state = "idle"
        emotion = "neutral"
    }

    fun toJson(): JSONObject = JSONObject()
        .put("enabled", enabled)
        .put("autonomy", autonomy)
        .put("state", state)
        .put("emotion", emotion)
        .put("user", lastUser)
        .put("reply", lastReply)
        .put("ptt", ptt)
}
