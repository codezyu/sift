package app.sift.reader

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Test

class WebSourceTest {
    private val link="https://news.gmw.cn/2026-12/26/content_39176108.htm"
    private val entry=JSONObject().put("url",link).put("title","主题文章").put("snippet","只有搜索摘录")
    private val first="正文首段。".repeat(16)
    private val last="末段原文。".repeat(13)
    private val html="""<div id="articleBox" class="con-text"><div id="article_inbox">
        <div class="u-mainText"><!--enpproperty <title>元数据</title> /enpproperty-->
        <!--enpcontent--><p style="text-indent: 2em;">$first</p><p><strong>分节</strong></p><p>$last</p>
        <div class="m-zbTool liability"><span>责编信息</span></div></div>
        <div class="u-moreText">阅读剩余全文</div></div></div><p>推荐列表</p>"""

    @Test fun gmwBodyWithoutEditorOrRecommendations() {
        val article=WebSource.extract(html,link,"主题文章")
        check(article.getString("text")=="$first\n\n**分节**\n\n$last")
        check(article.getJSONObject("origin").getString("key")=="web:$link")
    }

    private fun response(req:Request,location:String?=null):Response {
        val builder=Response.Builder().request(req).protocol(Protocol.HTTP_1_1).message("fixture")
        return if (location==null) builder.code(200)
            .body(("<meta charset=gbk>"+html).toByteArray(charset("GBK")).toResponseBody("text/html".toMediaType())).build()
        else builder.code(302).header("Location",location).body("".toResponseBody()).build()
    }

    @Test fun redirectsPreserveIdentityAndDetectHtmlEncoding() {
        val urls=mutableListOf<String>()
        val article=WebSource.load(entry) { req ->
            urls.add(req.url.toString())
            response(req,if (urls.size==1) "/new/page.htm" else null)
        }
        check(urls==listOf(link,"https://news.gmw.cn/new/page.htm"))
        check(article.getString("text").endsWith(last))
        check(article.getJSONObject("origin").getString("url")==link)
    }

    @Test fun invalidRedirectsDoNotSendASecondRequest() {
        for (next in listOf(link,"http://example.org/page","https://127.0.0.1/","https://user:pass@example.org/")) {
            var count=0
            val failure=runCatching { WebSource.load(entry) { count++; response(it,next) } }.exceptionOrNull()
            check(failure is ReaderError && count==1)
        }
    }

    @Test fun paragraphsWithoutSemanticContainerAndLinkLists() {
        val doc="<nav>菜单</nav><div><p>$first</p><p>$last</p></div><footer>页脚</footer>"
        check(WebSource.extract(doc,link,"").getString("text")=="$first\n\n$last")
        val list="<main><a href='/'>$first$last</a></main>"
        check(runCatching { WebSource.extract(list,link,"") }.isFailure)
    }

    @Test fun upgradeDropsOnlyUnscreenedTopicCache() {
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        FeedQueue(ctx,null).use { queue ->
            queue.append(TOPICS,0,listOf(FeedEntry(web=entry)))
            queue.consume(listOf("web:https://example.org/seen"))
            queue.append("topicLinks",1,listOf(FeedEntry(web=entry)))
            val native=FeedEntry(zhihu=ZhihuCard("article","8","保留","作者","摘要",null,"",0))
            queue.append(ZHIHU,1,listOf(native))
            queue.onUpgrade(queue.writableDatabase,2,3)
            check(queue.pending(TOPICS,0,emptySet(),false).isEmpty())
            check(queue.pending("topicLinks",1,emptySet(),false).isEmpty())
            check(queue.pending(ZHIHU,1,emptySet(),false).single().key==native.key)
            check(queue.known(TOPICS,0,"web:https://example.org/seen"))
        }
    }

    @Test fun onlyReadableTopicsEnterQueueAndOpenWithoutRefetching() = runBlocking {
        val good=FeedEntry(web=entry,summary="模型摘要")
        val failed=FeedEntry(web=JSONObject().put("url","https://example.org/no-body").put("title","失败"))
        val cards=readableTopics(listOf(TopicPick(failed,"无法提取"),TopicPick(good,"正文首段分节末段原文"))) { item ->
            if (item!==entry) throw ReaderError("不可读")
            WebSource.extract(html,link,item.getString("title"))
        }
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        FeedQueue(ctx,null).use { queue ->
            queue.append(TOPICS,0,cards)
            val ready=queue.pending(TOPICS,0,emptySet(),false).single()
            check(ready.key==good.key && ready.summary==good.summary)
            check(ready.article!!.getString("text")=="$first\n\n**分节**\n\n$last")
            queue.consume(listOf(ready.key))
            check(queue.pending(TOPICS,0,emptySet(),false).isEmpty())
        }
    }
}
