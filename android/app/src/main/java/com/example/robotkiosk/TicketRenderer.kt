package com.example.robotkiosk

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Typeface
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.ceil

/**
 * 整理券（80mm）をモノクロ画像として描画する。
 * 描き方はレジアプリの ReceiptRenderer と同じ（576 の座標系で描き、印字幅 480 ドットに縮小）。
 * 入力はサーバーの GET /api/tickets/:id の JSON に statusUrl を足したもの。
 */
object TicketRenderer {
    const val WIDTH = 576
    /** PP-7600 で 576 ドットだと右端が欠けたため（レジアプリでの実測）、480 ドットに縮小して出力する */
    const val PRINT_WIDTH = 480
    private const val PAD = 12f
    /**
     * QR の 1 セルのドット数。203 dpi で 6 ドット ≒ 0.75 mm（QR 全体で約 25 mm 角）。
     * 見やすさのため大きめにしている（BHT 仕様のおすすめは 0.375〜0.5 mm = 3〜4 ドット。読み取り距離は少し遠めになる）
     */
    private const val QR_DOT = 6
    /** QR の四方の余白（セル数）。文字や罫線をこの内側に入れない */
    private const val QR_QUIET_CELLS = 4

    private class Pen {
        val scale = PRINT_WIDTH.toFloat() / WIDTH
        val bmp: Bitmap = Bitmap.createBitmap(PRINT_WIDTH, 2400, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp).apply { drawColor(Color.WHITE); scale(scale, scale) }
        var y = 12f
        val w = WIDTH.toFloat()

        fun paint(size: Float, bold: Boolean = false, color: Int = Color.BLACK) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            textSize = size
            typeface = Typeface.create(Typeface.DEFAULT, if (bold) Typeface.BOLD else Typeface.NORMAL)
        }

        fun center(text: String, size: Float = 26f, bold: Boolean = false) {
            val p = paint(size, bold)
            // 幅に収まらないときは文字を小さくする
            while (p.measureText(text) > w - PAD * 2 && p.textSize > 12f) p.textSize -= 1f
            y += p.textSize
            c.drawText(text, (w - p.measureText(text)) / 2, y, p)
            y += p.textSize * 0.35f
        }

        fun row(label: String, value: String, size: Float = 26f, bold: Boolean = false) {
            val lp = paint(size)
            val vp = paint(size, bold)
            val x = PAD + 110f
            val max = w - x - PAD
            // 少しはみ出すだけなら文字を小さくする。それでも入らない長さ（長い体験名など）は 2 行以上に折り返す
            while (vp.measureText(value) > max && vp.textSize > size * 0.85f) vp.textSize -= 1f
            val lines = mutableListOf<String>()
            var rest = value
            while (rest.isNotEmpty()) {
                var n = rest.length
                while (n > 1 && vp.measureText(rest, 0, n) > max) n--
                lines += rest.substring(0, n)
                rest = rest.substring(n)
            }
            y += size
            c.drawText(label, PAD, y, lp)
            lines.forEachIndexed { i, line ->
                if (i > 0) y += vp.textSize * 1.15f
                c.drawText(line, x, y, vp)
            }
            y += size * 0.4f
        }

        fun left(text: String, size: Float = 22f) {
            val p = paint(size)
            // 長い行は折り返す
            var rest = text
            while (rest.isNotEmpty()) {
                var n = rest.length
                while (n > 1 && p.measureText(rest, 0, n) > w - PAD * 2) n--
                y += size
                c.drawText(rest.substring(0, n), PAD, y, p)
                y += size * 0.3f
                rest = rest.substring(n)
            }
        }

        fun band(text: String, size: Float) {
            val top = y + 6
            val h = size + 20
            c.drawRect(PAD, top, w - PAD, top + h, Paint().apply { color = Color.BLACK })
            val p = paint(size, true, Color.WHITE)
            c.drawText(text, (w - p.measureText(text)) / 2, top + h - 14, p)
            y = top + h + 10
        }

        fun rule() {
            y += 10
            val p = Paint().apply {
                color = Color.BLACK; strokeWidth = 2f
                pathEffect = DashPathEffect(floatArrayOf(8f, 6f), 0f)
            }
            c.drawLine(PAD, y, w - PAD, y, p)
            y += 10
        }

        /**
         * QR を印字ドットにそろえて描く（整理券 QR 仕様（BHT 読み取り側）に合わせる）。
         * 誤り訂正 M・1 セル = [dot] ドット（203 dpi で 4 ドット ≒ 0.5 mm）・四方に 4 セルの余白。
         * 縮小（576→480）をかけるとセルの幅がそろわないので、ここだけは印字ドットの座標で描く。
         */
        fun qr(text: String, dot: Int = QR_DOT) {
            // 文字コードの指定（ECI）は入れない（URL は ASCII のみ。BHT はバイトモードで読む）
            val hints = mapOf(EncodeHintType.MARGIN to 0,
                EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M)
            val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, hints)
            val quiet = QR_QUIET_CELLS * dot
            val sizePx = m.width * dot
            val x0 = (PRINT_WIDTH - sizePx) / 2
            val y0 = ceil(y * scale).toInt() + quiet
            val p = Paint().apply { color = Color.BLACK; isAntiAlias = false }
            c.save()
            c.setMatrix(null) // 縮小なし（印字ドットの座標）
            for (yy in 0 until m.height) for (xx in 0 until m.width) {
                if (m.get(xx, yy)) {
                    val l = (x0 + xx * dot).toFloat()
                    val t = (y0 + yy * dot).toFloat()
                    c.drawRect(l, t, l + dot, t + dot, p)
                }
            }
            c.restore()
            y = (y0 + sizePx + quiet) / scale
        }

        fun gap(px: Float) { y += px }

        fun finish(): Bitmap =
            Bitmap.createBitmap(bmp, 0, 0, bmp.width, ((y + 24) * scale).toInt().coerceAtMost(bmp.height))
    }

    fun render(json: String): Bitmap {
        val info = JSONObject(json)
        val t = info.getJSONObject("ticket")
        val booth = info.getJSONObject("booth")
        val slot = t.optString("slot").takeIf { it.isNotEmpty() && it != "null" }
        val gather = t.optString("gatherAt").takeIf { it.isNotEmpty() && it != "null" }
        val people = t.getInt("people")
        val peopleText = "${people}人" // 大人・子どもには分けず総数だけ
        val issued = SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.JAPAN).format(Date(t.getLong("issuedAt")))
        val source = when (t.optString("source")) { "kiosk" -> "発券機"; "web" -> "Web予約"; else -> "スタッフ" }

        return Pen().run {
            center(info.optString("eventName"), 24f)
            center("ロボット体験 整理券", 34f, true)
            rule()
            center("整理券番号", 22f)
            gap(4f)
            center(t.getString("no"), 120f, true)
            band("ブース ${t.getString("booth")}  ${slot?.let { "$it〜" } ?: "順番待ち"}", 40f)
            gap(4f)
            row("体験", "${booth.optString("name")}（約${booth.optInt("minutes")}分）")
            row("人数", peopleText)
            row("集合", gather?.let { "$it までにブース前へ" } ?: "番号が表示されたらブース前へ", 26f, true)
            row("発券", "$issued  $source")
            rule()
            val url = info.optString("statusUrl")
            if (url.isNotEmpty()) {
                qr(url)
                center("呼出状況はこのQRからスマホでも確認できます", 22f, true)
                rule()
            }
            val notes = info.optJSONArray("notes")
            if (notes != null) for (i in 0 until notes.length()) left("・" + notes.getString(i), 20f)
            finish()
        }
    }
}
