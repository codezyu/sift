package app.sift.reader

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.widget.*

class ReadingOptions(private val host:Activity) {
    private val prefs=host.getSharedPreferences("reading-options",Context.MODE_PRIVATE)
    val automatic get()=prefs.getBoolean("auto",false)
    val direct get()=prefs.getBoolean("direct",false)
    val input get()=prefs.getInt("input",0)
    val prefetch get()=prefs.getBoolean("prefetch",false)
    val gloss get()=prefs.getBoolean("gloss",true)
    private val sizeIndex get()=prefs.getInt("size",1)
    private val spacingIndex get()=prefs.getInt("spacing",1)
    val fontSize get()=listOf(17f,19f,22f)[sizeIndex]
    val spacing get()=listOf(1.4f,1.64f,1.85f)[spacingIndex]
    var once=false
    fun show() {
        val box=LinearLayout(host).apply { orientation=LinearLayout.VERTICAL; setPadding(42,16,42,18) }
        fun group(title:String,names:List<String>,choice:Int):RadioGroup {
            box.addView(TextView(host).apply { text=title; textSize=15f })
            val g=RadioGroup(host)
            names.forEach { name -> g.addView(RadioButton(host).apply { id=android.view.View.generateViewId(); text=name }) }
            g.check(g.getChildAt(choice).id)
            box.addView(g)
            return g
        }
        val size=group("正文字号",listOf("小","标准","大"),sizeIndex)
        val leading=group("行距",listOf("紧凑","标准","宽松"),spacingIndex)
        val entry=group("补充问题",listOf("文字","语音优先","文字与语音"),input)
        val method=group("默认研究方式",listOf("联网深搜","直接解答 · 不检索网页"),if (direct) 1 else 0)
        fun toggle(title:String,on:Boolean)=CheckBox(host).apply { text=title; isChecked=on; box.addView(this) }
        val auto=toggle("选中即研究",automatic)
        box.addView(TextView(host).apply { text="新选区松手后会发送选区和上下文，可能计费。首次研究成功后自动入库。研究子页保留手动确认，避免采纳时误触。" })
        val show=toggle("显示已有的快速释义",gloss)
        val analyze=toggle("提前识别术语",prefetch)
        box.addView(TextView(host).apply { text="开启后会分段发送当前阅读区域的正文给 OpenCode Go，可能计费。释义仅供参考。关闭后不再发起新分析。" })
        AlertDialog.Builder(host).setTitle("阅读与探索").setView(ScrollView(host).apply { addView(box) })
            .setNegativeButton("取消",null).setPositiveButton("保存") { _,_ ->
                prefs.edit().putInt("input",entry.indexOfChild(entry.findViewById(entry.checkedRadioButtonId)))
                    .putInt("size",size.indexOfChild(size.findViewById(size.checkedRadioButtonId)))
                    .putInt("spacing",leading.indexOfChild(leading.findViewById(leading.checkedRadioButtonId)))
                    .putBoolean("direct",method.checkedRadioButtonId==method.getChildAt(1).id)
                    .putBoolean("auto",auto.isChecked).putBoolean("prefetch",analyze.isChecked)
                    .putBoolean("gloss",show.isChecked).apply()
            }.show()
    }
}
