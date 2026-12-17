package com.skarm.launcher

import android.annotation.SuppressLint
import android.content.Intent
import android.content.MutableContextWrapper
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.skarm.launcher.databinding.ActivityWebToolsBinding

/** The open site outlives the activity: it is destroyed only when Back closes it, so leaving and reopening keeps it. */
private object WebToolsSession {
    var view: WebView? = null
    var site: Int = -1
}

/**
 * Spiral Knights websites inside the launcher. The system WebView keeps cookies and local storage on disk, so a sign-in
 * survives restarts; [CookieManager.flush] on pause makes sure the cookies reach it before the process can be killed.
 * Runs in the main process, never `:game`.
 */
class WebToolsActivity : AppCompatActivity() {

    private class Site(val name: String, val host: String, val url: String, val hintRes: Int, val iconRes: Int, val fullBleed: Boolean = true)

    private val sites = listOf(
        Site("Auction House", "sk-ah.com", "https://sk-ah.com/", R.string.web_hint_ah, R.drawable.ic_site_ah),
        Site("Kozmas", "kozmas.gg", "https://www.kozmas.gg/", R.string.web_hint_kozmas, R.drawable.ic_site_kozmas, fullBleed = false),
        Site("Gate map viewer", "dankware.alwaysdata.net", "https://dankware.alwaysdata.net/spiral-knights/gatemap-viewer", R.string.web_hint_gatemap, R.drawable.ic_site_gatemap),
    )

    private lateinit var binding: ActivityWebToolsBinding
    private val webView get() = WebToolsSession.view
    private var current: Site? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityWebToolsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        buildList()
        binding.webBtnHide.setOnClickListener { finish() }
        binding.webBtnBack.setOnClickListener { onBackPressedDispatcher.onBackPressed() }
        binding.webBtnReload.setOnClickListener { webView?.reload() }
        binding.webBtnBrowser.setOnClickListener { current?.let { openExternal(webView?.url ?: it.url) } }
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    val view = webView
                    when {
                        view != null && view.canGoBack() -> view.goBack()
                        current != null -> showList()
                        else -> finish()
                    }
                }
            },
        )
        val kept = webView
        if (kept != null) attach(kept, sites[WebToolsSession.site])
    }

    private fun buildList() {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        for (site in sites) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_web_card)
                setPadding(dp(14), dp(14), dp(10), dp(14))
                isClickable = true
                isFocusable = true
                setOnClickListener { open(site) }
            }
            rows += row
            row.addView(
                ImageView(this).apply {
                    setImageResource(site.iconRes)
                    setBackgroundResource(R.drawable.bg_web_icon)
                    if (site.fullBleed) {
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        clipToOutline = true
                    } else {
                        setPadding(dp(8), dp(8), dp(8), dp(8))
                    }
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                LinearLayout.LayoutParams(dp(52), dp(52)),
            )
            val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            column.addView(
                TextView(this).apply {
                    text = site.name
                    setTextColor(getColor(R.color.brand_text))
                    textSize = 16f
                    setTypeface(typeface, Typeface.BOLD)
                },
            )
            column.addView(
                TextView(this).apply {
                    text = site.host
                    setTextColor(getColor(R.color.brand_pink_text))
                    textSize = 12f
                },
            )
            column.addView(
                TextView(this).apply {
                    setText(site.hintRes)
                    setTextColor(getColor(R.color.brand_text_secondary))
                    textSize = 13f
                    setPadding(0, dp(4), 0, 0)
                },
            )
            row.addView(column, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(14) })
            row.addView(
                ImageView(this).apply {
                    setImageResource(R.drawable.ic_chevron_right)
                    imageTintList = ColorStateList.valueOf(getColor(R.color.brand_text_secondary))
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                LinearLayout.LayoutParams(dp(24), dp(24)),
            )
            binding.webList.addView(
                row,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(12)
                },
            )
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun open(site: Site) {
        val view = try {
            WebView(MutableContextWrapper(applicationContext))
        } catch (ex: Exception) {
            // No WebView provider (disabled or being updated): the browser keeps its own sign-in.
            openExternal(site.url)
            return
        }
        view.settings.javaScriptEnabled = true
        view.settings.domStorageEnabled = true
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(view, true)
        view.setBackgroundColor(getColor(R.color.brand_ground))
        WebToolsSession.view = view
        WebToolsSession.site = sites.indexOf(site)
        attach(view, site)
        view.loadUrl(site.url)
    }

    // The view's context is this activity while it is shown (dialogs need one) and the application otherwise.
    private fun attach(view: WebView, site: Site) {
        (view.context as MutableContextWrapper).baseContext = this
        current = site
        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest): Boolean {
                val scheme = request.url.scheme
                if (scheme == "https" || scheme == "http" || scheme == "about") return false
                // Sign-in redirects stay in the page; app links and other schemes leave for their app.
                openExternal(request.url.toString())
                return true
            }

            override fun onPageStarted(v: WebView, url: String, favicon: Bitmap?) {
                binding.webProgress.visibility = View.VISIBLE
            }

            override fun onPageFinished(v: WebView, url: String) {
                binding.webProgress.visibility = View.INVISIBLE
                CookieManager.getInstance().flush()
            }
        }
        view.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(v: WebView, newProgress: Int) {
                binding.webProgress.progress = newProgress
            }
        }
        binding.webContainer.addView(view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        binding.webTitle.text = site.name
        binding.webSubtitle.text = site.host
        binding.webSubtitle.visibility = View.VISIBLE
        binding.webListScroll.visibility = View.GONE
        binding.webContainer.visibility = View.VISIBLE
        binding.webBtnReload.visibility = View.VISIBLE
        binding.webBtnBrowser.visibility = View.VISIBLE
        binding.webBtnHide.visibility = View.VISIBLE
    }

    private fun showList() {
        webView?.let {
            binding.webContainer.removeView(it)
            it.destroy()
        }
        WebToolsSession.view = null
        WebToolsSession.site = -1
        current = null
        binding.webProgress.visibility = View.INVISIBLE
        binding.webTitle.setText(R.string.web_title)
        binding.webSubtitle.visibility = View.GONE
        binding.webContainer.visibility = View.GONE
        binding.webBtnReload.visibility = View.GONE
        binding.webBtnBrowser.visibility = View.GONE
        binding.webBtnHide.visibility = View.GONE
        binding.webListScroll.visibility = View.VISIBLE
    }

    private fun openExternal(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (ex: Exception) {
            // Nothing handles it; the page stays as it is.
        }
    }

    private val rows = mutableListOf<LinearLayout>()
    private val effects: EventEffects = EventEffects(this) { glass ->
        rows.forEach { effects.glass(it, 16f, R.drawable.bg_web_card, ripple = true) }
    }

    override fun onPause() {
        effects.pause()
        CookieManager.getInstance().flush()
        webView?.onPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        effects.resume()
        webView?.onResume()
    }

    override fun onDestroy() {
        webView?.let {
            binding.webContainer.removeView(it)
            it.webViewClient = WebViewClient()
            it.webChromeClient = null
            (it.context as MutableContextWrapper).baseContext = applicationContext
        }
        super.onDestroy()
    }
}
