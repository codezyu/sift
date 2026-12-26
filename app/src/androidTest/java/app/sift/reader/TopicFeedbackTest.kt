package app.sift.reader

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Test
import java.util.UUID

class TopicFeedbackTest {
    private fun withStore(test:suspend (TopicFeedback)->Unit) {
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        val name="topic-test-"+UUID.randomUUID()
        try {
            val prefs=ctx.getSharedPreferences(name,Context.MODE_PRIVATE)
            runBlocking { test(TopicFeedback(prefs,"按主题联网检索")) }
        } finally { ctx.deleteSharedPreferences(name) }
    }
    private fun entry(id:Int)=FeedEntry(web=JSONObject()
        .put("url","https://example.org/article/$id?private=query")
        .put("title","文章$id"),summary="摘要$id",article=JSONObject().put("text","正文不发给优化模型"))

    private fun reply(text:String)=JSONObject().put("content",JSONObject().put("prompt",text).toString())

    @Test fun mergedBatchUsesAnalysisAndNextSearchUsesUpdatedInstructions()=withStore { store ->
        store.manual("只看技术文章")
        store.record(entry(1),"好")
        store.record(entry(2),"差")
        store.record(entry(2),"内容太浅")
        var calls=0
        store.optimize { request ->
            calls++
            val data=request.toString()
            check(request.getString("currentPrompt")=="只看技术文章")
            check(request.getJSONArray("feedback").length()==2)
            check("内容太浅" in data && "差" !in data && "好" in data)
            check("private=query" !in data && "正文不发给" !in data)
            val analysis=feedPayload(Role.FEEDBACK,"优化",data)
            check(Role.FEEDBACK.service==Service.ANALYSIS && !analysis.has("tools"))
            reply("优先有实验数据的技术文章")
        }
        store.optimize { error("Already processed") }
        check(calls==1 && store.pending==null)
        val topics="数据库\n操作系统"
        val search=topicPayload(store.prompt,topics)
        val messages=search.getJSONArray("messages")
        check(Role.TOPICS.service==Service.SEARCH && search.has("tools"))
        val instructions=messages.getJSONObject(0).getString("content")
        check(instructions.startsWith("优先有实验数据的技术文章"))
        check("深度优先" in instructions && "独家材料" in instructions && "evidence" in instructions)
        check("不设发表时间下限" in instructions && "grade" in instructions && "候补" in instructions)
        check(messages.getJSONObject(1).getString("content").endsWith(topics))
        check("内容太浅" !in search.toString())
        store.undo()
        check(store.prompt=="只看技术文章" && store.previous==null)
    }

    @Test fun lateReplyCannotOverwriteManualEditsOrConsumeNewRatings()=withStore { store ->
        store.record(entry(1),"好")
        store.optimize {
            store.record(entry(2),"内容重复")
            reply("迟到的建议")
        }
        check(store.prompt=="按主题联网检索" && store.pending!=null)
        val conflict=runCatching {
            store.optimize { request ->
                check(request.getJSONArray("feedback").length()==2)
                store.manual("用户手动修改")
                reply("旧的模型结果")
            }
        }.exceptionOrNull()
        check(conflict is ReaderError && store.pending!=null)
        check(store.prompt=="用户手动修改" && store.previous==null)
        store.optimize {
            check(it.getString("currentPrompt")=="用户手动修改")
            reply("根据手动修改重新优化")
        }
        store.undo()
        check(store.prompt=="用户手动修改" && store.pending==null)
    }

    @Test fun malformedAnswerRetainsRatingsForRetryAndUndoRestoresDefault()=withStore { store ->
        store.record(entry(1),"信息过时")
        check(runCatching { store.optimize { reply("") } }.isFailure)
        check(store.prompt=="按主题联网检索" && store.pending!=null)
        store.optimize { reply("优先近期来源") }
        check(store.prompt=="优先近期来源" && store.pending==null)
        store.undo()
        check(store.prompt=="按主题联网检索")
    }

    @Test fun priorityComesFromModelButLinksMustBeActualSources() {
        val response=JSONObject("""{"annotations":[
            {"url_citation":{"url":"https://example.org/1","title":"第一条"}},
            {"url_citation":{"url":"https://example.org/2","title":"第二条"}}]}""")
        response.put("content","""[{"url":"https://fake.org","summary":"虚构","evidence":"没有真实来源的虚构文字"},
            {"url":"https://example.org/2","summary":"推荐","evidence":"这段材料来自第二篇文章"},
            {"url":"https://example.org/1","summary":"其次","evidence":"这段材料来自第一篇文章"}]""")
        check(topicItems(response).map { it.entry.title }==listOf("第二条","第一条"))
    }
}
