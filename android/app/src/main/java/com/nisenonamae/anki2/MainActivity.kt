package com.nisenonamae.anki2

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Message
import android.os.VibrationEffect
import android.os.Vibrator
import android.print.PrintAttributes
import android.print.PrintManager
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.MimeTypeMap
import android.webkit.PermissionRequest
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray

/** Anki2 を、ブラウザを通さずに開く。中身は GitHub Pages の Anki2 そのもの(Pages を更新すればアプリも最新になる) */
class MainActivity : Activity() {

    companion object {
        const val HOME = "https://nisenonamae.github.io/anki2/"
        private const val REQ_FILE = 11
        private const val REQ_MIC = 12
    }

    private lateinit var root: FrameLayout
    lateinit var web: WebView
    private var child: WebView? = null
    private var customView: View? = null
    private var customCb: WebChromeClient.CustomViewCallback? = null
    private var fileCb: ValueCallback<Array<Uri>>? = null
    private val micWaiters = mutableListOf<(Boolean) -> Unit>()
    private var printWeb: WebView? = null
    private var shim = ""
    private var lateShim = false

    lateinit var tts: Tts
    lateinit var stt: Stt
    lateinit var files: Files

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        shim = assets.open("shim.js").bufferedReader().use { it.readText() }
        tts = Tts(this)
        stt = Stt(this)
        files = Files(this)
        applyBars(defaultBg())

        root = FrameLayout(this)
        root.setBackgroundColor(defaultBg())
        web = makeWeb(isChild = false)
        root.addView(web, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(root)

        val restored = savedInstanceState?.let { web.restoreState(it) } != null
        if (!restored) web.loadUrl(HOME)
    }

    private fun defaultBg(): Int {
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        return if (night) 0xFF16130F.toInt() else 0xFFF6F3EC.toInt()
    }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    private fun makeWeb(isChild: Boolean): WebView {
        val w = WebView(this)
        w.setBackgroundColor(defaultBg())
        w.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            @Suppress("DEPRECATION")
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = true
            allowFileAccess = false
            userAgentString = "$userAgentString Anki2App/1"
        }
        w.addJavascriptInterface(Bridge(), "A2App")
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(w, shim, setOf("*"))
        } else {
            lateShim = true
        }
        w.webViewClient = Client(isChild)
        w.webChromeClient = Chrome()
        w.setDownloadListener { url, _, contentDisposition, mimeType, _ -> download(url, contentDisposition, mimeType) }
        return w
    }

    private fun isApp(u: Uri?): Boolean =
        u != null && u.scheme == "https" && u.host == "nisenonamae.github.io" && (u.path ?: "").startsWith("/anki2")

    // カードづくり(claude.ai の artifact)は、Claude アプリの中の画面で開くとカメラが開けない。ブラウザ(Brave、なければ Chrome)で開く
    private fun isArtifact(u: Uri): Boolean {
        if (u.scheme != "https" || u.host != "claude.ai") return false
        val p = u.path ?: ""
        return p.startsWith("/artifact/") || p.startsWith("/public/artifacts/") || p.startsWith("/code/artifact/")
    }

    fun openExternal(u: Uri) {
        if (isArtifact(u)) {
            for (pkg in listOf("com.brave.browser", "com.android.chrome")) {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, u).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    return
                } catch (e: Exception) { }
            }
        }
        try {
            startActivity(Intent(Intent.ACTION_VIEW, u).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: ActivityNotFoundException) {
            toast("開けるアプリがない")
        } catch (e: Exception) {
            toast("開けなかった")
        }
    }

    inner class Client(private val isChild: Boolean) : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            if (!request.isForMainFrame) return false
            val u = request.url
            if (isApp(u)) return false
            if (u.scheme == "about" || u.scheme == "blob" || u.scheme == "data" || u.scheme == "javascript") return false
            openExternal(u)
            if (isChild) closeChild()
            return true
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
            if (!isChild || url == null) return
            val u = Uri.parse(url)
            if (u.scheme == "http" || u.scheme == "https") {
                if (!isApp(u)) { view.stopLoading(); openExternal(u); closeChild() }
            }
        }

        override fun onPageFinished(view: WebView, url: String?) {
            if (lateShim) view.evaluateJavascript(shim, null)
        }

        override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
            // 中身の処理が落ちたら、作り直す(アプリごと落ちないように)
            (view.parent as? ViewGroup)?.removeView(view)
            view.destroy()
            if (view === web) recreate() else if (view === child) child = null
            return true
        }
    }

    inner class Chrome : WebChromeClient() {
        override fun onShowFileChooser(view: WebView, cb: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
            fileCb?.onReceiveValue(null)
            fileCb = cb
            val mimes = mutableListOf<String>()
            var any = false
            for (raw in params.acceptTypes.flatMap { it.split(",") }) {
                val t = raw.trim().lowercase()
                if (t.isEmpty()) continue
                if (t.contains("/")) mimes.add(t)
                else {
                    val m = MimeTypeMap.getSingleton().getMimeTypeFromExtension(t.removePrefix("."))
                    if (m != null) mimes.add(m) else any = true   // .apkg など、端末が知らない拡張子 → 全部から選ばせる
                }
            }
            val i = Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE)
            if (!any && mimes.size == 1) i.type = mimes[0]
            else {
                i.type = "*/*"
                if (!any && mimes.size > 1) i.putExtra(Intent.EXTRA_MIME_TYPES, mimes.toTypedArray())
            }
            if (params.mode == FileChooserParams.MODE_OPEN_MULTIPLE) i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            return try {
                startActivityForResult(i, REQ_FILE); true
            } catch (e: Exception) {
                fileCb = null; toast("ファイルを選べなかった"); false
            }
        }

        override fun onPermissionRequest(request: PermissionRequest) {
            runOnUiThread {
                if (request.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)) {
                    withMic { ok -> if (ok) request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE)) else request.deny() }
                } else request.deny()
            }
        }

        override fun onShowCustomView(view: View, callback: CustomViewCallback) {
            if (customView != null) { callback.onCustomViewHidden(); return }
            customView = view; customCb = callback
            root.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            setFullscreen(true)
        }

        override fun onHideCustomView() { hideCustom() }

        override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
            // 別の窓(メモの窓・target=_blank):アプリの中のページなら上に重ねる。ほかのサイトならブラウザで開く
            closeChild()
            val c = makeWeb(isChild = true)
            child = c
            root.addView(c, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            (resultMsg.obj as WebView.WebViewTransport).webView = c
            resultMsg.sendToTarget()
            return true
        }

        override fun onCloseWindow(window: WebView) { if (window === child) closeChild() }

        override fun onJsAlert(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
            AlertDialog.Builder(this@MainActivity).setMessage(message)
                .setPositiveButton("OK") { _, _ -> result.confirm() }
                .setOnCancelListener { result.confirm() }.show()
            return true
        }

        override fun onJsConfirm(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
            AlertDialog.Builder(this@MainActivity).setMessage(message)
                .setPositiveButton("OK") { _, _ -> result.confirm() }
                .setNegativeButton("キャンセル") { _, _ -> result.cancel() }
                .setOnCancelListener { result.cancel() }.show()
            return true
        }

        override fun onJsPrompt(view: WebView, url: String?, message: String?, defaultValue: String?, result: JsPromptResult): Boolean {
            val input = EditText(this@MainActivity).apply { setText(defaultValue ?: ""); setSelection(text.length) }
            val pad = (20 * resources.displayMetrics.density).toInt()
            val box = FrameLayout(this@MainActivity).apply { setPadding(pad, pad / 2, pad, 0); addView(input) }
            AlertDialog.Builder(this@MainActivity).setMessage(message).setView(box)
                .setPositiveButton("OK") { _, _ -> result.confirm(input.text.toString()) }
                .setNegativeButton("キャンセル") { _, _ -> result.cancel() }
                .setOnCancelListener { result.cancel() }.show()
            return true
        }
    }

    private fun closeChild() {
        val c = child ?: return
        child = null
        root.removeView(c)
        c.stopLoading()
        c.destroy()
    }

    private fun hideCustom() {
        val v = customView ?: return
        root.removeView(v)
        customView = null
        setFullscreen(false)
        customCb?.onCustomViewHidden()
        customCb = null
    }

    @Suppress("DEPRECATION")
    private fun setFullscreen(on: Boolean) {
        if (Build.VERSION.SDK_INT >= 30) {
            val c = window.insetsController ?: return
            if (on) {
                c.hide(WindowInsets.Type.systemBars())
                c.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            } else c.show(WindowInsets.Type.systemBars())
        } else {
            window.decorView.systemUiVisibility = if (on)
                (View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY)
            else 0
            applyBars(barColor)
        }
    }

    private var barColor = 0

    /** 上(ステータスバー)と下(ナビゲーションバー)の色を背景に合わせる。明るい背景なら黒い字 */
    @Suppress("DEPRECATION")
    fun applyBars(color: Int) {
        barColor = color
        window.statusBarColor = color
        window.navigationBarColor = color
        val light = (0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color)) > 150
        if (Build.VERSION.SDK_INT >= 30) {
            val m = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(if (light) m else 0, m)
        } else {
            var f = window.decorView.systemUiVisibility
            val m = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            f = if (light) f or m else f and m.inv()
            window.decorView.systemUiVisibility = f
        }
    }

    /** マイクの許可:なければ聞いてから */
    fun withMic(then: (Boolean) -> Unit) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) { then(true); return }
        micWaiters.add(then)
        if (micWaiters.size == 1) requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MIC) {
            val ok = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            val list = micWaiters.toList(); micWaiters.clear()
            list.forEach { it(ok) }
        }
    }

    @Deprecated("Activity API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_FILE) return
        val cb = fileCb ?: return
        fileCb = null
        if (resultCode != RESULT_OK || data == null) { cb.onReceiveValue(null); return }
        val uris = mutableListOf<Uri>()
        data.clipData?.let { cd -> for (i in 0 until cd.itemCount) uris.add(cd.getItemAt(i).uri) }
        if (uris.isEmpty()) data.data?.let { uris.add(it) }
        cb.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
    }

    /** 戻る:全画面 → 重ねた窓 → ページの中(Anki2 は戻るで画面を閉じる)→ アプリを後ろへ */
    @Deprecated("Activity API")
    override fun onBackPressed() {
        if (customView != null) { hideCustom(); return }
        child?.let { c -> if (c.canGoBack()) c.goBack() else closeChild(); return }
        if (web.canGoBack()) { web.goBack(); return }
        moveTaskToBack(true)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    override fun onPause() { super.onPause(); web.onPause() }
    override fun onResume() { super.onResume(); web.onResume() }

    override fun onDestroy() {
        tts.shutdown()
        stt.shutdown()
        closeChild()
        web.destroy()
        super.onDestroy()
    }

    fun toast(msg: String) = runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }

    /** http/https のファイル(画像・音声など)は、端末の「ダウンロード」へ */
    private fun download(url: String, contentDisposition: String?, mimeType: String?) {
        val u = Uri.parse(url)
        if (u.scheme != "http" && u.scheme != "https") { toast("このファイルは保存できなかった"); return }
        try {
            val name = URLUtil.guessFileName(url, contentDisposition, mimeType)
            val r = DownloadManager.Request(u)
                .setMimeType(mimeType)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
            (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(r)
            toast("「ダウンロード」に保存している:$name")
        } catch (e: Exception) {
            openExternal(u)
        }
    }

    /** 印刷(PDF に保存もできる) */
    private fun printHtml(html: String, title: String) {
        val w = WebView(this)
        printWeb = w
        w.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String?) {
                val pm = getSystemService(Context.PRINT_SERVICE) as PrintManager
                pm.print(title, view.createPrintDocumentAdapter(title), PrintAttributes.Builder().build())
            }
        }
        w.loadDataWithBaseURL(HOME, html, "text/html", "utf-8", null)
    }

    /** ページから呼ぶもの(window.A2App) */
    inner class Bridge {
        @JavascriptInterface fun ttsVoices(): String = tts.voicesJson()
        @JavascriptInterface fun ttsSpeak(text: String, lang: String, voice: String, rate: Double, pitch: Double): Int = tts.speak(text, lang, voice, rate.toFloat(), pitch.toFloat())
        @JavascriptInterface fun ttsState(id: Int): String = tts.state(id)
        @JavascriptInterface fun ttsCancel() = tts.cancel()

        @JavascriptInterface fun sttStart(lang: String, interim: Boolean, maxAlt: Int): Int = stt.start(lang, interim, maxAlt)
        @JavascriptInterface fun sttPoll(id: Int): String = stt.poll(id)
        @JavascriptInterface fun sttStop(id: Int) = stt.stop(id)
        @JavascriptInterface fun sttAbort(id: Int) = stt.abort(id)

        @JavascriptInterface fun dlBegin(name: String, mime: String): Int = files.begin(name, mime)
        @JavascriptInterface fun dlChunk(id: Int, b64: String) = files.chunk(id, b64)
        @JavascriptInterface fun dlEnd(id: Int) { files.end(id)?.let { toast("「ダウンロード」に保存した:$it") } ?: toast("保存できなかった") }
        @JavascriptInterface fun dlFail(id: Int) { files.fail(id); toast("保存できなかった") }

        @JavascriptInterface fun print(html: String, title: String) = runOnUiThread { printHtml(html, title) }
        @JavascriptInterface fun toast(msg: String) = this@MainActivity.toast(msg)

        @JavascriptInterface fun copy(text: String) = runOnUiThread {
            (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Anki2", text))
        }

        @JavascriptInterface fun keepAwake(on: Boolean) = runOnUiThread {
            if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        @JavascriptInterface fun vibrate(pattern: String) {
            try {
                val v = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                val p = pattern.trim()
                if (p.startsWith("[")) {
                    val a = JSONArray(p)
                    val ms = LongArray(a.length() + 1)
                    ms[0] = 0
                    for (i in 0 until a.length()) ms[i + 1] = a.optLong(i, 0)
                    if (ms.drop(1).any { it > 0 }) v.vibrate(VibrationEffect.createWaveform(ms, -1)) else v.cancel()
                } else {
                    val ms = p.toDoubleOrNull()?.toLong() ?: 0L
                    if (ms > 0) v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE)) else v.cancel()
                }
            } catch (_: Exception) {}
        }

        /** 背景の色("rgb(246, 243, 236)")を受け取って、上下のバーの色に */
        @JavascriptInterface fun setBars(css: String) {
            val m = Regex("""rgba?\(\s*(\d+)[,\s]+(\d+)[,\s]+(\d+)""").find(css) ?: return
            val (r, g, b) = m.destructured
            val c = Color.rgb(r.toInt(), g.toInt(), b.toInt())
            runOnUiThread {
                applyBars(c)
                root.setBackgroundColor(c)
            }
        }
    }
}
