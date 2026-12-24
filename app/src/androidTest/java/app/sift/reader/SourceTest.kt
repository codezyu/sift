package app.sift.reader

import androidx.test.platform.app.InstrumentationRegistry
import app.sift.bridge.dispatch
import org.json.JSONObject
import org.junit.Test
import java.io.File

class SourceTest {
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
