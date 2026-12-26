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

    @Test fun unmatchedEvidenceDemotesButKeepsActualBody()=runBlocking {
        val reply=searchResult("""[
            {"url":"https://example.org/test","grade":"S","summary":"性能翻倍","evidence":"吞吐量由每秒一百提高到两百"},
            {"url":"https://example.org/copy","grade":"A","summary":"实测观察了不同负载","evidence":"在不同负载下实测"},
            {"url":"https://example.org/brief","grade":"B","summary":"新的实验结果"}
        ]""")
        val body="在不同负载下实测，结果受缓存策略影响。"
        val result=readableTopics(topicItems(reply)) { JSONObject().put("text",body) }
        check(result.map { it.grade }==listOf(TopicGrade.A,TopicGrade.S,TopicGrade.B))
        check(result[0].summary.isNotBlank())
        for (entry in result.drop(1)) {
            check(entry.summary.isEmpty() && entry.description==body)
            check(FeedEntry.decode(entry.json()).description==body)
        }
    }

    @Test fun lowQualityIsDroppedBeforeLoadingAndGoodArticlesSurviveMissingQuotes()=runBlocking {
        val reply=searchResult("""[
            {"url":"https://example.org/brief","grade":"c","summary":"快讯","evidence":"有摘录也不推荐"},
            {"url":"https://example.org/copy","grade":"B","summary":"具体新事实","evidence":"报道中新披露的统计结果"},
            {"url":"https://example.org/test","grade":"S","summary":"存储引擎实测","evidence":"存储引擎实测"}
        ]""")
        val picks=topicItems(reply)
        check(picks.map { it.entry.grade }==listOf(TopicGrade.S,TopicGrade.B))
        val items=readableTopics(picks) { JSONObject().put("text","报道中新披露的统计结果以及相应对照。") }
        check(items.first().grade==TopicGrade.S && items.first().summary.isEmpty())
        check(items.last().grade==TopicGrade.B && items.last().summary.isNotEmpty())
        check(readableTopics(picks) { throw ReaderError("无法读取") }.isEmpty())
    }

    private fun topic(id:Int,grade:TopicGrade)=FeedEntry(
        web=JSONObject().put("title","文章$id").put("url","https://example.org/$id"),
        grade=grade,summary="摘要$id")

    @Test fun newsOnlyFillsRemainingSlotsAfterMixing() {
        val zh=List(6) { FeedEntry(zhihu=card(it.toString())) }
        val news=topic(1,TopicGrade.B)
        val web=listOf(news,topic(2,TopicGrade.C),topic(3,TopicGrade.A),topic(4,TopicGrade.S))
        val mixed=mixedFeed(zh,web,false)
        check(mixed.size==9 && mixed.last()==news)
        check(mixed.take(FEED_BATCH).none { it.grade==TopicGrade.B })
        check(mixedFeed(zh.take(5),web,false).take(FEED_BATCH).last()==news)
        check(mixedFeed(emptyList(),listOf(news),false).single()==news)
    }

    @Test fun priorityIsAppliedAcrossBatchesBeforeLimitAndSurvivesRestart() {
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        val name="rank-"+java.util.UUID.randomUUID()+".db"
        val best=topic(100,TopicGrade.S)
        val regular=topic(101,TopicGrade.A)
        val missing=topic(102,TopicGrade.S).copy(summary="")
        try {
            FeedQueue(ctx,name).use { queue ->
                queue.append(TOPICS,1,List(12) { topic(it,TopicGrade.B) })
                check(queue.needsTopicRefill(1,emptySet(),1))
                queue.append(TOPICS,1,listOf(regular,missing,topic(103,TopicGrade.C)))
                queue.append(TOPICS,1,listOf(best))
            }
            FeedQueue(ctx,name).use { queue ->
                val entries=queue.pending(TOPICS,1,emptySet(),false)
                check(entries.take(3).map { it.key }==listOf(best.key,regular.key,missing.key))
                check(entries.drop(3).all { it.grade==TopicGrade.B })
                check(!queue.known(TOPICS,1,topic(103,TopicGrade.C).key))
                check(!queue.needsTopicRefill(1,emptySet(),3))
                check(queue.needsTopicRefill(1,setOf(regular.key),3))
                queue.consume(listOf(best.key))
                check(queue.needsTopicRefill(1,emptySet(),3))
                check(queue.pending(TOPICS,1,emptySet(),false).first().key==regular.key)
            }
        } finally { ctx.deleteDatabase(name) }
    }

    @Test fun previousQueueKeepsExistingRecommendationsAndHistory() {
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        val name="upgrade-"+java.util.UUID.randomUUID()+".db"
        val item=topic(10,TopicGrade.A)
        try {
            ctx.openOrCreateDatabase(name,0,null).use { db ->
                db.execSQL("CREATE TABLE pending(seq INTEGER PRIMARY KEY,source TEXT,rev INTEGER,k TEXT,payload TEXT,ad INTEGER,UNIQUE(source,rev,k))")
                db.execSQL("CREATE TABLE shown(k TEXT PRIMARY KEY)")
                db.execSQL("INSERT INTO shown VALUES('seen')")
                val old=item.json().apply { remove("grade") }
                db.execSQL("INSERT INTO pending(source,rev,k,payload,ad) VALUES(?,?,?,?,0)",arrayOf(TOPICS,5,item.key,old.toString()))
                db.version=3
            }
            FeedQueue(ctx,name).use { queue ->
                queue.append(TOPICS,5,listOf(topic(11,TopicGrade.S)))
                val result=queue.pending(TOPICS,5,emptySet(),false)
                check(result.map { it.grade }==listOf(TopicGrade.S,TopicGrade.A))
                check(result.last().key==item.key && queue.known(TOPICS,5,"seen"))
            }
        } finally { ctx.deleteDatabase(name) }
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
