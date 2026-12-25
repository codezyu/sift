package app.sift.reader

import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Test

class ReadingTest {
    @Test fun inlineAnswersDoNotChangeSelection() {
        val text = "前言📚内容。\n\n下一段。"
        val question = JSONObject("""{"focusStart":4,"quote":"内容","question":"解释含义","head":0,"versions":[{"text":"我的回答"}]}""")
        val notes = ReadingNotes(text,listOf(7 to question),1f)
        val visible = notes.display.toString()
        val answer = visible.indexOf("我的回答")
        check(answer in 1 until visible.indexOf("下一段"))
        check(notes.childAt(answer)==7)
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
