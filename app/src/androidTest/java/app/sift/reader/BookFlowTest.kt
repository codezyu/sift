package app.sift.reader

import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.ListView
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.sift.bridge.dispatch
import org.json.JSONObject
import org.junit.Test

class BookFlowTest {
    private fun find(view:View, value:String):TextView? {
        if (view is TextView && view.text.toString()==value && view.isShown) return view
        if (view is ViewGroup) for (n in 0 until view.childCount) {
            find(view.getChildAt(n),value)?.let { return it }
        }
        return null
    }
    @Test fun largeShelfRecyclesRowsAndRestoresTheFirstVisibleBook() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val path=context.filesDir.resolve("reading-demo.db").path
        fun run(req:JSONObject)=JSONObject(dispatch(path,req.toString()))
        var state=run(JSONObject().put("op","read"))
        if (state.getJSONArray("pages").length()!=0) return
        val refs=org.json.JSONArray()
        val prefix="列表回归测试 "
        try {
            repeat(80) { i ->
                state=run(JSONObject().put("op","new").put("text","$prefix$i\n\n正文 $i").put("epoch",state.getLong("epoch")))
                val page=state.getJSONArray("pages").getJSONObject(i)
                refs.put(JSONObject().put("key",bookKey(page,i)).put("version",0))
            }
            ActivityScenario.launch(ReaderActivity::class.java).use { screen ->
                fun await(label:String,block:(View)->Unit) {
                    val end=SystemClock.elapsedRealtime()+5000
                    do {
                        var found=false
                        screen.onActivity { activity ->
                            val node=find(activity.window.decorView,label) ?: return@onActivity
                            block(node)
                            found=true
                        }
                        if (found) return
                        Thread.sleep(50)
                    } while (SystemClock.elapsedRealtime()<end)
                    error("Missing $label")
                }
                fun listOfBooks(view:View):ListView {
                    var node=view
                    while (node !is ListView) node=node.parent as View
                    return node
                }
                await("书库") { it.performClick() }
                await(prefix+"79") {
                    val list=listOfBooks(it)
                    check(list.count==80 && list.childCount in 1 until 80)
                    android.util.Log.i("ShelfTest","visible rows="+list.childCount+", books="+list.count)
                    list.setSelectionFromTop(40,-6)
                }
                await(prefix+"39") {
                    check(listOfBooks(it).firstVisiblePosition==40)
                    var node=it
                    while (!node.isClickable) node=node.parent as View
                    check(node.performClick())
                }
                await("‹ 返回") { it.performClick() }
                await(prefix+"39") { check(listOfBooks(it).firstVisiblePosition==40) }
            }
        } finally {
            val current=run(JSONObject().put("op","read"))
            if (refs.length()>0) run(JSONObject().put("op","delete").put("epoch",current.getLong("epoch")).put("books",refs))
            if (refs.length()>39) ReadingHistory(context).remove(refs.getJSONObject(39).getString("key"))
        }
    }

    @Test fun openFromShelfAndReturnWithoutSending() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val path=context.filesDir.resolve("reading-demo.db").path
        fun run(data:String)=JSONObject(dispatch(path,data))
        val first=run("""{"op":"read"}""")
        // Only create a fixture in the empty emulator database.
        if (first.getJSONArray("pages").length()!=0) return
        val title="书库测试 · 潮汐锁定"
        val body="$title\n\n潮汐锁定和月球自转。"
        val book=run(JSONObject().put("op","new").put("epoch",first.getLong("epoch")).put("text",body).toString())
        val key=bookKey(book.getJSONArray("pages").getJSONObject(0),0)
        try {
            ActivityScenario.launch(ReaderActivity::class.java).use { screen ->
                fun wait(label:String,press:Boolean=false) {
                    val deadline=SystemClock.elapsedRealtime()+5000
                    do {
                        var ok=false
                        screen.onActivity { activity ->
                            val labelView=find(activity.window.decorView,label) ?: return@onActivity
                            if (press) {
                                var node:View=labelView
                                while(!node.isClickable) node=node.parent as View
                                check(node.performClick())
                            }
                            ok=true
                        }
                        if (ok) return
                        Thread.sleep(80)
                    } while (SystemClock.elapsedRealtime()<deadline)
                    error("Missing $label")
                }
                wait("书库",true)
                wait(title)
                wait("未分类",true)
                screen.onActivity { host ->
                    val buttons=arrayListOf<View>()
                    host.window.decorView.findViewsWithText(buttons,"删除书页 "+title,View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
                    check(buttons.single().isClickable)
                }
                lateinit var shelf:View
                screen.onActivity { host -> shelf=checkNotNull(find(host.window.decorView,"未分类")) }
                wait("选择",true)
                wait(title,true)
                wait("已选 1")
                wait("融合")
                wait("删除")
                screen.onActivity { host ->
                    check(find(host.window.decorView,"未分类")===shelf)
                    check(find(host.window.decorView,"融合")?.isEnabled==false)
                    check(find(host.window.decorView,"删除")?.isEnabled==true)
                }
                wait("取消",true)
                wait(title,true)
                wait(body)
                wait("★")
                wait("生成摘要")
                wait("⋯")
                Thread.sleep(240)
                fun touch(action:Int) {
                    screen.onActivity { host ->
                        val article=find(host.window.decorView,body) as ReadingText
                        val now=SystemClock.uptimeMillis()
                        val event=MotionEvent.obtain(now,now,action,article.layout.getPrimaryHorizontal(1)+2,article.totalPaddingTop+5f,0)
                        article.dispatchTouchEvent(event)
                        event.recycle()
                    }
                }
                touch(MotionEvent.ACTION_DOWN)
                Thread.sleep(android.view.ViewConfiguration.getLongPressTimeout()+250L)
                touch(MotionEvent.ACTION_UP)
                Thread.sleep(200)
                screen.onActivity { host ->
                    val article=find(host.window.decorView,body) as ReadingText
                    check(article.selectedRange!=null)
                    val panel=checkNotNull(article.visiblePanel)
                    check(find(panel,"直接解答")!=null && find(panel,"联网深搜")!=null)
                    check(find(panel,"⋯")!=null && find(panel,"原选区")==null && find(panel,"复制")==null)
                    check(find(panel,"开始深搜")==null)
                    check(article.clearRange())
                    host.onBackPressed()
                }
                wait("我的书库")
                check(run("""{"op":"read"}""").getJSONArray("pages").length()==1)
                fun result(op:String,answer:String,time:Int) {
                    val task=JSONObject().put("op",op).put("taskId","fixture-$op")
                        .put("sourceKey",key).put("sourceVersion",0).put("whole",true)
                        .put("askedAt",time).put("direct",op=="research")
                        .put("question",if (op=="summary") "文章摘要" else "为什么总是同一面？")
                        .put("analysis",JSONObject().put("content",answer))
                    check(!run(task.toString()).has("error"))
                }
                result("research","自转周期和公转周期相同。",10)
                result("summary","月球的潮汐锁定。",20)
                wait(title,true)
                wait("查看摘要  ⌄",true)
                wait("月球的潮汐锁定。")
                wait("固定到文首",true)
                wait("撤销固定")
                val pinned=run("""{"op":"read"}""")
                val pages=pinned.getJSONArray("pages")
                check(pinned.getInt("current")==0 && pages.length()==3)
                check(ReadingNotes.visibleBranches(pages,0,-1).single().first==1)
                check(pages.getJSONObject(0).getJSONArray("abstracts").getJSONObject(0).getString("text")=="月球的潮汐锁定。")
                wait("撤销固定",true)
                wait("查看摘要  ⌄")
                val after=run("""{"op":"read"}""").getJSONArray("pages").getJSONObject(0)
                check(after.getJSONArray("abstracts").length()==0)
                check(after.getJSONArray("versions").getJSONObject(after.getInt("head")).getString("text")==body)
            }
        } finally {
            val state=run("""{"op":"read"}""")
            run(JSONObject().put("op","delete").put("epoch",state.getLong("epoch")).put("book",key).put("branch",true).toString())
            ReadingHistory(context).remove(key)
        }
    }
}
