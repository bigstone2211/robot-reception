package com.example.robotkiosk

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 整理券を、プリンター内蔵の文字（漢字モード・Shift_JIS）と内蔵 QR で印刷するデータ（ESC/POS）を作る。
 * 画像で送るより文字がくっきりし、行間を詰められるので紙も短くなる。
 * PP-7600 は GS I 69 で「JAPANESE KANJI」を返す（漢字対応）。
 *
 * 1 行は 576 ドット = 半角 48 文字 = 全角 24 文字（12×24 / 24×24 ドット）。
 */
object TicketText {
    private val SJIS: Charset = Charset.forName("MS932")
    /** 1 行の桁数（印字できる 540 ドット ÷ 12） */
    private const val COLS = 45

    /** QR の 1 セルのドット数（画像のときと同じ 6 ドット ≒ 0.75 mm） */
    private const val QR_DOT = 6
    /** QR の上下の余白（4 セル分のドット数） */
    private const val QR_QUIET = 4 * QR_DOT

    private class Job {
        val out = ByteArrayOutputStream()
        fun b(vararg v: Int) { v.forEach { out.write(it) } }
        fun text(s: String) { out.write(s.toByteArray(SJIS)) }
        fun lf() = b(0x0A)
        fun align(n: Int) = b(0x1B, 0x61, n)               // ESC a: 0 左 / 1 中央
        fun bold(on: Boolean) = b(0x1B, 0x45, if (on) 1 else 0)  // ESC E
        fun reverse(on: Boolean) = b(0x1D, 0x42, if (on) 1 else 0) // GS B（白黒反転）
        /** GS ! 文字の倍率（横 w 倍 × 縦 h 倍、1〜8）。漢字にも効く */
        fun size(w: Int, h: Int) = b(0x1D, 0x21, ((w - 1) shl 4) or (h - 1))
        fun spacing(dots: Int) = b(0x1B, 0x33, dots)         // ESC 3 行送りの量
        fun feed(dots: Int) = b(0x1B, 0x4A, dots)            // ESC J 紙送り（ドット）

        fun line(s: String) { text(s); lf() }

        fun rule() { align(0); line("-".repeat(COLS)) }

        /** 見出し付きの行（見出し 3 全角 = 6 桁。折り返した行は値の位置にそろえる） */
        fun row(label: String, value: String, strong: Boolean = false) {
            align(0)
            val indent = 8
            val head = label + " ".repeat(indent - width(label))
            val lines = wrap(value, COLS - indent)
            lines.forEachIndexed { i, l ->
                text(if (i == 0) head else " ".repeat(indent))
                if (strong) bold(true)
                text(l)
                if (strong) bold(false)
                lf()
            }
        }

        /** 内蔵 QR（モデル 2・誤り訂正 M・1 セル [QR_DOT] ドット） */
        fun qr(data: String, page: Boolean = false) {
            val d = data.toByteArray(Charsets.US_ASCII)
            if (!page) align(1)
            b(0x1D, 0x28, 0x6B, 4, 0, 0x31, 0x41, 0x32, 0)       // モデル 2
            b(0x1D, 0x28, 0x6B, 3, 0, 0x31, 0x43, QR_DOT)        // セルの大きさ
            b(0x1D, 0x28, 0x6B, 3, 0, 0x31, 0x45, 0x31)          // 誤り訂正 M
            val n = d.size + 3
            b(0x1D, 0x28, 0x6B, n and 0xFF, n shr 8, 0x31, 0x50, 0x30) // データを入れる
            out.write(d)
            b(0x1D, 0x28, 0x6B, 3, 0, 0x31, 0x51, 0x30)          // 印刷
        }
    }

    /** 表示幅（半角 = 1、全角 = 2） */
    private fun width(s: String): Int = s.sumOf { if (it.toString().toByteArray(SJIS).size >= 2) 2 else 1 }

    private fun wrap(s: String, cols: Int): List<String> {
        val lines = mutableListOf<String>()
        val cur = StringBuilder()
        var w = 0
        for (ch in s) {
            val cw = width(ch.toString())
            if (w + cw > cols && cur.isNotEmpty()) { lines += cur.toString(); cur.setLength(0); w = 0 }
            cur.append(ch); w += cw
        }
        if (cur.isNotEmpty()) lines += cur.toString()
        return lines.ifEmpty { listOf("") }
    }

    fun build(json: String): ByteArray {
        val info = JSONObject(json)
        val t = info.getJSONObject("ticket")
        val booth = info.getJSONObject("booth")
        val slot = t.optString("slot").takeIf { it.isNotEmpty() && it != "null" }
        val gather = t.optString("gatherAt").takeIf { it.isNotEmpty() && it != "null" }
        val issued = SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.JAPAN).format(Date(t.getLong("issuedAt")))
        val source = when (t.optString("source")) { "kiosk" -> "発券機"; "web" -> "Web予約"; else -> "スタッフ" }
        val url = info.optString("statusUrl")

        return Job().run {
            b(0x1B, 0x40)                 // ESC @ 初期化
            b(0x1C, 0x26)                 // FS & 漢字モード
            b(0x1C, 0x43, 1)              // FS C 1 Shift_JIS
            spacing(30)                   // 行送り（24 ドットの文字 + 6）

            align(1)
            val ev = info.optString("eventName")
            if (ev.isNotEmpty()) line(ev)
            size(2, 2); bold(true); line("ロボット体験 整理券"); bold(false); size(1, 1)
            rule()
            align(1)
            line("整理券番号")
            spacing(0)                    // 大きい文字は行送りを文字の高さだけにする
            size(4, 4); bold(true); line(t.getString("no")); bold(false); size(1, 1)
            feed(10)
            size(2, 2); bold(true); reverse(true)
            line(" ブース ${t.getString("booth")}  ${slot?.let { "$it〜" } ?: "順番待ち"} ")
            reverse(false); bold(false); size(1, 1)
            spacing(30)
            feed(6)
            row("体験", "${booth.optString("name")}（約${booth.optInt("minutes")}分）")
            row("人数", "${t.getInt("people")}人")
            row("集合", gather?.let { "$it までにブース前へ" } ?: "番号が表示されたらブース前へ", strong = true)
            row("発券", "$issued  $source")
            if (url.isNotEmpty()) {
                rule()
                feed(QR_QUIET - 6)        // QR の上の余白（罫線の行の下の空き 6 ドットと合わせて 4 セル）
                qr(url)
                feed(QR_QUIET)            // QR の下の余白
                align(1); bold(true); line("呼出状況はこのQRからスマホでも確認できます"); bold(false)
            }
            val notes = info.optJSONArray("notes")
            if (notes != null && notes.length() > 0) {
                rule()
                align(0)
                for (i in 0 until notes.length()) wrap("・" + notes.getString(i), COLS).forEach { line(it) }
            }
            b(0x1D, 0x56, 0x42, 0)        // GS V B 0 カット位置まで送ってパーシャルカット（余分な紙送りはしない）
            out.toByteArray()
        }
    }

    /**
     * 実際に文字を印字できる幅（ドット）。PP-7600 はページモードで 540 ドットあたりから先を次の行へ折り返したため
     * （テスト印刷で確認）、全部この幅の中に収め、プリンターの自動折り返しには頼らない。
     */
    private const val PAGE_W = 540

    /** 1 つの文字列の置き場所（ドット）。印刷と、PC で確かめる下書き画像の両方に使う */
    class Item(val x: Int, val base: Int, val text: String, val mag: Int = 1, val magH: Int = mag,
               val bold: Boolean = false, val reverse: Boolean = false, val qr: String? = null, val qrSize: Int = 0) {
        val w get() = if (qr != null) qrSize else width(text) * 12 * mag
        val h get() = if (qr != null) qrSize else 24 * magH
    }

    class Page(val width: Int, val height: Int, val items: List<Item>)

    /**
     * ページモード（ESC L）で、番号・ブース・体験・人数（左）と QR（右）を横に並べる版。紙がいちばん短くなる。
     * 位置はドット単位。文字と QR は「下端 = 指定した縦位置（base）」で置かれる。
     */
    fun layoutPage(json: String): Page {
        val info = JSONObject(json)
        val t = info.getJSONObject("ticket")
        val booth = info.getJSONObject("booth")
        val slot = t.optString("slot").takeIf { it.isNotEmpty() && it != "null" }
        val gather = t.optString("gatherAt").takeIf { it.isNotEmpty() && it != "null" }
        val issued = SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.JAPAN).format(Date(t.getLong("issuedAt")))
        val source = when (t.optString("source")) { "kiosk" -> "発券機"; "web" -> "Web予約"; else -> "スタッフ" }
        val url = info.optString("statusUrl")
        val notes = info.optJSONArray("notes")
        val W = PAGE_W
        val items = mutableListOf<Item>()
        val gap = 16                                   // 左の欄と QR の余白の間
        val lineH = 28

        // 1 行目（全幅）: 催し名（左）と「ロボット体験 整理券」（右）。入らなければ 2 行に分ける
        val title = "ロボット体験 整理券"
        val ev = info.optString("eventName")
        var y = 24
        val tw = width(title) * 12
        if (width(ev) * 12 + 24 + tw <= W) {
            items += Item(0, y, ev)
            items += Item(W - 12 - tw, y, title, bold = true) // 右端ぎりぎりは避ける
        } else {
            for (l in wrap(ev, W / 12)) { items += Item(0, y, l); y += lineH }
            items += Item(0, y, title, bold = true)
        }
        val top = y + 8

        // 右: QR（右側の余白は紙の白い部分で足りるので、印字幅の右端から 2 セル内側に置く）
        var colRight = W
        var rightBottom = top
        if (url.isNotEmpty()) {
            val size = qrCells(url) * QR_DOT
            val qx = W - 2 * QR_DOT - size
            val qBottom = top + QR_QUIET + size
            items += Item(qx, qBottom, "", qr = url, qrSize = size)
            colRight = qx - QR_QUIET - gap
            rightBottom = qBottom + QR_QUIET
        }

        // 左: 整理券番号・番号・ブース帯・体験・人数（すべて colRight の内側）
        y = top + 24
        items += Item(0, y, "整理券番号")
        val no = t.getString("no")
        val mag = (colRight / (width(no) * 12)).coerceIn(1, 4)
        y += 8 + 24 * mag - 2 * mag                    // 数字の下の空きを少し詰める
        items += Item(((colRight - width(no) * 12 * mag) / 2).coerceAtLeast(0), y, no, mag = mag, bold = true)
        var band = " ブース ${t.getString("booth")}  ${slot?.let { "$it〜" } ?: "順番待ち"} "
        while (width(band) * 12 > colRight && band.length > 1) band = band.dropLast(1)
        y += 8 + 48
        items += Item(0, y, band, mag = 1, magH = 2, bold = true, reverse = true)
        val labelW = 60
        val valCols = (colRight - labelW) / 12
        y += 4
        for ((label, value) in listOf("体験" to "${booth.optString("name")}（約${booth.optInt("minutes")}分）", "人数" to "${t.getInt("people")}人")) {
            wrap(value, valCols).forEachIndexed { i, l ->
                y += lineH
                if (i == 0) items += Item(0, y, label)
                items += Item(labelW, y, l)
            }
        }
        y = maxOf(y + 6, rightBottom)

        // 下（全幅）: QR の説明・集合・発券・注意書き
        if (url.isNotEmpty()) for (l in wrap("呼出状況はこのQRからスマホでも確認できます", W / 12)) {
            y += lineH
            items += Item((W - width(l) * 12) / 2, y, l, bold = true)
        }
        y += 6
        val rows = listOf(
            Triple("集合", gather?.let { "$it までにブース前へ" } ?: "番号が表示されたらブース前へ", true),
            Triple("発券", "$issued  $source", false))
        for ((label, value, strong) in rows) wrap(value, (W - labelW) / 12).forEachIndexed { i, l ->
            y += lineH
            if (i == 0) items += Item(0, y, label)
            items += Item(labelW, y, l, bold = strong)
        }
        if (notes != null) for (i in 0 until notes.length()) for (l in wrap("・" + notes.getString(i), W / 12)) {
            y += lineH
            items += Item(0, y, l)
        }
        return Page(W, y + 6, items)
    }

    fun buildPage(json: String): ByteArray {
        val page = layoutPage(json)
        return Job().run {
            b(0x1B, 0x40)                 // ESC @ 初期化
            b(0x1C, 0x26)                 // FS & 漢字モード
            b(0x1C, 0x43, 1)              // FS C 1 Shift_JIS
            b(0x1D, 0x50, 203, 203)       // GS P 動きの単位を 1/203 インチ（= 1 ドット）に
            b(0x1B, 0x4C)                 // ESC L ページモード
            b(0x1B, 0x54, 0)              // ESC T 左上から
            val pw = 576
            b(0x1B, 0x57, 0, 0, 0, 0, pw and 0xFF, pw shr 8, page.height and 0xFF, page.height shr 8) // ESC W 印字範囲
            for (it in page.items) {
                b(0x1B, 0x24, it.x and 0xFF, it.x shr 8)          // ESC $ 横位置
                b(0x1D, 0x24, it.base and 0xFF, it.base shr 8)    // GS $ 縦位置
                if (it.qr != null) { qr(it.qr, page = true); continue }
                size(it.mag, it.magH); bold(it.bold); reverse(it.reverse)
                text(it.text)
                reverse(false); bold(false); size(1, 1)
            }
            b(0x0C)                       // FF 印刷して標準モードへ
            b(0x1D, 0x56, 0x42, 0)        // GS V B 0 カット位置まで送ってパーシャルカット
            out.toByteArray()
        }
    }

    /** 開発用: [layoutPage] の置き場所を画像にする（PC で重なりがないか確かめる）。赤線 = 印字できる幅の右端 */
    fun previewPage(json: String): android.graphics.Bitmap {
        val page = layoutPage(json)
        val bmp = android.graphics.Bitmap.createBitmap(576, page.height, android.graphics.Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(bmp).apply { drawColor(android.graphics.Color.WHITE) }
        val box = android.graphics.Paint().apply { style = android.graphics.Paint.Style.STROKE; color = android.graphics.Color.rgb(0, 120, 255) }
        for (it in page.items) {
            val l = it.x.toFloat(); val tp = (it.base - it.h).toFloat()
            if (it.qr != null) {
                val q = android.graphics.Paint().apply { color = android.graphics.Color.rgb(255, 200, 200) }
                c.drawRect(l - QR_QUIET, tp - QR_QUIET, l + it.w + QR_QUIET, it.base + QR_QUIET.toFloat(), q)
                c.drawRect(l, tp, l + it.w, it.base.toFloat(), android.graphics.Paint().apply { color = android.graphics.Color.DKGRAY })
                continue
            }
            if (it.reverse) c.drawRect(l, tp, l + it.w, it.base.toFloat(), android.graphics.Paint().apply { color = android.graphics.Color.BLACK })
            val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                textSize = 24f * it.magH; textScaleX = it.mag.toFloat() / it.magH
                color = if (it.reverse) android.graphics.Color.WHITE else android.graphics.Color.BLACK
                isFakeBoldText = it.bold
            }
            c.drawText(it.text, l, it.base - 3f * it.magH, p)
            c.drawRect(l, tp, l + it.w, it.base.toFloat(), box)
        }
        c.drawLine(page.width.toFloat(), 0f, page.width.toFloat(), page.height.toFloat(), android.graphics.Paint().apply { color = android.graphics.Color.RED; strokeWidth = 2f })
        return bmp
    }

    /** QR のセル数（誤り訂正 M。プリンターと同じ方式で型番を選ぶ想定） */
    private fun qrCells(url: String): Int {
        val hints = mapOf(com.google.zxing.EncodeHintType.ERROR_CORRECTION to com.google.zxing.qrcode.decoder.ErrorCorrectionLevel.M,
            com.google.zxing.EncodeHintType.MARGIN to 0)
        return com.google.zxing.qrcode.QRCodeWriter().encode(url, com.google.zxing.BarcodeFormat.QR_CODE, 0, 0, hints).width
    }
}
