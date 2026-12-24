package app.sift.reader

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.webkit.*
import android.widget.*
import kotlinx.coroutines.*

class ZhihuActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob()+Dispatchers.Main)
    private val session by lazy { ZhihuSession(this) }
    private lateinit var browser: WebView
    private lateinit var status: TextView
    private lateinit var root: LinearLayout
    private var checking: Job? = null
    private var ready = false
    private var closing = false
    private var loggingIn = false

    private fun dp(n: Int) = (resources.displayMetrics.density*n).toInt()
    private fun toolbarButton(title: String, action: ()->Unit) = TextView(this).apply {
        text = title
        textSize = 15f
        gravity = Gravity.CENTER
        setTextColor(Color.rgb(153,65,43))
        setPadding(dp(10),0,dp(10),0)
        minHeight = dp(48)
        setOnClickListener { if (ready && !closing) action() }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
        }
        val bar = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        bar.addView(toolbarButton("‹ 深搜") { close(false) })
        status = toolbarButton("恢复知乎登录…") { accountMenu() }.apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTextColor(Color.rgb(48,44,38))
        }
        bar.addView(status,LinearLayout.LayoutParams(0,-2,1f))
        bar.addView(toolbarButton("账号") { accountMenu() })
        root.addView(bar)
        browser = WebView(this)
        root.addView(browser,LinearLayout.LayoutParams(-1,0,1f))
        val foot = LinearLayout(this).apply { gravity = Gravity.CENTER }
        foot.addView(toolbarButton("完成登录并返回深搜") { close(false) })
        foot.addView(toolbarButton("刷新") { browser.reload(); verify() })
        root.addView(foot)
        setContentView(root)
        browser.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            cacheMode = WebSettings.LOAD_NO_CACHE
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(browser,false)
        browser.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                return if (request.isForMainFrame) !ZhihuSite.allowed(request.url)
                    else request.url.scheme != "https"
            }
            override fun onPageFinished(view: WebView, url: String) {
                if (!ready || closing) return
                val uri = android.net.Uri.parse(url)
                if (!ZhihuSite.allowed(uri)) return
                scope.launch { session.flush() }
                if (uri.path?.startsWith("/signin") == true) {
                    loggingIn = true
                    status.text = "请在知乎登录"
                } else if (loggingIn) {
                    loggingIn = false
                    verify()
                }
            }
            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame && !closing) status.text = "网页未加载 · 可刷新"
            }
        }
        scope.launch {
            try {
                session.resume()
                ready = true
                if (intent.getBooleanExtra("verify",false) || CookieManager.getInstance().getCookie(ZhihuSite.HOME).isNullOrEmpty()) {
                    navigate(ZhihuSite.LOGIN)
                } else {
                    verify()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                ready = true
                status.text = "登录恢复失败"
                AlertDialog.Builder(this@ZhihuActivity).setTitle("无法恢复知乎登录")
                    .setMessage("可以返回深搜，或清除本机知乎登录后重新登录。")
                    .setNegativeButton("返回") { _,_ -> finish() }
                    .setPositiveButton("清除登录") { _,_ -> close(true) }.setCancelable(false).show()
            }
        }
    }

    private fun navigate(url: String) {
        if (url == ZhihuSite.LOGIN) {
            checking?.cancel()
            if (root.childCount == 4) root.removeViewAt(2)
            browser.visibility = View.VISIBLE
            loggingIn = true
            status.text = "请在知乎登录"
        }
        browser.loadUrl(url)
    }
    private fun verify() {
        checking?.cancel()
        checking = scope.launch {
            status.text = "正在确认登录…"
            val result = try { session.account() }
                catch(e: CancellationException) { throw e }
                catch(_: Exception) { Account.Unavailable }
            if (result is Account.SignedIn) {
                browser.visibility = View.GONE
                status.text = result.name
                val panel = LinearLayout(this@ZhihuActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    addView(TextView(context).apply { text = "已登录知乎 · " + result.name; textSize = 19f })
                    addView(toolbarButton("返回深搜查看推荐") { close(false) })
                    addView(toolbarButton("管理账号") { accountMenu() })
                }
                if (root.childCount == 3) root.addView(panel,2,LinearLayout.LayoutParams(-1,0,1f))
                return@launch
            }
            if (browser.url.isNullOrBlank()) {
                browser.loadUrl(ZhihuSite.LOGIN)
                loggingIn = true
            }
            status.text = when (result) {
                is Account.SignedIn -> result.name
                Account.SignedOut -> "未登录 · 点此登录"
                Account.Unavailable -> "登录待确认 · 可刷新"
                Account.Verification -> "请在网页完成验证"
            }
        }
    }
    private fun accountMenu() {
        AlertDialog.Builder(this).setTitle("知乎账号").setItems(arrayOf("打开官方登录页","重新确认登录状态","退出并清除本机知乎登录")) { _,i ->
            when(i) {
                0 -> navigate(ZhihuSite.LOGIN)
                1 -> verify()
                else -> AlertDialog.Builder(this).setTitle("退出知乎？")
                    .setMessage("清除深搜中的知乎登录、网站数据和缓存。书库和模型密钥保留。")
                    .setNegativeButton("取消",null).setPositiveButton("退出") { _,_ -> close(true) }.show()
            }
        }.show()
    }
    private fun close(logout: Boolean) {
        if (closing) return
        closing = true
        setResult(if (logout) RESULT_CANCELED else RESULT_OK)
        checking?.cancel()
        status.text = if (logout) "正在清除…" else "正在保存…"
        browser.stopLoading()
        if (logout) browser.clearCache(true)
        dispose()
        scope.launch {
            try {
                if (logout) session.logout() else session.park()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Toast.makeText(this@ZhihuActivity,if (logout) "清除未完成，请重试" else "无法加密归档，保留浏览器登录状态",Toast.LENGTH_LONG).show()
            } finally { finish() }
        }
    }
    private fun dispose() {
        if (browser.parent != null) {
            root.removeView(browser)
            browser.destroy()
        }
    }
    @Deprecated("Activity navigation")
    override fun onBackPressed() {
        if (!ready) finish()
        else if (!closing && browser.canGoBack()) browser.goBack()
        else if (!closing) close(false)
    }
    override fun onPause() {
        if (ready && !closing) scope.launch { session.flush() }
        super.onPause()
    }
    override fun onDestroy() {
        scope.cancel()
        dispose()
        super.onDestroy()
    }
}
