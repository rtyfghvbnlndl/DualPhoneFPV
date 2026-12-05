package dev.opencode.videolink

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbManager
import android.os.Build
import com.hoho.android.usbserial.driver.UsbSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import java.util.concurrent.Executors

/**
 * ESP32 USB 串口（OTG）：手机作为 USB Host，下发电机差速指令。
 *
 * 支持两类设备：
 *  1) 经典 ESP32 开发板（CP210x / CH340 / FTDI / CDC ACM）—— 走 usb-serial-for-android；
 *  2) ESP32-S3/C3 原生 USB Serial/JTAG（Espressif VID 0x303A）—— 走原始批量端点。
 */
class UsbEsp32(private val context: Context) {

    companion object {
        const val ACTION_PERM = "dev.opencode.videolink.USB_PERMISSION"
        private const val ESPRESSIF_VID = 0x303A
    }

    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private val executor = Executors.newSingleThreadExecutor()

    private var port: UsbSerialPort? = null
    private var rawConnection: UsbDeviceConnection? = null
    private var rawOut: UsbEndpoint? = null

    @Volatile
    var connected = false
        private set

    @Volatile
    var status = "ESP32: 未连接"
        private set

    fun connect(activity: Activity, onResult: (Boolean, String) -> Unit) {
        val drivers = try {
            UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)
        } catch (e: Exception) {
            emptyList()
        }
        if (drivers.isNotEmpty()) {
            val driver = drivers.first()
            withPermission(activity, driver.device) { granted ->
                if (granted) openDriver(driver, onResult)
                else fail("USB 权限被拒绝", onResult)
            }
            return
        }

        // Espressif 原生 USB（USB Serial/JTAG）
        val esp = usbManager.deviceList.values.firstOrNull { it.vendorId == ESPRESSIF_VID }
        if (esp == null) {
            fail("未发现 USB 串口设备（检查 OTG/线材）", onResult)
            return
        }
        withPermission(activity, esp) { granted ->
            if (granted) openRaw(esp, onResult)
            else fail("USB 权限被拒绝", onResult)
        }
    }

    private fun withPermission(activity: Activity, device: UsbDevice, callback: (Boolean) -> Unit) {
        if (usbManager.hasPermission(device)) {
            callback(true)
            return
        }
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val intent = Intent(ACTION_PERM).setPackage(context.packageName)
        val pending = PendingIntent.getBroadcast(activity, 0, intent, flags)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                try {
                    activity.unregisterReceiver(this)
                } catch (_: Exception) {
                }
                callback(i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false))
            }
        }
        if (Build.VERSION.SDK_INT >= 33) {
            activity.registerReceiver(receiver, IntentFilter(ACTION_PERM), Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            activity.registerReceiver(receiver, IntentFilter(ACTION_PERM))
        }
        usbManager.requestPermission(device, pending)
    }

    private fun openDriver(driver: UsbSerialDriver, onResult: (Boolean, String) -> Unit) {
        try {
            val connection = usbManager.openDevice(driver.device)
            if (connection == null) {
                fail("打开 USB 设备失败", onResult)
                return
            }
            val p = driver.ports[0]
            p.open(connection)
            p.setParameters(115200, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
            port = p
            connected = true
            val devName = if (Build.VERSION.SDK_INT >= 21) {
                driver.device.productName ?: driver.device.deviceName
            } else {
                driver.device.deviceName
            }
            status = "ESP32: 已连接 $devName"
            onResult(true, status)
        } catch (e: Exception) {
            fail("串口打开失败: ${e.message}", onResult)
        }
    }

    private fun openRaw(device: UsbDevice, onResult: (Boolean, String) -> Unit) {
        try {
            val connection = usbManager.openDevice(device)
            if (connection == null) {
                fail("打开 USB 设备失败", onResult)
                return
            }
            for (i in 0 until device.interfaceCount) {
                val intf = device.getInterface(i)
                var out: UsbEndpoint? = null
                for (e in 0 until intf.endpointCount) {
                    val ep = intf.getEndpoint(e)
                    if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK &&
                        ep.direction == UsbConstants.USB_DIR_OUT
                    ) {
                        out = ep
                    }
                }
                if (out != null) {
                    if (connection.claimInterface(intf, true)) {
                        rawConnection = connection
                        rawOut = out
                        connected = true
                        status = "ESP32: 已连接（USB Serial/JTAG）"
                        onResult(true, status)
                        return
                    }
                }
            }
            connection.close()
            fail("ESP32 未找到可用串口端点", onResult)
        } catch (e: Exception) {
            fail("USB Serial/JTAG 打开失败: ${e.message}", onResult)
        }
    }

    fun write(data: ByteArray): Boolean {
        val p = port
        val ep = rawOut
        val conn = rawConnection
        return try {
            executor.execute {
                try {
                    if (p != null) {
                        p.write(data, 200)
                    } else if (ep != null && conn != null) {
                        conn.bulkTransfer(ep, data, data.size, 200)
                    }
                } catch (_: Exception) {
                }
            }
            p != null || (ep != null && conn != null)
        } catch (e: Exception) {
            false
        }
    }

    private fun fail(message: String, onResult: (Boolean, String) -> Unit) {
        status = message
        onResult(false, status)
    }

    fun close() {
        try {
            port?.close()
        } catch (_: Exception) {
        }
        port = null
        try {
            rawConnection?.close()
        } catch (_: Exception) {
        }
        rawConnection = null
        rawOut = null
        connected = false
        status = "ESP32: 未连接"
    }
}

/** 当前车辆/飞机模式，用于遥测上报。模型自主控制仅保留接口，不上界面。 */
object AppMode {
    @Volatile
    var car = false
}
