package dev.opencode.videolink

/**
 * 无人机控制（PX4 预留）。
 *
 * 仅人工摇杆指令（PX4 Position 模式），不涉及手机传感器融合。
 * 手机 GPS/IMU 等不参与飞控，禁止作为飞行信息源。
 *
 * 手机虚拟摇杆 -> PX4 Position 模式（不是油门直控）：
 *  - 左摇杆：前后（y）/ 左右（x）
 *  - 右摇杆：偏航（r）/ 升降（z，位置模式下为爬升率）
 *
 * 后续 USB 接 PX4 时，在发送处二选一实现：
 *  1) MAVLink MANUAL_CONTROL (#69)：
 *       x = 左右[-1000,1000], y = 前后[-1000,1000],
 *       z = 升降[0,1000]（映射为 500+stick*500）, r = 偏航[-1000,1000]
 *     与 RC 摇杆一致，PX4 在 Position 模式下按位置/速度控制。
 *  2) MAVLink SET_POSITION_TARGET_LOCAL_NED (#84)：
 *       vx/vy/vz + yaw_rate，frame = MAV_FRAME_BODY_NED；
 *       type_mask 打开 vx/vy/vz/yaw_rate（关闭位置/加速度项）。
 *     需要 PX4 Offboard 模式，适合后续自主飞行/模型控制。
 *
 * 安全：超过 400ms 没有新指令，自动回零（悬停）。
 */
object DroneControl {
    @Volatile
    var armed = false
        private set

    @Volatile
    var x = 0f
        private set

    @Volatile
    var y = 0f
        private set

    @Volatile
    var r = 0f
        private set

    @Volatile
    var z = 0f
        private set

    @Volatile
    private var lastCmdAt = 0L

    init {
        Thread({
            while (true) {
                try {
                    Thread.sleep(100)
                    if (lastCmdAt > 0 && System.currentTimeMillis() - lastCmdAt > 400) {
                        x = 0f
                        y = 0f
                        r = 0f
                        z = 0f
                    }
                } catch (_: InterruptedException) {
                }
            }
        }, "DroneDeadman").apply { isDaemon = true }.start()
    }

    fun setSticks(nx: Float, ny: Float, nr: Float, nz: Float) {
        x = nx.coerceIn(-1f, 1f)
        y = ny.coerceIn(-1f, 1f)
        r = nr.coerceIn(-1f, 1f)
        z = nz.coerceIn(-1f, 1f)
        lastCmdAt = System.currentTimeMillis()
    }

    fun setArmed(value: Boolean) {
        armed = value
    }

    /**
     * 预留给后续“端侧模型/自主控制”：直接下发机体系速度（m/s）与偏航角速度（rad/s）。
     * 不经过摇杆，也不在界面上暴露（仅代码接口）。
     * 接入 PX4 时对应 MAVLink SET_POSITION_TARGET_LOCAL_NED (#84, MAV_FRAME_BODY_NED)。
     */
    @Volatile
    var autonomyVx = 0f
        private set

    @Volatile
    var autonomyVy = 0f
        private set

    @Volatile
    var autonomyVz = 0f
        private set

    @Volatile
    var autonomyYawRate = 0f
        private set

    fun setAutonomyVelocity(vx: Float, vy: Float, vz: Float, yawRate: Float) {
        autonomyVx = vx
        autonomyVy = vy
        autonomyVz = vz
        autonomyYawRate = yawRate
        lastCmdAt = System.currentTimeMillis()
    }
}
