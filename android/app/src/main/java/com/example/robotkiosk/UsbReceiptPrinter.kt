package com.example.robotkiosk

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Color
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume

/**
 * （レジアプリ com.example.pos から流用）
 * USB 接続のサーマルプリンター（Posiflex PP-7600 など ESC/POS 互換機）へ
 * ラスター画像（GS v 0）でレシートを印刷する。
 */
class UsbReceiptPrinter(context: Context) {
    private val ctx = context.applicationContext
    private val usb = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
    private val lock = Mutex()

    sealed class Result {
        data object Ok : Result()
        data class Error(val message: String) : Result()
    }

    fun findPrinter(): UsbDevice? {
        val devices = usb.deviceList.values
        // まず既知のプリンター（Posiflex: VID 0x0D3A）、次にプリンタークラスの機器
        return devices.firstOrNull { it.vendorId == POSIFLEX_VID && it.productName?.contains("Printer", true) != false }
            ?: devices.firstOrNull { d ->
                (0 until d.interfaceCount).any { d.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_PRINTER }
            }
    }

    fun printerName(): String? = findPrinter()?.let { it.productName ?: "USB プリンター" }

    suspend fun print(bitmap: Bitmap): Result = send(buildJob(bitmap))

    /** 組み立て済みの ESC/POS をそのまま送る（文字で印刷するとき。カットまで含めること） */
    suspend fun send(data: ByteArray): Result = lock.withLock {
        val device = findPrinter() ?: return Result.Error("プリンターが見つかりません")
        if (!usb.hasPermission(device) && !requestPermission(device)) {
            return Result.Error("プリンターの使用が許可されませんでした")
        }
        withContext(Dispatchers.IO) {
            val (intf, ep) = findBulkOut(device) ?: return@withContext Result.Error("プリンターの出力先が見つかりません")
            val conn = usb.openDevice(device) ?: return@withContext Result.Error("プリンターに接続できません")
            try {
                if (!conn.claimInterface(intf, true)) return@withContext Result.Error("プリンターが使用中です")
                var off = 0
                while (off < data.size) {
                    val len = minOf(CHUNK, data.size - off)
                    val n = conn.bulkTransfer(ep, data, off, len, 5000)
                    if (n <= 0) return@withContext Result.Error("印刷データの送信に失敗しました")
                    off += n
                }
                conn.releaseInterface(intf)
                Result.Ok
            } catch (e: Exception) {
                Result.Error("印刷エラー: ${e.message}")
            } finally {
                conn.close()
            }
        }
    }

    /** 開発用: 生の ESC/POS を送り、返事（あれば）を読む */
    suspend fun raw(data: ByteArray, readMs: Int = 0): ByteArray = lock.withLock {
        val device = findPrinter() ?: return ByteArray(0)
        if (!usb.hasPermission(device) && !requestPermission(device)) return ByteArray(0)
        withContext(Dispatchers.IO) {
            val (intf, ep) = findBulkOut(device) ?: return@withContext ByteArray(0)
            val inEp = (0 until intf.endpointCount).map { intf.getEndpoint(it) }
                .firstOrNull { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == UsbConstants.USB_DIR_IN }
            val conn = usb.openDevice(device) ?: return@withContext ByteArray(0)
            try {
                conn.claimInterface(intf, true)
                conn.bulkTransfer(ep, data, data.size, 5000)
                val got = ByteArrayOutputStream()
                if (readMs > 0 && inEp != null) {
                    val buf = ByteArray(512)
                    val end = System.currentTimeMillis() + readMs
                    while (System.currentTimeMillis() < end) {
                        val n = conn.bulkTransfer(inEp, buf, buf.size, 200)
                        if (n > 0) got.write(buf, 0, n)
                    }
                }
                conn.releaseInterface(intf)
                got.toByteArray()
            } finally { conn.close() }
        }
    }

    private fun findBulkOut(d: UsbDevice): Pair<UsbInterface, UsbEndpoint>? {
        for (i in 0 until d.interfaceCount) {
            val intf = d.getInterface(i)
            for (e in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(e)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK && ep.direction == UsbConstants.USB_DIR_OUT) {
                    return intf to ep
                }
            }
        }
        return null
    }

    private suspend fun requestPermission(device: UsbDevice): Boolean = suspendCancellableCoroutine { cont ->
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                runCatching { ctx.unregisterReceiver(this) }
                if (cont.isActive) cont.resume(intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false))
            }
        }
        ContextCompat.registerReceiver(ctx, receiver, IntentFilter(ACTION_PERMISSION), ContextCompat.RECEIVER_NOT_EXPORTED)
        cont.invokeOnCancellation { runCatching { ctx.unregisterReceiver(receiver) } }
        val pi = PendingIntent.getBroadcast(
            ctx, 0, Intent(ACTION_PERMISSION).setPackage(ctx.packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
        )
        usb.requestPermission(device, pi)
    }

    /** ESC/POS: 初期化 → ラスター画像 → 紙送り → カット */
    private fun buildJob(src: Bitmap): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x1B, 0x40))                     // ESC @  初期化
        out.write(byteArrayOf(0x1D, 0x4C, 0x00, 0x00))         // GS L 0  左マージン 0
        out.write(byteArrayOf(0x1B, 0x61, 0x01))               // ESC a 1  中央寄せ
        val w = src.width
        val bytesPerRow = (w + 7) / 8
        val pixels = IntArray(w)
        var y0 = 0
        while (y0 < src.height) {
            val h = minOf(BAND, src.height - y0)
            out.write(byteArrayOf(0x1D, 0x76, 0x30, 0x00,       // GS v 0
                (bytesPerRow and 0xFF).toByte(), (bytesPerRow shr 8).toByte(),
                (h and 0xFF).toByte(), (h shr 8).toByte()))
            val row = ByteArray(bytesPerRow)
            for (y in y0 until y0 + h) {
                src.getPixels(pixels, 0, w, 0, y, w, 1)
                row.fill(0)
                for (x in 0 until w) {
                    val p = pixels[x]
                    val lum = (Color.red(p) * 299 + Color.green(p) * 587 + Color.blue(p) * 114) / 1000
                    if (lum < 128) row[x shr 3] = (row[x shr 3].toInt() or (0x80 shr (x and 7))).toByte()
                }
                out.write(row)
            }
            y0 += h
        }
        // GS V B 0: カット位置まで送ってパーシャルカット（前は ESC d 4 で 4 行余分に送っていた）
        out.write(byteArrayOf(0x1D, 0x56, 0x42, 0x00))
        return out.toByteArray()
    }

    companion object {
        const val POSIFLEX_VID = 0x0D3A   // 3386
        private const val ACTION_PERMISSION = "com.example.robotkiosk.USB_PERMISSION"
        private const val CHUNK = 16 * 1024
        private const val BAND = 128
    }
}
