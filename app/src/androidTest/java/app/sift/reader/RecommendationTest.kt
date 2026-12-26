package app.sift.reader

import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Test
import kotlinx.coroutines.*

class RecommendationTest {
    @Test fun queuedIsNotShownAndDisplayedItemsStayOutAcrossRestarts() {
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        val name="feed-test-"+java.util.UUID.randomUUID()+".db"
        val first=FeedEntry(zhihu=card("1"))
        val second=FeedEntry(zhihu=card("2"))
        val alias=FeedEntry(web=JSONObject().put("title","文章").put("url","https://zhuanlan.zhihu.com/p/1?utm_source=test"))
        try {
            FeedQueue(ctx,name).use { queue ->
                queue.append(ZHIHU,0,listOf(first,second))
                queue.append(TOPICS,0,listOf(alias))
                check(queue.pending(ZHIHU,0,emptySet(),false).size==2)
                queue.consume(listOf(first.key))
            }
            FeedQueue(ctx,name).use { queue ->
                queue.append(ZHIHU,0,listOf(first,second,FeedEntry(zhihu=card("3"))))
                queue.append(TOPICS,0,listOf(alias))
                check(queue.pending(ZHIHU,0,emptySet(),false).map { it.key }==listOf(second.key,card("3").key))
                check(queue.pending(TOPICS,0,emptySet(),false).isEmpty())
                check(queue.known(TOPICS,1,alias.key))
            }
        } finally { ctx.deleteDatabase(name) }
    }

    private fun card(id:String) = ZhihuCard("article",id,"标题$id","作者","摘录",null,"",1)
    @Test fun unreadableDetailsAreExcluded() = runBlocking {
        val result = runCatching { readableCard(card("1")) { throw ReaderError("403") } }
        check(result.isFailure)
        val good = readableCard(card("2")) { JSONObject("""{"id":"2","content":"<p>全文</p>"}""") }
        check(good.article?.getString("text")=="全文")
        check(FeedEntry.decode(good.json()).zhihu?.key==good.key)
    }

    @Test fun adsOnlyAffectZhihu() {
        val zh=listOf("1","2").map { FeedEntry(zhihu=card(it)) }
        val ranked=rankZhihu(zh,"""[{"id":"zhihu:article:1","ad":true,"summary":"介绍产品"}]""")
        val reply=JSONObject("""{"annotations":[{"url_citation":{"url":"https://example.org/p","title":"主题"}}]}""")
        reply.put("content","""[{"url":"https://example.org/p","summary":"原始实验比较了不同方法的结果。","evidence":"研究采用两组不同的对照样本"}]""")
        val web=topicItems(reply).map { it.entry }
        check(mixedFeed(ranked,web,false).last().ad)
        val filtered=mixedFeed(ranked,web+web,true)
        check(filtered.none { it.ad } && filtered.size==2 && filtered.contains(web.single()))
        check(rankZhihu(zh,"模型返回格式错误")==zh)
    }

    private fun searchResult(content:String)=JSONObject("""{"server_tool_calls":[{"calls":[
        {"type":"deepseek_web_search","status":"completed","sources":[
            {"title":"今日行业快讯","url":"https://example.org/brief"},
            {"title":"存储引擎实测","url":"https://example.org/test?utm_source=web","published_at":"2022-02-01"},
            {"title":"转载消息","url":"https://example.org/copy"}]},
        {"type":"deepseek_web_search","status":"failed","sources":[
            {"title":"失败的检索","url":"https://example.org/fail"}]}]}]}""").put("content",content)

    @Test fun searchCandidatesNeverFillAnEmptyOrMalformedShortlist() {
        for (raw in listOf("[]","格式错误","", """[{"url":"https://example.org/brief"}]""")) {
            check(topicItems(searchResult(raw)).isEmpty())
        }
    }

    @Test fun onlySelectedSourcesWithSpecificEvidenceAreFetched()=runBlocking {
        val reply=searchResult("""[
            {"url":"https://example.org/fail","summary":"方法和过程","evidence":"给出了两组具体的数据"},
            {"url":"https://example.org/test","summary":"同样的写入规模下，批量提交减少了同步次数。","evidence":"批量提交减少了同步次数"},
            {"url":"https://example.org/test#part","summary":"重复的来源","evidence":"批量提交减少了同步次数"},
            {"url":"https://example.org/copy","summary":"转载消息。","evidence":"标题换了一种标点"}
        ]""")
        val loaded=mutableListOf<String>()
        val result=readableTopics(topicItems(reply)) { source ->
            loaded.add(source.getString("url"))
            JSONObject().put("text","在相同负载下，批量提交，减少了\n同步次数。")
        }
        check(loaded==listOf("https://example.org/test?utm_source=web"))
        check(result.single().title=="存储引擎实测")
        check(result.single().summary.startsWith("同样的写入规模下"))
    }

    @Test fun unsupportedClaimsNeverFallBackToSearchSnippets()=runBlocking {
        val response=searchResult("""[{"url":"https://example.org/test","summary":"性能翻倍","evidence":"吞吐量由每秒一百提高到两百"}]""")
        val items=topicItems(response)
        check(items.size==1)
        check(readableTopics(items) { JSONObject().put("text","本站今日正式发布新版，敬请期待。") }.isEmpty())
    }

    @Test fun userTasksRunBeforeWaitingRefreshes() = runBlocking {
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        val original=TaskCapacity.limit(ctx)
        val order=mutableListOf<Int>()
        try {
            TaskCapacity.configure(ctx,1)
            val gate=CompletableDeferred<Unit>()
            val leader=launch(start=CoroutineStart.UNDISPATCHED) { TaskCapacity.run(ctx) { gate.await() } }
            val background=launch(start=CoroutineStart.UNDISPATCHED) { TaskCapacity.run(ctx,true) { order.add(2) } }
            val user=launch(start=CoroutineStart.UNDISPATCHED) { TaskCapacity.run(ctx) { order.add(1) } }
            gate.complete(Unit)
            withTimeout(3000) { joinAll(leader,user,background) }
            check(order==listOf(1,2))
        } finally { TaskCapacity.configure(ctx,original) }
    }
}
