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
        var y = 4f
        val w = WIDTH.toFloat()

        fun paint(size: Float, bold: Boolean = false, color: Int = Color.BLACK) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            textSize = size
            typeface = Typeface.create(Typeface.DEFAULT, if (bold) Typeface.BOLD else Typeface.NORMAL)
        }

        /** 幅 [max] に収まるまで文字を小さくする（[min] まで） */
        fun fit(p: Paint, text: String, max: Float, min: Float) {
            while (p.measureText(text) > max && p.textSize > min) p.textSize -= 1f
        }

        /** 幅 [max] で折り返した行に分ける */
        fun wrap(p: Paint, text: String, max: Float): List<String> {
            val lines = mutableListOf<String>()
            var rest = text
            while (rest.isNotEmpty()) {
                var n = rest.length
                while (n > 1 && p.measureText(rest, 0, n) > max) n--
                lines += rest.substring(0, n)
                rest = rest.substring(n)
            }
            return lines
        }

        /** 1 行目: 左に催し名、右に「ロボット体験 整理券」 */
        fun header(left: String, right: String) {
            val rp = paint(26f, true)
            val lp = paint(20f)
            fit(lp, left, w - PAD * 3 - rp.measureText(right), 12f)
            y += 26f
            c.drawText(left, PAD, y, lp)
            c.drawText(right, w - PAD - rp.measureText(right), y, rp)
            y += 4f
        }

        /** 横書きの 1 行（[x0]〜[x1] の中で中央。入らなければ小さくする） */
        fun center(text: String, size: Float, bold: Boolean, x0: Float, x1: Float, min: Float = 12f) {
            val p = paint(size, bold)
            fit(p, text, x1 - x0, min)
            // 数字など大きい文字は、上の空きを詰める（字の高さはおよそ 0.75 倍）
            y += p.textSize * if (size >= 60f) 0.78f else 1f
            c.drawText(text, x0 + (x1 - x0 - p.measureText(text)) / 2, y, p)
            y += p.textSize * if (size >= 60f) 0.12f else 0.3f
        }

        /** 見出し付きの行。値は [x1] までで折り返す */
        fun row(label: String, value: String, size: Float, bold: Boolean = false,
                x0: Float = PAD, x1: Float = w - PAD, labelW: Float = 70f) {
            val lp = paint(size * 0.85f)
            val vp = paint(size, bold)
            val x = x0 + labelW
            val max = x1 - x
            fit(vp, value, max, size * 0.85f)
            y += size
            c.drawText(label, x0, y, lp)
            wrap(vp, value, max).forEachIndexed { i, line ->
                if (i > 0) y += vp.textSize * 1.12f
                c.drawText(line, x, y, vp)
            }
            y += size * 0.3f
        }

        fun left(text: String, size: Float) {
            val p = paint(size)
            for (line in wrap(p, text, w - PAD * 2)) {
                y += size
                c.drawText(line, PAD, y, p)
                y += size * 0.2f
            }
        }

        /** 黒地に白文字の帯（[x0]〜[x1]） */
        fun band(text: String, size: Float, x0: Float, x1: Float) {
            val p = paint(size, true, Color.WHITE)
            fit(p, text, x1 - x0 - 12f, 14f)
            val top = y + 4
            val h = p.textSize + 16
            c.drawRect(x0, top, x1, top + h, Paint().apply { color = Color.BLACK })
            c.drawText(text, x0 + (x1 - x0 - p.measureText(text)) / 2, top + h - 11 - (size - p.textSize) * 0.1f, p)
            y = top + h + 4
        }

        fun rule() {
            y += 6
            val p = Paint().apply {
                color = Color.BLACK; strokeWidth = 2f
                pathEffect = DashPathEffect(floatArrayOf(8f, 6f), 0f)
            }
            c.drawLine(PAD, y, w - PAD, y, p)
            y += 4
        }

        /**
         * QR を印字ドットにそろえて描く（整理券 QR 仕様（BHT 読み取り側）に合わせる）。
         * 誤り訂正 M・1 セル = [dot] ドット・四方に 4 セルの余白。
         * 縮小（576→480）をかけるとセルの幅がそろわないので、ここだけは印字ドットの座標で描く。
         * 右寄せにして、余白を含めた QR の左端を返す（576 の座標）。y は QR の下の余白の終わりまで進める。
         */
        fun qrRight(text: String, dot: Int = QR_DOT): Float {
            // 文字コードの指定（ECI）は入れない（URL は ASCII のみ。BHT はバイトモードで読む）
            val hints = mapOf(EncodeHintType.MARGIN to 0,
                EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M)
            val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, hints)
            val quiet = QR_QUIET_CELLS * dot
            val sizePx = m.width * dot
            val x0 = PRINT_WIDTH - quiet - sizePx // 余白の右端 = 印字幅の右端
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
            return (x0 - quiet) / scale
        }

        fun finish(): Bitmap =
            Bitmap.createBitmap(bmp, 0, 0, bmp.width, ((y + 20) * scale).toInt().coerceAtMost(bmp.height))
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
        val url = info.optString("statusUrl")

        // 紙を節約するため、番号・ブース・体験・人数（左）と QR（右）を横に並べる
        return Pen().run {
            header(info.optString("eventName"), "ロボット体験 整理券")
            rule()
            val top = y
            var colRight = w - PAD
            var qrBottom = top
            if (url.isNotEmpty()) {
                val qrLeft = qrRight(url)
                // QR の下に説明（QR の余白の外）
                val cp = paint(18f, true)
                val cx0 = qrLeft + 8f
                val cx1 = w - PAD
                y += 2f // QR の下の余白にかからないように
                for (line in wrap(cp, "呼出状況はこのQRからスマホでも確認できます", cx1 - cx0)) {
                    y += 18f
                    c.drawText(line, cx0 + (cx1 - cx0 - cp.measureText(line)) / 2, y, cp)
                    y += 4f
                }
                qrBottom = y
                colRight = qrLeft - 6f
                y = top
            }
            y += 6f
            center("整理券番号", 20f, false, PAD, colRight)
            center(t.getString("no"), 100f, true, PAD, colRight, 40f)
            band("ブース ${t.getString("booth")}  ${slot?.let { "$it〜" } ?: "順番待ち"}", 30f, PAD, colRight)
            row("体験", "${booth.optString("name")}（約${booth.optInt("minutes")}分）", 22f, x1 = colRight, labelW = 50f)
            row("人数", peopleText, 22f, x1 = colRight, labelW = 50f)
            y = maxOf(y, qrBottom)
            rule()
            row("集合", gather?.let { "$it までにブース前へ" } ?: "番号が表示されたらブース前へ", 24f, true)
            row("発券", "$issued  $source", 20f)
            val notes = info.optJSONArray("notes")
            if (notes != null && notes.length() > 0) {
                y += 2f
                for (i in 0 until notes.length()) left("・" + notes.getString(i), 18f)
            }
            finish()
        }
    }

    // ------------------------------------------------------------ 見やすい版（標準）
    /**
     * 印字できる幅（ドット）。PP-7600 は 540 ドットあたりから先を印字しないので、少し内側にする。
     * 縮小せず、プリンターのドットそのままで描く（文字がにじまない）。
     */
    const val CLEAR_WIDTH = 528

    /**
     * スタッフ端末の整理券（B-001）と同じ見やすさの整理券。
     * 左に大きい番号・ブースと時間・体験名・人数、右に QR。下に集合の案内、日時と発券場所、注意書き。
     */
    fun renderClear(json: String): Bitmap {
        val info = JSONObject(json)
        val t = info.getJSONObject("ticket")
        val booth = info.getJSONObject("booth")
        val slot = t.optString("slot").takeIf { it.isNotEmpty() && it != "null" }
        val gather = t.optString("gatherAt").takeIf { it.isNotEmpty() && it != "null" }
        val boothId = t.getString("booth")
        val issued = SimpleDateFormat("MM/dd HH:mm", Locale.JAPAN).format(Date(t.getLong("issuedAt")))
        val source = when (t.optString("source")) { "kiosk" -> "発券機"; "web" -> "スマホ予約"; else -> "スタッフ" }
        val url = info.optString("statusUrl")
        val W = CLEAR_WIDTH
        val pad = 8f
        val bmp = Bitmap.createBitmap(W, 1600, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp).apply { drawColor(Color.WHITE) }
        val sans = Typeface.create("sans-serif", Typeface.NORMAL)
        val sansBold = Typeface.create("sans-serif", Typeface.BOLD)
        fun paint(size: Float, bold: Boolean = false) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK; textSize = size; typeface = if (bold) sansBold else sans
        }
        fun fit(p: Paint, text: String, max: Float, min: Float) { while (p.measureText(text) > max && p.textSize > min) p.textSize -= 1f }
        fun wrap(p: Paint, text: String, max: Float): List<String> {
            val lines = mutableListOf<String>(); var rest = text
            while (rest.isNotEmpty()) {
                var n = rest.length
                while (n > 1 && p.measureText(rest, 0, n) > max) n--
                lines += rest.substring(0, n); rest = rest.substring(n)
            }
            return lines
        }
        /** 文字を置く（top = 文字の上端）。次の上端を返す */
        fun text(s: String, x: Float, top: Float, p: Paint, lineGap: Float = 0.3f): Float {
            val fm = p.fontMetrics
            c.drawText(s, x, top - fm.ascent * 0.92f, p) // ascent には上の余白が入るので少し詰める
            return top + p.textSize * (1f + lineGap)
        }

        // 1 行目: 「<催し名> 整理券」
        val ev = info.optString("eventName").ifEmpty { "ロボット体験" }
        var y = text("$ev 整理券", pad, 16f, paint(24f).also { fit(it, "$ev 整理券", W - pad * 2, 14f) }, 0.9f)
        val top = y

        // 右: QR（1 セル 6 ドット・誤り訂正 M・四方に 4 セルの余白）と「呼出状況はこちら」
        var colRight = W - pad
        var rightBottom = top
        if (url.isNotEmpty()) {
            val hints = mapOf(EncodeHintType.MARGIN to 0, EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M)
            val m = QRCodeWriter().encode(url, BarcodeFormat.QR_CODE, 0, 0, hints)
            val quiet = QR_QUIET_CELLS * QR_DOT
            val size = m.width * QR_DOT
            val x0 = W - quiet - size
            val y0 = top.toInt() + quiet - 8 // 上の余白の一部は 1 行目の下の空きと重ねる（文字はかからない）
            val qp = Paint().apply { color = Color.BLACK; isAntiAlias = false }
            for (yy in 0 until m.height) for (xx in 0 until m.width) if (m.get(xx, yy)) {
                c.drawRect((x0 + xx * QR_DOT).toFloat(), (y0 + yy * QR_DOT).toFloat(),
                    (x0 + (xx + 1) * QR_DOT).toFloat(), (y0 + (yy + 1) * QR_DOT).toFloat(), qp)
            }
            val cap = "呼出状況はこちら"
            val cp = paint(24f)
            rightBottom = text(cap, x0 + (size - cp.measureText(cap)) / 2, (y0 + size + quiet).toFloat(), cp, 0.2f)
            colRight = (x0 - quiet - 12).toFloat()
        }

        // 左: 番号・ブースと時間・体験名・人数
        val colW = colRight - pad
        val no = t.getString("no")
        val np = paint(110f, true).also { fit(it, no, colW, 48f) }
        y = text(no, pad, y + 4f, np, 0.2f)
        val bandText = "ブース $boothId　${slot?.let { "$it〜" } ?: "順番待ち"}"
        y = text(bandText, pad, y, paint(36f, true).also { fit(it, bandText, colW, 20f) }, 0.45f)
        val nameP = paint(28f)
        val name = "${booth.optString("name")}（約${booth.optInt("minutes")}分）"
        for (l in wrap(nameP, name, colW)) y = text(l, pad, y, nameP, 0.3f)
        y = text("${t.getInt("people")}人", pad, y, paint(28f), 0.3f)
        y = maxOf(y, rightBottom) + 28f

        // 下（全幅）: 集合の案内（太字）、日時と発券場所、注意書き
        val come = if (slot != null && gather != null) "$gather までにブース $boothId の前へお越しください" else "番号が呼ばれたらブースへお越しください"
        val cp = paint(30f, true).also { fit(it, come, W - pad * 2, 22f) }
        for (l in wrap(cp, come, W - pad * 2)) y = text(l, pad, y, cp, 0.35f)
        y = text("$issued　$source", pad, y + 10f, paint(24f), 0.6f)
        val notes = info.optJSONArray("notes")
        if (notes != null && notes.length() > 0) {
            val np2 = paint(21f)
            for (i in 0 until notes.length()) for (l in wrap(np2, "※" + notes.getString(i), W - pad * 2)) y = text(l, pad, y, np2, 0.3f)
        }
        return Bitmap.createBitmap(bmp, 0, 0, W, (y + 12f).toInt().coerceAtMost(bmp.height))
    }
}
