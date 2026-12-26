package app.sift.reader

import android.app.Activity
import android.app.AlertDialog
import android.widget.*

object RecommendationSettings {
    fun show(host:Activity,rec:Recommendations,refresh:()->Unit) {
        val form=LinearLayout(host).apply { orientation=LinearLayout.VERTICAL; setPadding(40,12,40,12) }
        fun toggle(label:String,on:Boolean)=CheckBox(host).apply { text=label; isChecked=on; form.addView(this) }
        val zh=toggle("知乎推荐",rec.enabled(ZHIHU))
        val web=toggle("DeepSeek 主题推荐",rec.enabled(TOPICS))
        val topics=EditText(host).apply {
            hint="每行一个兴趣主题"
            minLines=3
            maxLines=6
            setText(rec.prefs.getString("topics",""))
            form.addView(this)
        }
        val daily=toggle("每天自动更新",rec.prefs.getBoolean("daily",true))
        form.addView(TextView(host).apply { text="知乎广告软文处理" })
        val group=RadioGroup(host)
        val radios=listOf("关闭 AI 筛选","标记并降低排序","隐藏疑似广告").map { name ->
            RadioButton(host).apply { id=android.view.View.generateViewId(); text=name; group.addView(this) }
        }
        group.check(radios[rec.prefs.getInt("ads",1)].id)
        form.addView(group)
        form.addView(TextView(host).apply {
            text="主题推荐会把兴趣主题一起发送至 DeepSeek 联网检索，并在后台读取、缓存可用的网页正文。广告筛选仅向 OpenCode Go 批量发送知乎标题及正文片段。模型请求可能计费。手动刷新会请求已启用的来源。"
        })
        val dialog=AlertDialog.Builder(host).setTitle("推荐管理").setView(ScrollView(host).apply { addView(form) })
            .setNegativeButton("取消",null).setPositiveButton("保存",null).show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val interests=topics.text.lines().map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString("\n")
            if (web.isChecked && interests.isBlank()) { topics.error="至少填写一个主题"; return@setOnClickListener }
            val ads=radios.indexOfFirst { it.isChecked }
            if (rec.enabled(TOPICS)!=web.isChecked || interests!=rec.prefs.getString("topics","")) rec.invalidate(TOPICS)
            if (rec.enabled(ZHIHU)!=zh.isChecked || rec.prefs.getInt("ads",1)!=ads) rec.invalidate(ZHIHU)
            rec.prefs.edit().putBoolean(ZHIHU,zh.isChecked).putBoolean(TOPICS,web.isChecked)
                .putString("topics",interests).putBoolean("daily",daily.isChecked).putInt("ads",ads).apply()
            dialog.dismiss()
            refresh()
        }
    }
}
