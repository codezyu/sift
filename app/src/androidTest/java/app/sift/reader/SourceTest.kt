package app.sift.reader

import androidx.test.platform.app.InstrumentationRegistry
import app.sift.bridge.dispatch
import org.json.JSONObject
import org.junit.Test
import java.io.File

class SourceTest {
    @Test fun commentsUseOneCompleteRequest() {
        var calls=0
        val rows=List(25) { JSONObject().put("author","private").put("text","字".repeat(600)+"结尾 $it") }
        summarizeBatch("标题",rows,"归纳") { role,payload,_ ->
            calls++
            check(role==Role.COMMENTS)
            val user=JSONObject(payload.getJSONArray("messages").getJSONObject(1).getString("content"))
            val comments=user.getJSONArray("comments")
            check(comments.length()==rows.size && !user.toString().contains("private"))
            for (n in rows.indices) check(comments.getJSONObject(n).getString("text")==rows[n].getString("text"))
            JSONObject().put("content","摘要")
        }
        check(calls==1)
    }

    @Test fun officialPageShowsOnlyMatchingVisibleBody() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val result = java.util.concurrent.CompletableFuture<String>()
        val url = "https://www.zhihu.com/question/123/answer/456"
        instrumentation.runOnMainSync {
            val web = android.webkit.WebView(instrumentation.targetContext)
            web.settings.javaScriptEnabled = true
            web.webViewClient = object : android.webkit.WebViewClient() {
                override fun onPageFinished(view:android.webkit.WebView, loaded:String) {
                    web.measure(1080 or android.view.View.MeasureSpec.EXACTLY,1800 or android.view.View.MeasureSpec.EXACTLY)
                    web.layout(0,0,1080,1800)
                    web.evaluateJavascript(visibleArticleScript(url)) {
                        result.complete(it)
                        web.post { web.destroy() }
                    }
                }
            }
            val html = """<div class="AnswerItem"><meta itemprop="url" content="$url">
                <div class="RichContent-inner"><p>visible-text</p><p hidden>hidden-text</p></div></div>
                <div class="AnswerItem"><meta itemprop="url" content="https://www.zhihu.com/question/123/answer/999">
                <div class="RichContent-inner">wrong-answer</div></div>"""
            web.loadDataWithBaseURL(url,html,"text/html","UTF-8",null)
        }
        val html = result.get(12,java.util.concurrent.TimeUnit.SECONDS)
        check("visible-text" in html && "hidden-text" !in html && "wrong-answer" !in html)
    }

    @Test fun noscriptImagePreservedWithoutDuplication() {
        val obj = JSONObject("""{"type":"article","title":"图片","id":12}""")
        val card = ZhihuFeed.cards(JSONObject().put("data",org.json.JSONArray().put(obj))).single()
        val fallback = "<noscript><img data-thumbnail='https://pic.zhimg.com/small.jpg'></noscript>"
        obj.put("content","<p>段落</p>"+fallback+"<img data-actualsrc='https://pic.zhimg.com/big.jpg'><p>段落</p>"+fallback)
        val origin = ZhihuFeed.article(card,obj).getJSONObject("origin")
        check(origin.getJSONArray("images").length()==2)
        check(origin.getJSONArray("alternatives").getJSONArray(0).getString(0).endsWith("small.jpg"))
    }

    @Test fun distinguishDetailLimitAndFullFeedBody() {
        val target = JSONObject("""{"type":"article","id":34,"title":"文章","excerpt":"摘要","content":"<p>摘要与全文</p>","is_truncated":false}""")
        fun card() = ZhihuFeed.cards(JSONObject().put("data",org.json.JSONArray().put(target))).single()
        check(card().supplied != null)
        target.put("is_truncated",true)
        check(card().supplied == null)
        check(ZhihuSite.denial("""{"error":{"message":"请完成验证"}}""") is LoginNeeded)
        check(ZhihuSite.denial("""{"error":{"message":"无权访问"}}""") is ReaderError)
        check(ZhihuSite.denial("") is ReaderError)
    }

    @Test fun lazyImagesAndCover() {
        val target = JSONObject("""{"type":"article","title":"图文","id":98,
            "content":"<p>前文</p><img data-original-token='v2-123abc'><p>后文</p><img data-src='//pic2.zhimg.com/large.jpg' src='data:image/png,placeholder'>"}""")
        val card = ZhihuFeed.cards(JSONObject().put("data",org.json.JSONArray().put(target))).single()
        check(card.thumbnail == "https://pic1.zhimg.com/v2-123abc")
        val result = ZhihuFeed.article(card,target)
        val text = result.getString("text")
        check(text.indexOf("〔图 1〕") in 1 until text.indexOf("后文"))
        check(result.getJSONObject("origin").getJSONArray("images").getString(1)=="https://pic2.zhimg.com/large.jpg")
        check(ZhihuFeed.image("https://pic.zhimg.com.example.org/image")==null)
    }
    @Test fun routingAndLegacy() {
        val data = JSONObject().put("search","old").put("analysis","go")
        val search = KeyPool(data,Service.SEARCH)
        check(search.resolve(Role.SEARCH)=="old")
        search.add("secondary","new")
        search.policy(null)
        val first = search.resolve(Role.SEARCH)
        check(KeyPool(data,Service.SEARCH).resolve(Role.SEARCH)!=first)
        search.pin(Role.RESEARCH,"secondary")
        check(search.resolve(Role.RESEARCH)=="new")
        search.remove("secondary")
        check(search.resolve(Role.RESEARCH)=="old")
        check(KeyPool(data,Service.ANALYSIS).resolve(Role.MERGE)=="go")
        check(runCatching { search.resolve(Role.MERGE) }.isFailure)
    }

    @Test fun cardToTreeAndReopen() {
        val item = """{"type":"answer","id":123,"question":{"id":456,"title":"<em>问题</em>"},"excerpt":"摘录","author":{"name":"作者"}}"""
        val cards = ZhihuFeed.cards(JSONObject("""{"data":[{"target":$item},{"object":$item}]}"""))
        val card = cards.single()
        check(card.title=="问题")
        val detail = JSONObject(item).put("content","<p>完整正文</p><img src='https://pic.zhimg.com/sample.jpg'><p>原文第二段</p>")
        val data = ZhihuFeed.article(card,detail).put("op","import")
        check(data.getJSONObject("origin").getJSONArray("images").length()==1)
        check(runCatching { ZhihuFeed.article(card,JSONObject(item)) }.isFailure)
        val file = File.createTempFile("tree",".db",InstrumentationRegistry.getInstrumentation().targetContext.cacheDir)
        fun commit(req:JSONObject,n:Int) = JSONObject(dispatch(file.path,req.put("epoch",n).toString()))
        try {
            val first = commit(data,0)
            val root = first.getJSONArray("pages").getJSONObject(0)
            check(root.getString("original").contains("完整正文") && !root.has("parent"))
            val client = ResearchClient(file.path) { role, payload, _ ->
                check(role==Role.RESEARCH && payload.toString().contains("完整正文"))
                JSONObject("""{"content":"研究结果","server_tool_calls":[{"calls":[{"type":"deepseek_web_search","action":{"type":"search"},"status":"completed","sources":[{"url":"https://example.org"}]}]}]}""")
            }
            val result = client.execute(JSONObject("""{"op":"research","start":0,"end":4,"epoch":1,"searchOnly":true}""")) {}
            check(result.getJSONArray("pages").getJSONObject(1).getInt("parent")==0)
            val reopened = commit(data,2)
            check(reopened.getInt("current")==0 && reopened.getJSONArray("pages").length()==2)
        } finally { file.delete() }
    }
}
