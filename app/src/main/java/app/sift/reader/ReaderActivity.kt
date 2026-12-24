package app.sift.reader

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.SpannableString
import android.text.style.BackgroundColorSpan
import android.view.*
import android.widget.*
import app.sift.bridge.dispatch
import kotlinx.coroutines.*
import org.json.JSONObject

class ReaderActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val ink = Color.rgb(48, 44, 38)
    private val clay = Color.rgb(160, 66, 43)
    private val muted = Color.rgb(109, 102, 91)
    private val positions by lazy { getSharedPreferences("positions", MODE_PRIVATE) }
    private var state = JSONObject()
    private val pages get() = state.getJSONArray("pages")
    private val id get() = state.getInt("current")
    private val page get() = pages.getJSONObject(id)
    private val version get() = page.getJSONArray("versions").getJSONObject(page.getInt("head"))
    private var original = false
    private var scroll: ScrollView? = null
    private enum class Tab(val title: String, val icon: Int) {
        HOME("主页",R.drawable.home), SEARCH("搜索",R.drawable.search), SETTINGS("设置",R.drawable.settings)
    }
    private var tab = Tab.HOME
    private var reading = false
    private var query = ""
    private var busy = false
    private var positionKey = ""
    private val keys by lazy { ApiKeys(this) }
    private val client by lazy {
        ResearchClient(filesDir.resolve("reading-demo.db").path, ModelTransport(keys)::post)
    }

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun stack(horizontal: Boolean = false) = LinearLayout(this).apply {
        orientation = if (horizontal) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        if (horizontal) gravity = Gravity.CENTER_VERTICAL
    }
    private fun label(value: CharSequence, size: Int, color: Int = ink) = TextView(this).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(color)
        includeFontPadding = false
    }
    private fun action(name: String, click: () -> Unit) = label(name, 15, clay).apply {
        gravity = Gravity.CENTER
        minHeight = dp(48)
        minWidth = dp(48)
        setPadding(dp(9),0,dp(9),0)
        setOnClickListener { click() }
    }
    private fun rule() = View(this).apply { setBackgroundColor(Color.rgb(225,219,207)) }
    private fun savePosition() {
        scroll?.let { positions.edit().putInt(positionKey,it.scrollY).apply() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        original = savedInstanceState?.getBoolean("original") ?: false
        tab = Tab.entries.getOrNull(savedInstanceState?.getInt("tab") ?: 0) ?: Tab.HOME
        reading = savedInstanceState?.getBoolean("reading") ?: false
        query = savedInstanceState?.getString("query").orEmpty()
        request("read")
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("original",original)
        outState.putInt("tab",tab.ordinal)
        outState.putBoolean("reading",reading)
        outState.putString("query",query)
        super.onSaveInstanceState(outState)
    }
    override fun onPause() { savePosition(); super.onPause() }
    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    private fun request(op: String, args: JSONObject = JSONObject()) {
        if (busy) return
        val remote = op in setOf("search","research","adopt")
        if (remote && !keys.enabled) {
            providers()
            return
        }
        busy = true
        savePosition()
        args.put("op",op)
        if (!args.has("epoch")) args.put("epoch",state.optLong("epoch"))
        val progress = if (remote) AlertDialog.Builder(this).setTitle("深搜")
            .setMessage("准备资料…").setCancelable(false).setNegativeButton("取消",null).show() else null
        val cancellable = java.util.concurrent.atomic.AtomicBoolean(true)
        var cancelled = false
        val task = scope.launch {
            try {
                val job = coroutineContext.job
                val result = withContext(Dispatchers.IO) {
                    if (remote) client.execute(args) { stage ->
                        job.ensureActive()
                        if (stage == Phase.COMMIT && !cancellable.compareAndSet(true,false)) {
                            throw CancellationException("已取消")
                        }
                        runOnUiThread {
                            progress?.setMessage(stage.label)
                            if (stage == Phase.COMMIT) progress?.getButton(AlertDialog.BUTTON_NEGATIVE)?.isEnabled = false
                        }
                    } else JSONObject(dispatch(filesDir.resolve("reading-demo.db").path,args.toString()))
                }
                if (result.has("error")) {
                    message(result.getString("error"))
                } else {
                    state = result
                    if (op != "read") {
                        original = false
                        reading = true
                    }
                    if (pages.length() == 0) reading = false
                    render(op == "adopt")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ReaderError) {
                val cached = args.optBoolean("retryAnalysis")
                AlertDialog.Builder(this@ReaderActivity).setTitle("没有修改原文")
                    .setMessage(e.explanation).setNegativeButton("关闭",null)
                    .setNeutralButton("配置渠道") { _,_ -> providers() }
                    .apply {
                        if (cached) setPositiveButton("复用搜索结果重试分析") { _,_ -> request(op,args) }
                    }.show()
            } catch (e: Exception) {
                message("暂时无法打开书页，请重试")
            } finally { progress?.dismiss(); if (!cancelled) busy = false }
        }
        progress?.getButton(AlertDialog.BUTTON_NEGATIVE)?.setOnClickListener {
            if (!cancellable.compareAndSet(true,false)) return@setOnClickListener
            cancelled = true
            task.cancel()
            busy = false
            progress.dismiss()
            message("已停止后续步骤，已发出的请求可能计费")
        }
    }

    private fun message(text: String) = Toast.makeText(this,text,Toast.LENGTH_LONG).show()

    @Deprecated("Legacy activity navigation")
    override fun onBackPressed() {
        if (busy) return
        when {
            !reading && tab != Tab.HOME -> switchTab(Tab.HOME)
            !reading -> finish()
            original -> { savePosition(); original = false; render() }
            page.has("parent") -> open(page.getInt("parent"))
            else -> switchTab(tab)
        }
    }

    private fun open(index: Int) { request("open",JSONObject().put("id",index)) }

    private fun render(highlight: Boolean = false) {
        val root = stack()
        root.setOnApplyWindowInsetsListener { v, insets ->
            v.setPadding(insets.systemWindowInsetLeft,insets.systemWindowInsetTop,
                insets.systemWindowInsetRight,insets.systemWindowInsetBottom)
            insets
        }
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or
            View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        if (!reading) {
            renderTabs(root)
            return
        }
        val child = page.has("parent")
        val bar = stack(true)
        bar.setPadding(dp(10),dp(4),dp(10),dp(4))
        bar.addView(action(if (child) "‹ 上页" else "‹ 返回") {
            if (child) open(page.getInt("parent")) else switchTab(tab)
        })
        bar.addView(label("Sift",22).apply {
            gravity = Gravity.CENTER
            typeface = Typeface.create("serif",Typeface.ITALIC)
        }, LinearLayout.LayoutParams(0,-2,1f))
        bar.addView(action("书库") { library() })
        bar.addView(action("更多") { menu() })
        root.addView(bar)
        root.addView(rule(),-1,1)

        val content = stack()
        content.setPadding(dp(25),dp(31),dp(25),dp(42))
        var depth = 0
        var ancestor = page
        while (ancestor.has("parent")) {
            ancestor = pages.getJSONObject(ancestor.getInt("parent"))
            depth++
        }
        content.addView(label(if (original) "原始版本   /   只读" else
            if (page.has("evidence")) (if (child) "联网研究   /   DeepSeek · 第 $depth 层" else "联网搜索   /   DeepSeek") else
            if (child) "研究笔记   /   第 $depth 层" else "我的书页",13,clay))
        content.addView(label(page.getString("title"),29).apply {
            typeface = Typeface.create("serif",Typeface.BOLD)
            setPadding(0,dp(12),0,dp(18))
        })
        if (child) {
            content.addView(label("摘自上页   ·   "+page.getString("quote"),14,muted).apply {
                maxLines = 3
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0,0,0,dp(20))
            })
        }
        val text = SpannableString(if (original) page.getString("original") else version.getString("text"))
        val source = version.optJSONObject("source")
        if (highlight && source != null) {
            val start = source.getInt("start")
            text.setSpan(BackgroundColorSpan(Color.rgb(248,224,194)),start,
                start+source.getInt("length"),android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        val article = label(text,19).apply {
            typeface = Typeface.SERIF
            setLineSpacing(0f,1.64f)
            setTextIsSelectable(true)
            highlightColor = Color.rgb(240,211,180)
            if (!original) customSelectionActionModeCallback = selectionMenu(this,child)
        }
        content.addView(article)
        if (page.has("evidence")) {
            val notes = page.getJSONObject("evidence")
            val refs = notes.getJSONArray("sources")
            content.addView(action("检索资料与来源  ·  ${refs.length()}") { showSources(notes) })
        }
        if (source != null && !original) {
            content.addView(action("查看采纳来源  ↗") { open(source.getInt("page")) })
        }
        content.addView(label(if (original) "原始版本保留在设备上" else if (keys.enabled)
            "长按文字进行联网深搜。采纳后才会改写上页，可随时撤销。" else
            "在设置中配置联网与模型后，即可长按文字深搜。",14,muted).apply {
            setPadding(0,dp(24),0,0)
        })
        val reader = ScrollView(this)
        reader.addView(content)
        root.addView(reader,LinearLayout.LayoutParams(-1,0,1f))
        scroll = reader
        positionKey = if (page.has("positionId")) "${page.getInt("positionId")}:$original" else "book:$id:$original"
        val saved = positions.getInt(positionKey,0)
        root.addView(rule(),-1,1)
        val foot = stack(true).apply { gravity = Gravity.CENTER }
        if (original) {
            foot.addView(action("回到当前版本") { savePosition(); original = false; render() })
        } else {
            foot.addView(action("全文提问") { ask(JSONObject().put("whole",true)) })
            if (child) foot.addView(action("整篇采纳") { request("adopt",JSONObject().put("whole",true)) })
            if (!version.isNull("previous")) foot.addView(action("撤销") { request("undo") })
            foot.addView(action("编辑") { edit(false) })
        }
        root.addView(foot)
        setContentView(root)
        reader.post {
            val layout = article.layout
            if (highlight && source != null && layout != null) {
                val line = layout.getLineForOffset(source.getInt("start"))
                reader.scrollTo(0,article.top + layout.getLineTop(line) - dp(90))
                article.postDelayed({ article.text = text.toString() },6500)
            } else reader.scrollTo(0,saved)
        }
    }

    private fun selectionMenu(view: TextView, child: Boolean) = object : ActionMode.Callback {
        override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
            menu.add(0,101,0,"深搜")
            menu.add(0,102,1,"补充问题")
            if (child) menu.add(0,103,2,"采纳选中")
            return true
        }
        override fun onPrepareActionMode(mode: ActionMode, menu: Menu) = false
        override fun onDestroyActionMode(mode: ActionMode) {}
        override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
            if (item.itemId !in 101..103) return false
            val a = view.selectionStart
            val b = view.selectionEnd
            val range = JSONObject().put("start",minOf(a,b)).put("end",maxOf(a,b))
            mode.finish()
            when (item.itemId) {
                101 -> request("research",range)
                102 -> ask(range)
                103 -> request("adopt",range)
            }
            return true
        }
    }

    private fun ask(range: JSONObject) {
        input("想进一步了解什么？","", "联网深搜") {
            request("research",range.put("question",it))
        }
    }
    private fun providers() {
        val form = stack().apply { setPadding(dp(22),dp(12),dp(22),0) }
        fun secret(name: String) = EditText(this).apply {
            hint = name
            isSingleLine = true
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            form.addView(this)
        }
        form.addView(label(if (keys.enabled) "已配置 · 重新填写将替换两个密钥" else "密钥仅在本机加密保存",14,clay))
        val searchKey = secret("DeepSeek 官方 API Key")
        val goKey = secret("OpenCode Go API Key")
        form.addView(label("搜索用 DeepSeek Flash 的联网工具。问题、选区及附近上下文会发送到官方服务，全文提问会发送全文。\n\n分析和融合用 OpenCode Go 的 DeepSeek V4.1 Flash。会发送研究资料或采纳片段及待改段落。请确认订阅允许该用途，额度不足时不会自动切换服务。",14,muted))
        val dialog = AlertDialog.Builder(this).setTitle("联网与模型").setView(ScrollView(this).apply { addView(form) })
            .setNegativeButton("取消",null).setPositiveButton("保存并启用",null)
            .apply { if (keys.enabled) setNeutralButton("清除密钥") { _,_ -> keys.clear(); render() } }.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val a = searchKey.text.toString().trim()
            val b = goKey.text.toString().trim()
            if (a.isBlank() || b.isBlank() || a == b) {
                message("请分别填写两个渠道的独立密钥")
            } else {
                try {
                    keys.save(a,b)
                    dialog.dismiss()
                    savePosition()
                    render()
                    message("已启用联网深搜")
                } catch (_: Exception) { message("无法加密保存密钥") }
            }
        }
    }

    private fun showSources(notes: JSONObject) {
        val refs = notes.getJSONArray("sources")
        val list = stack().apply { setPadding(dp(22),dp(10),dp(22),dp(16)) }
        list.addView(label(notes.getString("summary"),16))
        for (i in 0 until refs.length()) {
            val entry = refs.getJSONObject(i)
            val uri = android.net.Uri.parse(entry.getString("url"))
            val host = uri.host ?: continue
            if (uri.scheme !in listOf("https","http") || uri.userInfo != null) continue
            list.addView(action(entry.optString("title").ifBlank { host }) {
                try {
                    startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,uri)
                        .addCategory(android.content.Intent.CATEGORY_BROWSABLE))
                } catch (_: Exception) { message("无法打开外部链接") }
            })
            list.addView(label(host+"  "+entry.optString("published").take(10),13,muted))
            if (entry.optString("snippet").isNotBlank()) list.addView(label(entry.getString("snippet"),15))
        }
        AlertDialog.Builder(this).setTitle("搜索摘要与原始来源")
            .setView(ScrollView(this).apply { addView(list) }).setPositiveButton("关闭",null).show()
    }

    private fun edit(create: Boolean) {
        input(if (create) "新书页" else "编辑正文",
            if (create) "" else version.getString("text"),"保存") {
            request(if (create) "new" else "edit",JSONObject().put("text",it))
        }
    }
    private fun input(title: String, initial: String, confirm: String, done: (String)->Unit) {
        val field = EditText(this).apply {
            setText(initial)
            hint = "写下你的想法…"
            minLines = 3
            maxLines = 12
            gravity = Gravity.TOP
            setPadding(dp(22),dp(12),dp(22),dp(12))
        }
        AlertDialog.Builder(this).setTitle(title).setView(field).setNegativeButton("取消",null)
            .setPositiveButton(confirm) { _,_ -> done(field.text.toString()) }.show()
    }
    private fun switchTab(next: Tab) {
        if (busy) return
        savePosition()
        scroll = null
        original = false
        reading = false
        tab = next
        getSystemService(android.view.inputmethod.InputMethodManager::class.java)
            .hideSoftInputFromWindow(window.decorView.windowToken,0)
        render()
    }

    private fun renderTabs(root: LinearLayout) {
        val content = stack().apply { setPadding(dp(24),dp(32),dp(24),dp(26)) }
        val body = ScrollView(this).apply { addView(content) }
        root.addView(body,LinearLayout.LayoutParams(-1,0,1f))
        content.addView(label(if (tab == Tab.HOME) "Sift" else tab.title,34).apply {
            typeface = Typeface.create("serif",if (tab == Tab.HOME) Typeface.ITALIC else Typeface.BOLD)
            setPadding(0,0,0,dp(24))
        })
        fun section(title: String) {
            content.addView(label(title,14,clay).apply { setPadding(0,dp(20),0,dp(12)) })
            content.addView(rule(),-1,1)
        }
        fun row(title: String, detail: String, select: ()->Unit) {
            val line = stack(true).apply {
                setPadding(0,dp(17),0,dp(17))
                setOnClickListener { select() }
                isFocusable = true
            }
            val copy = stack()
            copy.addView(label(title,18).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END })
            if (detail.isNotBlank()) copy.addView(label(detail,14,muted).apply {
                setPadding(0,dp(5),0,0)
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            line.addView(copy,LinearLayout.LayoutParams(0,-2,1f))
            line.addView(label("  ›",23,muted))
            content.addView(line)
            content.addView(rule(),-1,1)
        }
        fun linkZhihu() = startActivity(Intent(this,ZhihuActivity::class.java))
        when (tab) {
            Tab.HOME -> {
                if (pages.length() == 0) {
                    content.addView(label("今天想读点什么？",24).apply { typeface = Typeface.SERIF })
                    content.addView(label("从一个问题开始，或写下自己的想法。",15,muted).apply {
                        setPadding(0,dp(10),0,dp(20))
                    })
                    content.addView(primary("开始搜索") { switchTab(Tab.SEARCH) })
                } else {
                    section("继续阅读")
                    val excerpt = version.getString("text").take(120).replace("\n"," ")
                    row(page.getString("title"),excerpt) { open(id) }
                }
                section("发现")
                row("知乎推荐","浏览推荐、站内搜索与原文") { linkZhihu() }
                section("我的书库")
                row("新建书页","") { edit(true) }
                if (pages.length() > 0) {
                    row("书库与探索树","共 ${pages.length()} 个书页") { library() }
                    (pages.length()-1 downTo 0).filter { it != id && !pages.getJSONObject(it).has("parent") }
                        .take(6).forEach { index ->
                            row(pages.getJSONObject(index).getString("title"),"") { open(index) }
                        }
                }
            }
            Tab.SEARCH -> {
                val field = EditText(this).apply {
                    hint = "输入你想研究的问题"
                    setText(query)
                    setSelection(text.length)
                    setTextColor(ink)
                    setHintTextColor(muted)
                    minLines = 3
                    maxLines = 6
                    gravity = Gravity.TOP
                    addTextChangedListener(object : android.text.TextWatcher {
                        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                            query = s.toString()
                        }
                        override fun afterTextChanged(s: android.text.Editable?) {}
                    })
                }
                content.addView(field)
                content.addView(primary("联网搜索") {
                    if (query.isBlank()) field.error = "请先输入问题"
                    else request("search",JSONObject().put("question",query.trim()))
                })
                if (!keys.enabled) row("配置联网与模型","开始搜索前需要配置两个渠道") { providers() }
                val history = (pages.length()-1 downTo 0).filter {
                    val item = pages.getJSONObject(it)
                    item.has("evidence") && !item.has("parent")
                }
                if (history.isNotEmpty()) section("最近搜索")
                history.take(12).forEach { index ->
                    row(pages.getJSONObject(index).getString("title"),"") { open(index) }
                }
            }
            Tab.SETTINGS -> {
                section("研究与阅读")
                row("联网与模型",if (keys.enabled) "已配置" else "配置 DeepSeek 与 OpenCode Go") { providers() }
                row("知乎账号","登录、阅读或退出知乎") { linkZhihu() }
                section("关于 Sift")
                val installed = packageManager.getPackageInfo(packageName,0).versionName
                row("检查更新","当前版本 $installed  ·  前往 GitHub Releases") { openLatestRelease() }
            }
        }
        root.addView(rule(),-1,1)
        val tabs = stack(true)
        Tab.entries.forEach { target ->
            val color = if (target == tab) clay else muted
            val item = label(target.title,13,color).apply {
                gravity = Gravity.CENTER
                setPadding(0,dp(10),0,dp(10))
                isSelected = target == tab
                isFocusable = true
                setCompoundDrawablesWithIntrinsicBounds(0,target.icon,0,0)
                compoundDrawableTintList = android.content.res.ColorStateList.valueOf(color)
                compoundDrawablePadding = dp(4)
                setOnClickListener { if (target != tab) switchTab(target) }
            }
            tabs.addView(item,LinearLayout.LayoutParams(0,-2,1f))
        }
        root.addView(tabs)
        setContentView(root)
    }

    private fun primary(title: String, select: ()->Unit) = action(title,select).apply {
        setTextColor(Color.WHITE)
        background = android.graphics.drawable.GradientDrawable().also {
            it.cornerRadius = dp(10).toFloat()
            it.setColor(clay)
        }
    }

    private fun openLatestRelease() {
        val url = "https://github.com/codezyu/sift/releases/latest"
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE))
        } catch (_: android.content.ActivityNotFoundException) {
            AlertDialog.Builder(this).setTitle("未找到可打开链接的应用")
                .setMessage(url).setPositiveButton("复制链接") { _, _ ->
                    getSystemService(android.content.ClipboardManager::class.java)
                        .setPrimaryClip(android.content.ClipData.newPlainText("Sift Release", url))
                }.setNegativeButton("关闭",null).show()
        }
    }

    private fun menu() {
        AlertDialog.Builder(this).setItems(arrayOf("新建书页","查看原始版本","版本历史","书库与探索树","知乎 · 登录与阅读")) { _,i ->
            when (i) {
                0 -> edit(true)
                1 -> { savePosition(); original = true; render() }
                2 -> {
                    val versions = page.getJSONArray("versions")
                    val items = Array(versions.length()) { "第 ${it+1} 版" }
                    AlertDialog.Builder(this).setTitle("版本历史").setItems(items) { _,v ->
                        AlertDialog.Builder(this).setTitle(items[v]).setMessage(versions.getJSONObject(v).getString("text"))
                            .setPositiveButton("关闭",null).show()
                    }.show()
                }
                4 -> startActivity(Intent(this,ZhihuActivity::class.java))
                else -> library()
            }
        }.show()
    }
    private fun library() {
        val children = (0 until pages.length()).groupBy { pages.getJSONObject(it).optInt("parent",-1) }
        val pending = java.util.ArrayDeque<Pair<Int,Int>>()
        val order = mutableListOf<Int>()
        val labels = mutableListOf<String>()
        children[-1]?.forEach { pending.push(it to 0) }
        while (!pending.isEmpty()) {
            val (i,level) = pending.pop()
            order.add(i)
            labels.add("  ".repeat(minOf(level,8)) + (if (level > 0) "└ " else "") +
                pages.getJSONObject(i).getString("title") + (if (i == id) "  · 当前" else ""))
            children[i]?.forEach { pending.push(it to level+1) }
        }
        AlertDialog.Builder(this).setTitle("书库与探索树").setItems(labels.toTypedArray()) { _,n ->
            open(order[n])
        }.setPositiveButton("新建书页") { _,_ -> edit(true) }.show()
    }
}
