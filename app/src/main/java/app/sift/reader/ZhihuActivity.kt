package app.sift.reader

import android.app.Activity
import android.content.Intent
import android.net.Uri
import org.json.JSONObject
import org.json.JSONTokener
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
    private val articleUrl by lazy { intent.getStringExtra("article")?.takeIf { ZhihuSite.allowed(Uri.parse(it)) } }
    private var resultBody: String? = null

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
        if (articleUrl == null) foot.addView(toolbarButton("完成登录并返回深搜") { close(false) })
        else foot.addView(toolbarButton("在深搜阅读可见正文") { importVisible() })
        foot.addView(toolbarButton("刷新") { browser.reload(); if (articleUrl == null) verify() })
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
                if (articleUrl != null) {
                    status.text = "知乎原文"
                    return
                }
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
                val url = articleUrl
                if (url != null) browser.loadUrl(url)
                else if (intent.getBooleanExtra("verify",false) || CookieManager.getInstance().getCookie(ZhihuSite.HOME).isNullOrEmpty()) {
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

    private fun importVisible() {
        val url = articleUrl ?: return
        val script = visibleArticleScript(url)
        browser.evaluateJavascript(script) { raw ->
            if (closing || isDestroyed) return@evaluateJavascript
            val body = runCatching { JSONTokener(raw).nextValue() as? String }.getOrNull()
            if (body.isNullOrBlank()) {
                Toast.makeText(this,"没有识别到可阅读正文，请确认已登录并展开当前原文。",Toast.LENGTH_LONG).show()
            } else {
                resultBody = body
                close(false)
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
        setResult(if (logout) RESULT_CANCELED else RESULT_OK, Intent().putExtra("body",resultBody))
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

internal fun visibleArticleScript(url: String):String {
        val expected = JSONObject.quote(url)
        return """
            (() => {
              if (location.origin + location.pathname.replace(/\/$/, '') !== $expected) return null;
              const article = location.hostname === 'zhuanlan.zhihu.com';
              const nodes = document.querySelectorAll(article
                ? '.Post-RichText, .Post-RichTextContainer .RichText, article .RichText'
                : '.AnswerItem .RichContent-inner, .AnswerItem .RichText.ztext');
              const visible = el => el.getClientRects().length && el.getBoundingClientRect().height > 0 &&
                !el.closest('[hidden],[aria-hidden=true],.is-collapsed') &&
                getComputedStyle(el).visibility === 'visible';
              const root = Array.from(nodes).find(el => {
                if (!visible(el)) return false;
                if (article) return true;
                const answer = el.closest('.AnswerItem');
                const id = location.pathname.split('/').pop();
                const link = answer.querySelector('meta[itemprop="url"],a[href*="/answer/"]');
                if (link) return (link.href || link.content || '').split('?')[0].endsWith('/'+id);
                return document.querySelectorAll('.AnswerItem').length===1 ||
                  (answer.getAttribute('data-zop') || '').includes(id);
              });
              if (!root || !root.innerText.trim()) return null;
              const esc = s => s.replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;');
              const blocks = Array.from(root.children).filter(visible);
              const result = (blocks.length ? blocks : [root]).map(el => {
                const images = el.matches('img') ? [el] : Array.from(el.querySelectorAll('img'));
                return '<p>'+esc(el.innerText || '')+'</p>' + images.filter(visible).map(img =>
                  '<img src="'+esc(img.currentSrc || img.src).replace(/"/g,'&quot;')+'">').join('');
              }).join('');
              return result.length < 110000 ? result : null;
            })()
        """.trimIndent()
}
