package com.example.robotkiosk

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.hoho.android.usbserial.driver.CdcAcmSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import com.hoho.android.usbserial.util.SerialInputOutputManager

/**
 * シリアル通信（USB シリアル）の QR リーダーから読んだ文字列を受け取る。
 * Posiflex には Opticon の USB リーダー（USB-COM = CDC-ACM モード）がつながっている。
 * FTDI・CP210x・CH34x・PL2303 などの USB シリアル変換にも対応（usb-serial-for-android）。
 *
 * 1 回の読み取りは、CR または LF で区切る。区切りがないリーダーでも、150ms 何も来なければ 1 回分とみなす。
 */
class SerialQrReader(
    context: Context,
    private val baud: () -> Int,
    private val onScan: (String) -> Unit,
    private val onStatus: (String?) -> Unit = {},
) {
    private val ctx = context.applicationContext
    private val usb = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
    private val main = Handler(Looper.getMainLooper())
    private var port: UsbSerialPort? = null
    private var io: SerialInputOutputManager? = null
    private var device: UsbDevice? = null
    private var asking = false
    private val buf = StringBuilder()
    private val flush = Runnable { emit() }

    /** 接続中のリーダーの名前（未接続なら null） */
    val connectedName: String?
        get() = device?.let { d -> d.productName?.trim()?.takeIf { it.isNotEmpty() } ?: "USB シリアル %04X:%04X".format(d.vendorId, d.productId) }

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            when (intent.action) {
                ACTION_PERMISSION -> { asking = false; connect() }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> main.postDelayed({ connect() }, 500)
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    val d = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
                    if (d == null || d.deviceName == device?.deviceName) close()
                }
            }
        }
    }

    fun start() {
        val f = IntentFilter().apply {
            addAction(ACTION_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        // USB の抜き差しはシステムから届くので EXPORTED（許可の返事はパッケージ指定の PendingIntent で届く）
        ContextCompat.registerReceiver(ctx, usbReceiver, f, ContextCompat.RECEIVER_EXPORTED)
        connect()
    }

    fun stop() {
        runCatching { ctx.unregisterReceiver(usbReceiver) }
        close()
    }

    /** つなぎ直す（設定画面の「再接続」、ボーレート変更のあと） */
    fun reconnect() {
        close()
        asking = false
        connect()
    }

    /** まだつながっていなければつなぐ（onResume からも呼ぶ） */
    @Synchronized
    fun connect() {
        if (port != null) return
        val driver = findDriver() ?: run { onStatus(null); return }
        val d = driver.device
        if (!usb.hasPermission(d)) {
            if (!asking) {
                asking = true
                val pi = PendingIntent.getBroadcast(
                    ctx, 1, Intent(ACTION_PERMISSION).setPackage(ctx.packageName),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                )
                usb.requestPermission(d, pi)
            }
            return
        }
        val conn = usb.openDevice(d) ?: run { Log.w(TAG, "openDevice failed"); return }
        val p = driver.ports.firstOrNull() ?: run { conn.close(); return }
        try {
            p.open(conn)
            p.setParameters(baud(), 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
            runCatching { p.dtr = true; p.rts = true }
            val m = SerialInputOutputManager(p, object : SerialInputOutputManager.Listener {
                override fun onNewData(data: ByteArray) = received(data)
                override fun onRunError(e: Exception) {
                    Log.w(TAG, "serial stopped: ${e.message}")
                    main.post { close() }
                }
            })
            m.start()
            port = p; io = m; device = d
            Log.i(TAG, "connected ${connectedName} @${baud()}")
            onStatus(connectedName)
        } catch (e: Exception) {
            Log.w(TAG, "open failed: ${e.message}")
            runCatching { p.close() }
            onStatus(null)
        }
    }

    @Synchronized
    private fun close() {
        runCatching { io?.stop() }
        runCatching { port?.close() }
        io = null; port = null
        val was = device != null
        device = null
        if (was) onStatus(null)
    }

    /** プリンター（Posiflex VID 0x0D3A）以外の USB シリアル機器を探す */
    private fun findDriver(): UsbSerialDriver? {
        val prober = UsbSerialProber.getDefaultProber()
        val candidates = usb.deviceList.values.filter { it.vendorId != POSIFLEX_VID }
        for (d in candidates) prober.probeDevice(d)?.let { return it }
        // 既定の一覧にない CDC-ACM 機器（USB-COM モードのリーダーなど）
        for (d in candidates) {
            val cdc = (0 until d.interfaceCount).any {
                val c = d.getInterface(it).interfaceClass
                c == UsbConstants.USB_CLASS_COMM || c == UsbConstants.USB_CLASS_CDC_DATA
            }
            if (cdc) return CdcAcmSerialDriver(d)
        }
        return null
    }

    private fun received(data: ByteArray) {
        val text = String(data, Charsets.UTF_8)
        main.post {
            for (ch in text) {
                if (ch == '\r' || ch == '\n') emit() else buf.append(ch)
            }
            main.removeCallbacks(flush)
            if (buf.isNotEmpty()) main.postDelayed(flush, IDLE_MS)
        }
    }

    private fun emit() {
        main.removeCallbacks(flush)
        val code = buf.toString().trim { it <= ' ' }
        buf.setLength(0)
        if (code.isNotEmpty()) onScan(code)
    }

    companion object {
        private const val TAG = "SerialQrReader"
        private const val ACTION_PERMISSION = "com.example.robotkiosk.SERIAL_PERMISSION"
        private const val POSIFLEX_VID = 0x0D3A
        private const val IDLE_MS = 150L
        val BAUDS = intArrayOf(9600, 19200, 38400, 57600, 115200)
    }
}
