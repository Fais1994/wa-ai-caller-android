package com.faissal.waai

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject

class MainActivity : AppCompatActivity(), CallBrain.Listener {
    private lateinit var web: WebView
    private lateinit var brain: CallBrain
    private lateinit var statusView: TextView
    private lateinit var briefView: EditText
    private lateinit var txView: TextView
    private lateinit var txScroll: ScrollView
    private lateinit var panelBody: LinearLayout
    private val proxies = LinkedHashSet<JavaScriptReplyProxy>()
    private val origin = "https://web.whatsapp.com"
    private var usedDocStart = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        brain = CallBrain(this, this)
        buildUi()
        setupWebView()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 1)
        }
        web.loadUrl("$origin/")
    }

    // ---------------- UI ----------------
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label; isAllCaps = false; textSize = 13f
        setPadding(dp(8), 0, dp(8), 0)
        setOnClickListener { onClick() }
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        web = WebView(this)
        root.addView(web, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#111B21"))
            setPadding(dp(8), dp(4), dp(8), dp(6))
        }
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        statusView = TextView(this).apply { setTextColor(Color.parseColor("#E9EDEF")); textSize = 12f; text = "Idle" }
        header.addView(statusView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(button("⟳") { web.reload() })
        header.addView(button("⚙") { startActivity(Intent(this, SettingsActivity::class.java)) })
        header.addView(button("▾") { panelBody.visibility = if (panelBody.visibility == View.VISIBLE) View.GONE else View.VISIBLE })
        panel.addView(header)

        panelBody = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        briefView = EditText(this).apply {
            hint = "Brief for the AI: who you're calling, the goal, tone, language, anything to avoid…"
            setTextColor(Color.WHITE); setHintTextColor(Color.parseColor("#8696A0")); textSize = 13f
            minLines = 2; maxLines = 4
        }
        panelBody.addView(briefView)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(button("Arm AI") { brain.arm(briefView.text.toString().trim()) })
        row.addView(button("Speak now") { brain.speakNow() })
        row.addView(button("End AI") { brain.endAi() })
        row.addView(button("Disarm") { brain.disarm() })
        panelBody.addView(row)
        txView = TextView(this).apply {
            setTextColor(Color.parseColor("#D1D7DB")); textSize = 12f; typeface = Typeface.MONOSPACE
            text = "(transcript appears here during the call)"; setTextIsSelectable(true)
        }
        txScroll = ScrollView(this).apply { addView(txView) }
        panelBody.addView(txScroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(130)))
        panel.addView(panelBody)
        root.addView(panel)
        setContentView(root)
    }

    override fun onStateChanged(brain: CallBrain) {
        runOnUiThread {
            val lvl = (brain.inLevel * 60).toInt().coerceIn(0, 10)
            val meter = if (brain.armed && (brain.inLevel > 0 || brain.aiChunks > 0))
                "\nHearing: ${"▮".repeat(lvl)}${"▯".repeat(10 - lvl)}   AI audio: ${brain.aiChunks}" else ""
            statusView.text = "[${brain.engineLabel}] ${brain.status}$meter"
            val tx = brain.transcriptText()
            txView.text = tx.ifEmpty { "(transcript appears here during the call)" }
            txScroll.post { txScroll.fullScroll(View.FOCUS_DOWN) }
            if (brain.armed) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    // ---------------- WebView ----------------
    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        WebView.setWebContentsDebuggingEnabled(true) // lets chrome://inspect on a PC debug it
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            // WhatsApp Web only serves desktop browsers: present as desktop Chrome of the same version.
            val ver = Regex("Chrome/([\\d.]+)").find(userAgentString)?.groupValues?.get(1) ?: "131.0.0.0"
            userAgentString = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$ver Safari/537.36"
            // Client Hints (Sec-CH-UA-*) must say desktop Windows too, or WhatsApp sees Android.
            if (WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) {
                val major = ver.substringBefore('.')
                fun brand(b: String, maj: String, full: String) = UserAgentMetadata.BrandVersion.Builder()
                    .setBrand(b).setMajorVersion(maj).setFullVersion(full).build()
                WebSettingsCompat.setUserAgentMetadata(this, UserAgentMetadata.Builder()
                    .setBrandVersionList(listOf(brand("Chromium", major, ver), brand("Google Chrome", major, ver), brand("Not?A_Brand", "99", "99.0.0.0")))
                    .setFullVersion(ver).setPlatform("Windows").setPlatformVersion("15.0.0")
                    .setArchitecture("x86").setBitness(64).setModel("").setMobile(false).setWow64(false)
                    .build())
            }
        }

        val uaShim = assets.open("ua-shim.js").bufferedReader().readText()
        val hook = assets.open("page-hook.js").bufferedReader().readText()
        val bridge = assets.open("app-bridge.js").bufferedReader().readText()

        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.addWebMessageListener(web, "waaiNative", setOf(origin)) { _, message: WebMessageCompat, _, _, reply ->
                proxies.add(reply)
                val data = message.data ?: return@addWebMessageListener
                try { brain.onPageMessage(JSONObject(data)) } catch (_: Exception) {}
            }
        } else {
            Toast.makeText(this, "This Android System WebView is too old: update it from the Play Store.", Toast.LENGTH_LONG).show()
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(web, uaShim, setOf(origin))
            WebViewCompat.addDocumentStartJavaScript(web, hook, setOf(origin))
            WebViewCompat.addDocumentStartJavaScript(web, bridge, setOf(origin))
            usedDocStart = true
        }

        web.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                proxies.clear()
                if (!usedDocStart && url?.startsWith(origin) == true) { view.evaluateJavascript(uaShim, null); view.evaluateJavascript(hook, null); view.evaluateJavascript(bridge, null) }
            }
            override fun onPageFinished(view: WebView, url: String?) {
                if (!usedDocStart && url?.startsWith(origin) == true) { view.evaluateJavascript(hook, null); view.evaluateJavascript(bridge, null) }
            }
            override fun shouldOverrideUrlLoading(view: WebView, request: android.webkit.WebResourceRequest): Boolean {
                val u = request.url
                if (u.host?.endsWith("whatsapp.com") == true || u.host?.endsWith("whatsapp.net") == true) return false
                startActivity(Intent(Intent.ACTION_VIEW, u)) // open other links outside
                return true
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                if (request.origin.toString().startsWith(origin)) runOnUiThread { request.grant(request.resources) }
                else request.deny()
            }
        }
    }

    override fun sendToPage(msg: JSONObject) {
        val s = msg.toString()
        runOnUiThread { proxies.forEach { try { it.postMessage(s) } catch (_: Exception) {} } }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else @Suppress("DEPRECATION") super.onBackPressed()
    }

    override fun onDestroy() {
        brain.shutdown()
        web.destroy()
        super.onDestroy()
    }

    @Suppress("unused")
    private fun openUrl(u: String) = startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u)))
}
