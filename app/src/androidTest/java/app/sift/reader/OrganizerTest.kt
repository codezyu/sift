package app.sift.reader

import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.sift.bridge.dispatch
import java.io.File
import org.json.JSONObject
import org.json.JSONArray
import org.junit.Test

class OrganizerTest {
    private fun find(view:View, label:String):View? {
        if (view is TextView && view.text.toString()==label) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) find(view.getChildAt(i),label)?.let { return it }
        return null
    }

    @Test fun markTwoParagraphsAndUndo() {
        ActivityScenario.launch(ReaderActivity::class.java).use { screen ->
            screen.onActivity { ctx ->
                val doc=Paragraphs("第一段\n\n第二段\n\n第三段",null)
                val dialog=Organizer(ctx,doc,true,false,{_,_->error("unexpected submit")},{_,_->}).show()
                fun tap(name:String) {
                    var v=checkNotNull(find(dialog.window!!.decorView,name))
                    while (!v.isClickable) v=v.parent as View
                    check(v.performClick())
                }
                tap("第一段")
                tap("锁定")
                tap("第三段")
                tap("删除")
                tap("第二段")
                check(doc.parts.map { it.mark }==listOf(Mark.KEEP,Mark.DELETE,Mark.LOCK))
                check(doc.marks(true).length()==2)
                tap("撤回标记")
                check(doc.parts[1].mark==Mark.NORMAL)
                check(find(dialog.window!!.decorView,"采纳所选")!=null)
                dialog.dismiss()
            }
        }
    }

    @Test fun partialRangesAndModelBoundaries() {
        val file=File.createTempFile("curate",".db",InstrumentationRegistry.getInstrumentation().targetContext.cacheDir)
        val path=file.path
        try {
            val origin="甲📚\n\n不要发送\n\n要锁定\n\n可修改"
            val doc=Paragraphs(origin,null,1 until 3)
            check(doc.parts[1].mark==Mark.KEEP)
            doc.set(0,Mark.KEEP)
            doc.set(2,Mark.DELETE)
            doc.set(3,Mark.LOCK)
            dispatch(path,JSONObject().put("op","new").put("text",origin).put("epoch",0).toString())
            var calls=0
            val result=ResearchClient(path) { role,draft,_ ->
                calls++
                check(role==Role.REVISE && !draft.has("tools"))
                val payload=JSONObject(draft.getJSONArray("messages").getJSONObject(1).getString("content"))
                check(!payload.toString().contains("不要发送") && !payload.toString().contains("要锁定"))
                val part=payload.getJSONArray("parts").getJSONObject(0)
                check(part.getString("text")=="可修改")
                JSONObject().put("content",JSONArray().put(part.put("text","已修改")).toString())
            }.execute(JSONObject().put("op","tidy").put("taskId","整理")
                .put("sourceKey","revision:0").put("sourceVersion",0).put("marks",doc.marks())) {}
            val page=result.getJSONArray("pages").getJSONObject(0)
            check(calls==1 && page.getString("original")==origin)
            val edited=page.getJSONArray("versions").getJSONObject(1)
            check(edited.getString("text")=="甲📚\n\n要锁定\n\n已修改")
            check(Paragraphs(edited.getString("text"),edited.getJSONArray("marks")).parts.any { it.mark==Mark.LOCK })
        } finally { file.delete() }
    }

    @Test fun rewriteIsLocalAndOptInVerification() {
        val file=File.createTempFile("rewrite",".db",InstrumentationRegistry.getInstrumentation().targetContext.cacheDir)
        try {
            val path=file.path
            dispatch(path,"""{"op":"new","text":"句前甲选句。句后乙","epoch":0}""")
            val calls=mutableListOf<Role>()
            val client=ResearchClient(path) { role,req,_ ->
                calls.add(role)
                val input=JSONObject(req.getJSONArray("messages").getJSONObject(1).getString("content"))
                check(!req.toString().contains("句前甲") && !req.toString().contains("句后乙"))
                check(input.getString(if (role==Role.RESEARCH) "focus" else "selection")==
                    if (calls.size==1) "选句。" else "改句。")
                if (role==Role.RESEARCH) JSONObject("""{"content":"查证信息","server_tool_calls":[{"calls":[
                    {"type":"deepseek_web_search","status":"completed","kind":"search","action":{"type":"search"},
                    "sources":[{"url":"https://example.org/"}]}]}]}""")
                else JSONObject().put("content",if (calls.size==1) "改句。" else "核实。")
            }
            fun change(n:Int,verify:Boolean)=client.execute(JSONObject().put("op","rewrite")
                .put("start",3).put("end",6).put("verify",verify).put("taskId","change$n")
                .put("sourceKey","revision:0").put("sourceVersion",n).put("question","改写")) {}
            change(0,false)
            check(calls==listOf(Role.REVISE))
            val revised=change(1,true).getJSONArray("pages").getJSONObject(0).getJSONArray("versions").getJSONObject(2)
            check(calls==listOf(Role.REVISE,Role.RESEARCH,Role.REVISE))
            check(revised.getString("text")=="句前甲核实。句后乙" && revised.has("verification"))
        } finally { file.delete() }
    }
}
