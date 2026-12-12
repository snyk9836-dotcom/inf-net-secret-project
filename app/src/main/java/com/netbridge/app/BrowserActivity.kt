package com.netbridge.app

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature

/** Browser whose traffic is forced through the NetBridge loopback proxy (and so through the mesh). */
class BrowserActivity : AppCompatActivity() {
    private var proxied = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        setContentView(R.layout.activity_browser)
        val node = Mesh.get(this)
        val web = findViewById<WebView>(R.id.web)
        val url = findViewById<EditText>(R.id.etUrl)
        val bar = findViewById<ProgressBar>(R.id.progress)
        val via = findViewById<TextView>(R.id.tvVia)

        if (node.running && WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            ProxyController.getInstance().setProxyOverride(
                ProxyConfig.Builder().addProxyRule("127.0.0.1:${MeshNode.PROXY_PORT}").build(), { it.run() }, { })
            proxied = true
            via.text = "Routing through NetBridge mesh (127.0.0.1:${MeshNode.PROXY_PORT})"
        } else {
            via.text = if (node.running) "WebView proxy override unsupported: browsing directly" else "Mesh is stopped: browsing directly"
        }

        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.webViewClient = object : WebViewClient() {
            override fun onPageStarted(v: WebView, u: String, f: Bitmap?) { bar.visibility = View.VISIBLE; url.setText(u) }
            override fun onPageFinished(v: WebView, u: String) { bar.visibility = View.GONE }
        }
        url.setOnEditorActionListener { _, id, e ->
            if (id == EditorInfo.IME_ACTION_GO || (e?.keyCode == KeyEvent.KEYCODE_ENTER)) {
                val t = url.text.toString().trim()
                web.loadUrl(when {
                    t.startsWith("http://") || t.startsWith("https://") -> t
                    t.contains(".") && !t.contains(" ") -> "https://$t"
                    else -> "https://duckduckgo.com/?q=" + java.net.URLEncoder.encode(t, "UTF-8")
                })
                true
            } else false
        }
        web.loadUrl("https://example.com")
    }

    override fun onDestroy() {
        if (proxied) ProxyController.getInstance().clearProxyOverride({ it.run() }, { })
        super.onDestroy()
    }
}
