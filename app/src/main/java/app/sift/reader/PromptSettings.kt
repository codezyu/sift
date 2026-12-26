package app.sift.reader

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.widget.EditText
import org.json.JSONObject

object PromptSettings {
    private val labels = linkedMapOf("tidy" to "整理文章","rewrite" to "局部改写","recap" to "探索回顾","combine" to "融合两篇","gloss" to "术语预分析","topics" to "主题推荐","feedback" to "推荐提示词优化","rank" to "知乎推荐筛选","common" to "通用写作风格","search" to "联网深搜","figures" to "深搜配图","direct" to "直接解答",
        "analysis" to "研究分析","comments" to "评论归纳","commentMerge" to "评论融合","summary" to "文章摘要","merge" to "采纳融合","tags" to "自动标签")
    internal fun prefs(ctx:Context) = ctx.getSharedPreferences("model-prompts",Context.MODE_PRIVATE)
    fun snapshot(ctx:Context,args:JSONObject):JSONObject {
        val names = when {
            args.getString("op")=="rewrite" -> listOf("rewrite","search")
            args.getString("op")=="tidy" -> listOf("tidy")
            args.optBoolean("direct") -> listOf("direct")
            args.getString("op")=="commentMerge" -> listOf("commentMerge")
            args.getString("op")=="adopt" -> listOf("merge")
            args.getString("op") in listOf("tags","summary","combine") -> listOf(args.getString("op"))
            else -> listOf("search","analysis","figures")
        }
        return JSONObject().apply {
            for (name in names+"common") prefs(ctx).getString(name,null)?.let { put(name,it) }
        }
    }
    fun text(ctx:Context, key:String):String = prefs(ctx).getString(key,null)
        ?: defaultText(ctx,key)
    internal fun defaultText(ctx:Context,key:String) = JSONObject(ctx.assets.open("defaults.json").bufferedReader().use { it.readText() }).getString(key)
    fun show(ctx:Activity) {
        val defaults = JSONObject(ctx.assets.open("defaults.json").bufferedReader().use { it.readText() })
        val prefs = prefs(ctx)
        val items = labels.map { (name,title) -> title + if (prefs.contains(name)) " · 自定义" else "" }
        AlertDialog.Builder(ctx).setTitle("提示词").setItems(items.toTypedArray()) { _,index ->
            val key = labels.keys.elementAt(index)
            if (key=="topics") {
                RecommendationSettings.editPrompt(ctx)
                return@setItems
            }
            val base = defaults.getString(key)
            val editor = EditText(ctx).apply {
                minLines=5
                maxLines=12
                setText(prefs.getString(key,base))
                setPadding(42,24,42,24)
                gravity=android.view.Gravity.TOP
            }
            AlertDialog.Builder(ctx).setTitle(labels.getValue(key)).setView(editor)
                .setNegativeButton("取消",null)
                .setNeutralButton("恢复默认") { _,_ -> prefs.edit().remove(key).apply() }
                .setPositiveButton("保存") { _,_ ->
                    val text=editor.text.toString().trim()
                    if (text.isBlank() || text==base) prefs.edit().remove(key).apply()
                    else prefs.edit().putString(key,text).apply()
                }.show()
        }.setNegativeButton("关闭",null).show()
    }
}
