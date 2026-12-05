package com.example.robotkiosk

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.http.SslError
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * セルフ発券機（Posiflex 縦型）用のアプリ。
 * アプリに同梱した kiosk.html を全画面で表示し、受付 API（Cloudflare Workers）と直接やりとりする。
 * 整理券の印刷は USB プリンタ（PP-7600）で行う。
 * スマホ予約の QR は、シリアル通信（USB シリアル）の QR リーダーで読み、画面の window.onSerialScan に渡す。
 *
 * 画面の左上を 3 秒以内に 5 回タップすると設定（API の URL・発券機トークン・テスト印刷）が開く。
 */
class MainActivity : Activity() {
    private val scope = MainScope()
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var web: WebView
    private lateinit var printer: UsbReceiptPrinter
    private lateinit var scanner: SerialQrReader
    private lateinit var errorView: TextView
    private val prefs by lazy { getSharedPreferences("kiosk", Context.MODE_PRIVATE) }

    private var apiUrl: String
        get() = prefs.getString("apiUrl", DEFAULT_API) ?: DEFAULT_API
        set(v) { prefs.edit().putString("apiUrl", v.trim().trimEnd('/').ifEmpty { DEFAULT_API }).apply() }

    /** KIOSK_TOKEN（端末の中だけに保存する） */
    private var token: String
        get() = prefs.getString("token", "") ?: ""
        set(v) { prefs.edit().putString("token", v.trim()).apply() }

    /** スマホ予約サイトの URL（空なら最初の画面に QR を出さない） */
    private var reserveUrl: String
        get() = prefs.getString("reserveUrl", "") ?: ""
        set(v) { prefs.edit().putString("reserveUrl", v.trim()).apply() }

    /** QR リーダーのボーレート（USB-COM / CDC-ACM のリーダーでは実際には使われないことが多い） */
    /** 整理券の印刷方式（"clear" = 見やすい画像（標準）/ "page" = 内蔵の文字で横並び / "line" = 内蔵の文字を 1 列 / "image" = 前の画像） */
    private var printMode: String
        get() = prefs.getString("printStyle", "clear") ?: "clear"
        set(v) { prefs.edit().putString("printStyle", v).apply() }

    private var baud: Int
        get() = prefs.getInt("baud", 9600)
        set(v) { prefs.edit().putInt("baud", v).apply() }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        hideSystemBars()
        printer = UsbReceiptPrinter(this)
        scanner = SerialQrReader(this, { baud }, { code -> deliverScan(code) })

        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.allowFileAccess = true
            settings.setSupportZoom(false)
            settings.builtInZoomControls = false
            isHapticFeedbackEnabled = false
            setOnLongClickListener { true } // 長押しメニューを出さない
            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun onReceivedError(view: WebView, req: WebResourceRequest, err: WebResourceError) {
                    if (req.isForMainFrame) showError("画面を読み込めませんでした\n（${err.description}）\n自動でやり直します")
                }
                override fun onReceivedSslError(view: WebView, h: SslErrorHandler, e: SslError) {
                    h.cancel()
                    showError("サーバーの証明書が正しくありません")
                }
                override fun onPageFinished(view: WebView, url: String) {
                    if (!errorShown) errorView.visibility = View.GONE
                }
            }
            addJavascriptInterface(Bridge(), "KioskPrinter")
        }

        errorView = TextView(this).apply {
            setBackgroundColor(Color.rgb(0x1d, 0x2b, 0x55))
            setTextColor(Color.WHITE)
            textSize = 24f
            gravity = Gravity.CENTER
            setPadding(48, 48, 48, 48)
            visibility = View.GONE
        }

        // 左上の隠しボタン（5 回タップで設定）
        val secret = View(this).apply {
            var taps = 0
            var first = 0L
            setOnClickListener {
                val now = System.currentTimeMillis()
                if (now - first > 3000) { first = now; taps = 0 }
                if (++taps >= 5) { taps = 0; openSettings() }
            }
        }

        setContentView(FrameLayout(this).apply {
            addView(web, FrameLayout.LayoutParams(-1, -1))
            addView(errorView, FrameLayout.LayoutParams(-1, -1))
            addView(secret, FrameLayout.LayoutParams(140, 140, Gravity.TOP or Gravity.START))
        })
        loadKiosk()
        scanner.start()
    }

    // ---------------------------------------------------------------- 端末管理（jp.nestbits.kiosk）の隠し操作
    // 端末管理アプリは、キオスク動作中なら画面の四隅に透明なボタンを重ねて「右下・左下・右下・左下」を
    // 約 3 秒以内に押すと管理画面を開く。キオスクが止まっているときはその重ねボタンが無いので、
    // 同じ押し方をこのアプリでも見張り、端末管理アプリの画面（HomeActivity。管理画面への入口）を開く。
    private val adminSequence = listOf("BR", "BL", "BR", "BL")
    private var adminStep = 0
    private var adminFirstAt = 0L

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) watchAdminCorner(ev.rawX, ev.rawY)
        return super.dispatchTouchEvent(ev)
    }

    private fun watchAdminCorner(x: Float, y: Float) {
        val dm = resources.displayMetrics
        val size = CORNER_DP * dm.density
        val corner = when {
            y < dm.heightPixels - size -> null
            x < size -> "BL"
            x > dm.widthPixels - size -> "BR"
            else -> null
        }
        val now = System.currentTimeMillis()
        if (adminStep > 0 && now - adminFirstAt > ADMIN_TIMEOUT_MS) adminStep = 0
        if (corner == null) { adminStep = 0; return }
        if (corner == adminSequence[adminStep]) {
            if (adminStep == 0) adminFirstAt = now
            if (++adminStep == adminSequence.size) { adminStep = 0; openDeviceAdmin() }
        } else {
            // 押し間違えたら、いまの角を 1 つ目としてやり直す
            adminStep = if (corner == adminSequence[0]) 1 else 0
            adminFirstAt = now
        }
    }

    private fun openDeviceAdmin() {
        val i = Intent().setClassName(ADMIN_PACKAGE, "$ADMIN_PACKAGE.ui.HomeActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        // ロックタスク中は、端末管理アプリが許可されていないと開けないので、その場合はアプリの固定を外してから開く
        runCatching { startActivity(i) }.onFailure {
            android.util.Log.w("RobotKiosk", "device admin open failed: ${it.message}")
            runCatching { stopLockTask(); startActivity(i) }
        }
    }

    /** QR リーダーで読んだ文字列を画面（kiosk.html）に渡す */
    private fun deliverScan(code: String) {
        web.evaluateJavascript("window.onSerialScan && window.onSerialScan(" + JSONObject.quote(code) + ")", null)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // USB 機器がつながったとき（USB_DEVICE_ATTACHED）にも呼ばれる
        if (::scanner.isInitialized) scanner.connect()
        // 開発用（debug ビルドだけ）: adb で --ez renderTest true を付けて起動すると、テスト印刷の整理券を印刷せずに PNG に保存する
        if (isDebuggable() && intent.getBooleanExtra("renderTest", false)) testPrint(saveOnly = true, mode = intent.getStringExtra("renderMode"))
        // 開発用: --es testPrintMode page|line|image でその方式のテスト印刷を 1 枚出す（設定は変えない）
        if (isDebuggable() && !intent.getBooleanExtra("renderTest", false)) intent.getStringExtra("testPrintMode")?.let { testPrint(mode = it) }
        // 開発用: プリンターの機種・対応（GS I）を logcat に出す（印刷はしない）
        if (isDebuggable() && intent.getBooleanExtra("printerInfo", false)) scope.launch {
            for (n in intArrayOf(2, 67, 69)) {
                val r = printer.raw(byteArrayOf(0x1D, 0x49, n.toByte()), 600)
                android.util.Log.i("RobotKiosk", "GS I $n -> ${r.joinToString(" ") { "%02X".format(it) }} '${String(r, Charsets.ISO_8859_1).filter { it in ' '..'~' }}'")
            }
        }
    }

    private fun isDebuggable() = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0

    /** 上のステータスバーと下のナビゲーションバーを隠す（ロックタスク中に出てきても、すぐ隠し直す） */
    @Suppress("DEPRECATION")
    private fun hideSystemBars() {
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            or View.SYSTEM_UI_FLAG_FULLSCREEN
            or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
        if (::scanner.isInitialized) scanner.connect()
    }

    private var errorShown = false
    private val retry = Runnable { loadKiosk() }

    private fun loadKiosk() {
        errorShown = false
        handler.removeCallbacks(retry)
        web.loadUrl("file:///android_asset/kiosk.html")
    }

    private fun showError(msg: String) {
        errorShown = true
        errorView.text = msg
        errorView.visibility = View.VISIBLE
        handler.removeCallbacks(retry)
        handler.postDelayed(retry, 5000)
    }

    /** kiosk.html（common.js の App.printTicket）から呼ばれる */
    inner class Bridge {
        @JavascriptInterface
        fun printTicket(json: String) {
            scope.launch { printJson(json) }
        }

        @JavascriptInterface
        fun printerName(): String = printer.printerName() ?: ""

        /** 接続中の QR リーダーの名前（未接続なら空） */
        @JavascriptInterface
        fun scannerName(): String = scanner.connectedName ?: ""

        /** common.js が API の接続先とトークンを読む */
        @JavascriptInterface
        fun getConfig(): String = JSONObject().put("api", apiUrl).put("token", token).put("reserveUrl", reserveUrl).toString()
    }

    private suspend fun printJson(json: String, mode: String? = null) {
        val result = try {
            when (mode ?: printMode) {
                "image" -> printer.print(TicketRenderer.render(json))
                "line" -> printer.send(TicketText.build(json))
                "page" -> printer.send(TicketText.buildPage(json))
                else -> printer.print(TicketRenderer.renderClear(json))
            }
        } catch (e: Exception) {
            UsbReceiptPrinter.Result.Error("整理券を作れませんでした: ${e.message}")
        }
        if (result is UsbReceiptPrinter.Result.Error) {
            val msg = JSONObject.quote("印刷できませんでした（${result.message}）。係員をお呼びください")
            web.evaluateJavascript("window.App && App.toast($msg, true)", null)
        }
    }

    private fun openSettings() {
        val input = EditText(this).apply {
            setText(apiUrl)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            hint = DEFAULT_API
        }
        val tokenInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = if (token.isEmpty()) "未設定" else "設定済み（変えるときだけ入力）"
        }
        val reserveInput = EditText(this).apply {
            setText(reserveUrl)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            hint = "未設定（空なら QR を出さない）"
        }
        val info = TextView(this).apply {
            text = "プリンタ: ${printer.printerName() ?: "見つかりません"}"
            setPadding(0, 24, 0, 0)
        }
        val scanInfo = TextView(this).apply {
            text = "QR リーダー: ${scanner.connectedName?.let { "接続中（$it）" } ?: "未接続"}"
            setPadding(0, 12, 0, 0)
        }
        val baudSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item,
                SerialQrReader.BAUDS.map { "$it bps" })
            setSelection(SerialQrReader.BAUDS.indexOf(baud).coerceAtLeast(0))
        }
        val modeSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, listOf("見やすい画像（標準）", "内蔵文字・横並び", "内蔵文字・1列", "前の画像"))
            setSelection(when (printMode) { "page" -> 1; "line" -> 2; "image" -> 3; else -> 0 })
            // テスト印刷ですぐ試せるよう、選んだ時点で保存する
            onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: android.widget.AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    printMode = when (pos) { 1 -> "page"; 2 -> "line"; 3 -> "image"; else -> "clear" }
                }
                override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
            }
        }
        val reconnect = Button(this).apply {
            text = "QR リーダーを再接続"
            setOnClickListener {
                baud = SerialQrReader.BAUDS[baudSpinner.selectedItemPosition]
                scanner.reconnect()
                handler.postDelayed({
                    scanInfo.text = "QR リーダー: ${scanner.connectedName?.let { "接続中（$it）" } ?: "未接続（USB の許可の画面が出たら「OK」）"}"
                }, 800)
            }
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 0)
            addView(TextView(context).apply { text = "受付 API の URL" })
            addView(input)
            addView(TextView(context).apply { text = "発券機トークン（KIOSK_TOKEN）"; setPadding(0, 24, 0, 0) })
            addView(tokenInput)
            addView(TextView(context).apply { text = "スマホ予約サイトの URL（最初の画面に QR で出す）"; setPadding(0, 24, 0, 0) })
            addView(reserveInput)
            addView(info)
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(TextView(context).apply { text = "整理券の印刷方式" })
                addView(modeSpinner)
            })
            addView(scanInfo)
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(TextView(context).apply { text = "ボーレート" })
                addView(baudSpinner)
            })
            addView(reconnect)
        }
        AlertDialog.Builder(this)
            .setTitle("発券機の設定")
            .setView(box)
            .setPositiveButton("保存して再読み込み") { _, _ ->
                apiUrl = input.text.toString()
                reserveUrl = reserveInput.text.toString()
                val b = SerialQrReader.BAUDS[baudSpinner.selectedItemPosition]
                if (b != baud) { baud = b; scanner.reconnect() }
                tokenInput.text.toString().takeIf { it.isNotBlank() }?.let { token = it }
                loadKiosk()
            }
            .setNeutralButton("テスト印刷") { _, _ -> testPrint() }
            .setNegativeButton("閉じる", null)
            .show()
    }

    /** テスト印刷。体験名は画面に出ている名前（いちばん長いもの）を使い、折り返しも確かめられるようにする */
    private fun testPrint(saveOnly: Boolean = false, mode: String? = null) {
        val js = "(function(){try{var s=App.state();if(!s||!s.booths||!s.booths.length)return '';" +
            "var b=s.booths.slice().sort(function(a,c){return c.name.length-a.name.length;})[0];" +
            "return JSON.stringify({id:b.id,name:b.name,min:s.config.experienceMinutes});}catch(e){return '';}})()"
        web.evaluateJavascript(js) { raw ->
            val data = JSONObject(SAMPLE_JSON)
            runCatching {
                val s = JSONObject("{\"v\":$raw}").optString("v")
                if (s.isNotEmpty()) {
                    val b = JSONObject(s)
                    data.getJSONObject("ticket").put("booth", b.getString("id"))
                    data.getJSONObject("booth").put("name", b.getString("name")).put("minutes", b.optInt("min", 5))
                }
            }
            if (saveOnly) {
                val bmp = when (mode) {
                    "page" -> TicketText.previewPage(data.toString())
                    "image" -> TicketRenderer.render(data.toString())
                    else -> TicketRenderer.renderClear(data.toString())
                }
                val f = java.io.File(getExternalFilesDir(null), "ticket_test.png")
                f.outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                android.util.Log.i("RobotKiosk", "ticket png ${bmp.width}x${bmp.height} -> $f")
            } else scope.launch { printJson(data.toString(), mode) }
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(retry)
        scope.cancel()
        scanner.stop()
        web.destroy()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // お客様が戻るボタンでアプリを抜けないようにする（画面内の「もどる」を使う）
    }

    companion object {
        const val DEFAULT_API = "https://robot-kiosk.rione.workers.dev"
        private const val ADMIN_PACKAGE = "jp.nestbits.kiosk"
        private const val CORNER_DP = 48f          // 端末管理アプリの四隅ボタンと同じ大きさ（hotspot_dp の初期値）
        private const val ADMIN_TIMEOUT_MS = 3029L // 端末管理アプリの設定（sequence_timeout_ms）と同じ
        private val SAMPLE_JSON = """
            {"eventName":"テスト印刷","ticket":{"no":"A-000","booth":"A","slot":"14:00","adults":1,"children":1,
             "people":2,"gatherAt":"13:55","issuedAt":${System.currentTimeMillis()},"source":"kiosk"},
             "booth":{"name":"体験名A","minutes":5},"statusUrl":"https://robot-kiosk.rione.workers.dev/t/TESTPRINT000000000",
             "notes":["これはテスト印刷です"]}
        """.trimIndent()
    }
}
