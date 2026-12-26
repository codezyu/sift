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
        val web=topicItems(JSONObject("""{"content":"[]","annotations":[{"url_citation":{"url":"https://example.org/p","title":"主题"}}]}"""))
        check(mixedFeed(ranked,web,false).last().ad)
        val filtered=mixedFeed(ranked,web+web,true)
        check(filtered.none { it.ad } && filtered.size==2 && filtered.contains(web.single()))
        check(rankZhihu(zh,"模型返回格式错误")==zh)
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
