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
            scenario.onActivity { activity ->
                val text = TextView(activity).apply {
                    setTextIsSelectable(true)
                    setText("可选正文",TextView.BufferType.SPANNABLE)
                }
                val normal = View(activity)
                val bar = android.widget.LinearLayout(activity)
                val callback = activity.selectionMenu(text,true,normal,bar)
                val mode = checkNotNull(activity.startActionMode(callback,android.view.ActionMode.TYPE_FLOATING))
                val menu = mode.menu
                menu.add("外部应用").intent = Intent(Intent.ACTION_PROCESS_TEXT)
                callback.onPrepareActionMode(mode,menu)
                check(menu.size()==1 && menu.getItem(0).itemId==android.R.id.selectAll)
                check((0 until bar.childCount).map { (bar.getChildAt(it) as TextView).text.toString() } ==
                    listOf("深搜","补充问题","采纳选中","复制"))
                check(normal.visibility==View.GONE)
                mode.finish()
                check(normal.visibility==View.VISIBLE && bar.visibility==View.GONE)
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

    @Test fun navigateAndOpenRelease() {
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
            expect("新建书页")
            scenario.onActivity {
                check(find(it.window.decorView,"搜索")==null)
                val buttons = arrayListOf<View>()
                it.window.decorView.findViewsWithText(buttons,"搜索",View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
                check(buttons.single().performClick())
            }
            expect("联网搜索")
            expect("知乎站内搜索")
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
                expect("检查更新",true)
                check(Intents.getIntents().any {
                    it.action == Intent.ACTION_VIEW &&
                        it.dataString == "https://github.com/codezyu/sift/releases/latest"
                })
            } finally { Intents.release() }
            expect("主页",true)
            scenario.onActivity { check(find(it.window.decorView,"新建书页")==null) }
        }
    }
}
