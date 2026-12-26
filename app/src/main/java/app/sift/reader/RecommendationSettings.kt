package app.sift.reader

import android.app.Activity
import android.app.AlertDialog
import android.widget.*
import android.content.SharedPreferences
import android.view.View

object RecommendationSettings {
    fun editPrompt(host:Activity) {
        val feedback=TopicFeedback(host)
        val form=LinearLayout(host).apply { orientation=LinearLayout.VERTICAL; setPadding(42,16,42,18) }
        var shown=feedback.prompt
        val field=EditText(host).apply {
            minLines=4
            maxLines=10
            gravity=android.view.Gravity.TOP
            setText(shown)
        }
        val status=TextView(host)
        val undo=Button(host).apply { text="撤销上次自动优化" }
        form.addView(field)
        form.addView(status)
        form.addView(undo)
        fun update() {
            val current=feedback.prompt
            if (current!=shown && field.text.toString()==shown) {
                shown=current
                field.setText(current)
            }
            status.text=when {
                current!=shown -> "后台已生成新版。保存会使用你编辑的内容。"
                feedback.pending!=null -> "评价待处理。若优化失败，可在后台任务中重试。"
                feedback.previous!=null -> "已根据评价优化，将用于下一次主题搜索。"
                else -> "只影响 DeepSeek 主题推荐，兴趣主题单独设置。"
            }
            undo.visibility=if (feedback.previous==null) View.GONE else View.VISIBLE
        }
        val listener=SharedPreferences.OnSharedPreferenceChangeListener { _,_ -> update() }
        val prefs=PromptSettings.prefs(host)
        val dialog=AlertDialog.Builder(host).setTitle("推荐提示词")
            .setView(ScrollView(host).apply { addView(form) })
            .setNegativeButton("关闭",null)
            .setNeutralButton("恢复默认") { _,_ -> feedback.manual("") }
            .setPositiveButton("保存") { _,_ ->
                val text=field.text.toString().trim()
                if (text!=shown) feedback.manual(text)
            }.create()
        undo.setOnClickListener {
            feedback.undo()
            shown=feedback.prompt
            field.setText(shown)
            update()
        }
        dialog.setOnDismissListener { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        update()
        dialog.show()
    }

    fun show(host:Activity,rec:Recommendations,refresh:()->Unit) {
        val form=LinearLayout(host).apply { orientation=LinearLayout.VERTICAL; setPadding(40,12,40,12) }
        fun toggle(label:String,on:Boolean)=CheckBox(host).apply { text=label; isChecked=on; form.addView(this) }
        val zh=toggle("知乎推荐",rec.enabled(ZHIHU))
        val web=toggle("DeepSeek 主题推荐",rec.enabled(TOPICS))
        form.addView(TextView(host).apply { text="兴趣主题" })
        val topics=EditText(host).apply {
            hint="每行一个兴趣主题"
            minLines=3
            maxLines=6
            setText(rec.prefs.getString("topics",""))
            form.addView(this)
        }
        form.addView(Button(host).apply {
            text="推荐提示词 · 查看、编辑与撤销"
            setOnClickListener { editPrompt(host) }
        })
        form.addView(TextView(host).apply {
            text="优先研究、复盘和优质解读，也读往年好文。含新信息的新闻仅作补充。换批时若优质文章余量不足，将在后台补充下一批。\n\n评价后，OpenCode Go 会合并处理近期评价、标题、来源站点和摘要，自动更新推荐提示词。下次 DeepSeek 主题搜索生效，评价本身不会触发联网搜索。"
        })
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
