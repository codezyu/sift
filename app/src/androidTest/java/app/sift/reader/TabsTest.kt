package app.sift.reader

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import androidx.test.core.app.ActivityScenario
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.espresso.intent.Intents
import androidx.test.espresso.intent.matcher.IntentMatchers.hasAction
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test

class TabsTest {
    @Test fun selectionKeepsSiftActions() {
        ActivityScenario.launch(ReaderActivity::class.java).use { scenario ->
            lateinit var text: ReadingText
            lateinit var dialog: android.app.Dialog
            scenario.onActivity { activity ->
                text = ReadingText(activity).apply {
                    setText("第一句。选择📚正文。\n\n下一段。",TextView.BufferType.SPANNABLE)
                    textSize=20f
                    researchPanel = { _,_,_ -> TextView(activity).apply { this.text="直接解答" } }
                    adopt = { _,_ -> }
                }
                dialog=android.app.Dialog(activity)
                dialog.setContentView(text)
                dialog.show()
            }
            val instrumentation=InstrumentationRegistry.getInstrumentation()
            instrumentation.waitForIdleSync()
            fun send(action:Int) {
                val t=android.os.SystemClock.uptimeMillis()
                val event=android.view.MotionEvent.obtain(t,t,action,
                    text.layout.getPrimaryHorizontal(4)+2f,
                    text.totalPaddingTop+text.layout.getLineTop(text.layout.getLineForOffset(4))+4f,0)
                text.dispatchTouchEvent(event)
                event.recycle()
            }
            scenario.onActivity {
                check(!text.isTextSelectable && !text.isLongClickable)
                check(text.tools==listOf("采纳选中","复制","全选"))
                send(android.view.MotionEvent.ACTION_DOWN)
            }
            Thread.sleep(android.view.ViewConfiguration.getLongPressTimeout().toLong()+250)
            scenario.onActivity {
                send(android.view.MotionEvent.ACTION_UP)
                check(text.selectedRange!=null && !text.hasSelection())
                check(text.clearRange())
                val doc = text.text.toString()
                val (a,b) = expandRange(doc,4 to 6,false)
                check(doc.substring(a,b)=="选择📚正文。")
                val (c,d) = expandRange(doc,4 to 6,true)
                check(doc.substring(c,d)=="第一句。选择📚正文。")
                dialog.dismiss()
            }
        }
    }

    private fun find(view: View, text: String): TextView? {
        if (view is TextView && view.text.toString().startsWith(text)) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) find(view.getChildAt(i),text)?.let { return it }
        }
        return null
    }

    private fun findEdit(view:View):android.widget.EditText? {
        if (view is android.widget.EditText) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) findEdit(view.getChildAt(i))?.let { return it }
        return null
    }

    @Test fun navigateAndCheckUpdatesInApp() {
        ActivityScenario.launch(ReaderActivity::class.java).use { scenario ->
            val deadline = android.os.SystemClock.elapsedRealtime() + 5000
            var loaded = false
            while (!loaded && android.os.SystemClock.elapsedRealtime() < deadline) {
                scenario.onActivity { loaded = it.window.decorView.findViewById<android.view.ViewGroup>(android.R.id.content).childCount > 0 }
                if (!loaded) Thread.sleep(50)
            }
            fun expect(text: String, click: Boolean = false) {
                scenario.onActivity {
                    val label = checkNotNull(find(it.window.decorView,text)) { "Missing $text" }
                    check(label.isShown)
                    if (click) {
                        var target: View = label
                        while (!target.isClickable) target = target.parent as View
                        check(target.performClick())
                    }
                }
            }
            expect("主页")
            expect("书库",true)
            expect("我的书库")
            expect("＋")
            scenario.onActivity {
                check(find(it.window.decorView,"搜索")==null)
                val buttons = arrayListOf<View>()
                it.window.decorView.findViewsWithText(buttons,"搜索",View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
                check(buttons.single().performClick())
            }
            expect("转到联网搜索",true)
            expect("联网搜索")
            expect("知乎站内搜索")
            scenario.onActivity { host ->
                val field=checkNotNull(findEdit(host.window.decorView))
                field.setText("清空输入测试")
                check(checkNotNull(find(host.window.decorView,"×")).performClick())
                check(field.text.isEmpty())
            }
            scenario.onActivity {
                check(find(it.window.decorView,"配置联网与模型") == null)
                check(find(it.window.decorView,"添加密钥") == null)
            }
            expect("取消",true)
            expect("我的书库")
            expect("设置",true)
            expect("DeepSeek · 联网搜索")
            expect("OpenCode Go · 内容分析")
            expect("知乎账号")
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val version = context.packageManager.getPackageInfo(context.packageName,0).versionName
            expect("当前版本 $version")
            Intents.init()
            try {
                Intents.intending(hasAction(Intent.ACTION_VIEW))
                    .respondWith(Instrumentation.ActivityResult(Activity.RESULT_OK,null))
                scenario.onActivity { host ->
                    host.updates.lookup={ SiftRelease("99.0.1","测试更新说明","a".repeat(64)) }
                }
                expect("检查更新",true)
                var shown=false
                val until=android.os.SystemClock.elapsedRealtime()+5000
                while (!shown && android.os.SystemClock.elapsedRealtime()<until) {
                    scenario.onActivity { host ->
                        val dialog=host.updates.dialog ?: return@onActivity
                        val root=dialog.window!!.decorView
                        if (find(root,"发现新版本")==null) return@onActivity
                        val detail=checkNotNull(find(root,"当前版本")).text.toString()
                        check("99.0.1" in detail && "测试更新说明" in detail)
                        check(find(root,"加速下载")!=null && find(root,"直连下载")!=null)
                        dialog.dismiss()
                        shown=true
                    }
                    if (!shown) Thread.sleep(50)
                }
                check(shown)
                check(Intents.getIntents().none { it.action==Intent.ACTION_VIEW })
            } finally { Intents.release() }
            expect("主页",true)
            scenario.onActivity { check(find(it.window.decorView,"＋")==null) }
        }
    }
}
