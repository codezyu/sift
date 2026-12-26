package app.sift.reader

import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Test
import kotlinx.coroutines.async

class ReadingTest {
    @Test fun librarySearchKeepsRootOrderAndUsesOnlyCurrentVersion()=kotlinx.coroutines.runBlocking {
        val pages=org.json.JSONArray("""[
            {"title":"潮汐","tags":["物理"],"versions":[{"text":"旧稿"},{"text":"月球"}],"head":1},
            {"parent":0},{"parent":1},{"parent":0,"summary":true},
            {"title":"Rust","versions":[{"text":"所有权"}],"head":0}
        ]""")
        val index=LibraryIndex(pages)
        check(index.filter("",null).map { it.index }==listOf(4,0))
        check(index.filter("rust","").single().index==4)
        check(index.filter("#物理",null).single().questions==2)
        check(index.filter("月球","物理").single().index==0)
        check(index.filter("旧稿",null).isEmpty())
        check(index.filter("Rust","物理").isEmpty())
    }

    @Test fun independentPendingQuestionsKeepTheOriginalOffsets() {
        val body="甲段。\n\n乙段。"
        fun task(start:Int,title:String)=JSONObject().put("focusStart",start)
            .put("quote",body.substring(start,start+1)).put("question",title).put("status","正在思考…")
        val notes=ReadingNotes(body,listOf(-2 to task(0,"甲问"),-3 to task(5,"乙问")),1f)
        val shown=notes.display.toString()
        check(shown.indexOf("甲问") in 0 until shown.indexOf("乙段"))
        check(notes.childAt(shown.indexOf("甲问")) == -2)
        check(notes.childAt(shown.indexOf("乙问")) == -3)
        check(notes.sourceOffset(shown.indexOf("乙段"))==5)
        check(notes.displayOffset(5)==shown.indexOf("乙段"))
        check(notes.answerRange(shown.indexOf("甲问"),shown.indexOf("甲问")+2)==null)
    }

    @Test fun differentSelectionsKeepTheirOwnNotes() {
        val pages=org.json.JSONArray("""[{"title":"起点","versions":[{}],"head":0},
            {"parent":0,"title":"第一问","quote":"甲","focusStart":0,"askedAt":10},
            {"parent":0,"title":"第二问","quote":"乙","focusStart":1,"askedAt":20},
            {"parent":0,"title":"第三问","quote":"甲","focusStart":0,"askedAt":30},
            {"parent":3,"title":"追问","quote":"丙","askedAt":40}]""")
        check(ReadingNotes.visibleBranches(pages,0,-1).map { it.first }==listOf(2,3))
        check(Journey.path(pages,4)==listOf(0,3,4))
        check(Journey.locate("新版原句",0,"原句")==2)
        check(Journey.locate("原句、原句",2,"原句")==null)
        check(Journey.answer("长".repeat(158)+"。"+"续".repeat(80)).endsWith("。"))
    }

    @Test fun onlyNewestUnadoptedNoteStaysVisible() {
        val pages = org.json.JSONArray("""[{"versions":[{}],"head":0},{"parent":0,"askedAt":22},{"parent":0,"askedAt":10}]""")
        check(ReadingNotes.visibleBranches(pages,0,-1).single().first==1)
        pages.getJSONObject(0).put("hideNotesThrough",23)
        check(ReadingNotes.visibleBranches(pages,0,-1).isEmpty())
        check(pages.length()==3)
    }

    @Test fun directAnswerUsesCustomPromptAndNoSearchTool() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file=java.io.File.createTempFile("direct",".db",context.cacheDir)
        try {
            val args=JSONObject("""{"op":"search","epoch":0,"question":"问题","direct":true,"prompts":{"direct":"按步骤回答"}}""")
            val result=ResearchClient(file.path) { role,payload,_ ->
                check(role==Role.DIRECT && !payload.has("tools"))
                check(payload.getJSONArray("messages").getJSONObject(0).getString("content").contains("按步骤回答"))
                JSONObject().put("content","回答")
            }.execute(args) {}
            val answer=result.getJSONArray("pages").getJSONObject(0)
            check(answer.getBoolean("direct") && !answer.has("evidence"))
        } finally { file.delete() }
    }

    @Test fun replacementHasLocalDiffAndSource() {
        val child=JSONObject("""{"question":"补充","quote":"原句"}""")
        val source=JSONObject("""{"start":0,"length":5,"page":1}""")
        val notes=ReadingNotes("一句新话。",listOf(1 to child),1f,source)
        notes.markChanges("一句旧话。",0,5)
        val changes=notes.display.getSpans(0,5,android.text.style.BackgroundColorSpan::class.java)
        check(changes.size==1 && notes.display.getSpanStart(changes[0])==2 && notes.display.getSpanEnd(changes[0])==3)
        check(notes.childAt(notes.display.toString().indexOf("已融合"))==-1)
    }

    @Test fun capacityCanChangeWhileBusy() = kotlinx.coroutines.runBlocking {
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        val original=TaskCapacity.limit(ctx)
        try {
            TaskCapacity.configure(ctx,1)
            TaskCapacity.run(ctx) {
                val queued=async(start=kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                    TaskCapacity.run(ctx) { 42 }
                }
                check(!queued.isCompleted)
                TaskCapacity.configure(ctx,2)
                check(kotlinx.coroutines.withTimeout(3000) { queued.await() } == 42)
            }
        } finally { TaskCapacity.configure(ctx,original) }
    }

    @Test fun sharedAnchorsPreserveEverySourcePosition() {
        val body="第一段\n\n第二段📚\n\n末尾"
        fun waiting(quote:String)=JSONObject().put("quote",quote).put("status","正在思考…")
        val notes=ReadingNotes(body,listOf(-2 to waiting("第一个词"),-3 to waiting("一"),-4 to waiting("第一段"),-5 to waiting("📚")),1f)
        val text=notes.display.toString()
        var original=0
        for (i in text.indices) {
            check(notes.sourceOffset(i)==original)
            if (notes.childAt(i)==null) {
                check(text[i]==body[original])
                original++
            }
        }
        check(original==body.length)
        for (i in 0..body.length) check(notes.sourceOffset(notes.displayOffset(i))==i)
        check(notes.sourceOffset(text.length)==body.length)
    }

    @Test fun inlineAnswersDoNotChangeSelection() {
        val text = "前言📚内容。\n\n下一段。"
        val question = JSONObject("""{"focusStart":4,"quote":"内容","question":"解释含义","head":0,"versions":[{"text":"我的回答"}]}""")
        val notes = ReadingNotes(text,listOf(7 to question),1f)
        val visible = notes.display.toString()
        val answer = visible.indexOf("我的回答")
        check(answer in 1 until visible.indexOf("下一段"))
        check(notes.childAt(answer)==7)
        check(notes.answerRange(answer,answer+2)==Triple(7,0,2))
        check(notes.answerRange(0,answer+1)==null)
        check(notes.sourceOffset(visible.indexOf("下一段"))==text.indexOf("下一段"))
        check(notes.sourceOffset(visible.length)==text.length)
        check(notes.sourceOffset(answer)==notes.sourceOffset(answer+3))
    }

    @Test fun temporaryHistoryDeduplicates() {
        val history = ReadingHistory(InstrumentationRegistry.getInstrumentation().targetContext)
        val item = JSONObject("""{"title":"临时文章","origin":{"key":"web:https://example.org/","url":"https://example.org/"}}""")
        history.record(item,-1)
        history.record(item,-1)
        check(history.list().count { it.getString("key")=="web:https://example.org/" }==1)
        history.remove("web:https://example.org/")
        check(history.list().none { it.getString("key")=="web:https://example.org/" })
    }

    @Test fun sourceBodyExcludesNavigation() {
        val p = "网页原始段落".repeat(24)
        val body = WebSource.extract("<article><nav>不要</nav><p>$p</p><p hidden>隐藏</p></article>","https://example.org/","来源")
        check(body.getString("text")==p)
        check(runCatching { WebSource.extract("<article>空</article>","https://example.org/","") }.isFailure)
    }
}
