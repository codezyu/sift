package app.sift.reader

import android.net.Uri
import org.json.*
import org.jsoup.Jsoup
import org.jsoup.nodes.TextNode

class LoginNeeded(message:String):Exception(message)

data class ZhihuCard(val type:String,val id:String,val title:String,val author:String,
                     val excerpt:String,val thumbnail:String?,val question:String,val votes:Int) {
    val key get() = "zhihu:$type:$id"
    val kind get() = if (type=="answer") "回答" else "文章"
    val detail get() = ZhihuSite.HOME+"api/v4/"+type+"s/"+id+"?include=content,excerpt,author,paid_info"
}

object ZhihuFeed {
    const val RECOMMEND = "https://www.zhihu.com/api/v3/feed/topstory/recommend?desktop=true&limit=12"
    private fun clean(s:String) = Jsoup.parseBodyFragment(s).text()
    private fun image(s:String):String? {
        val url = if (s.startsWith("//")) "https:$s" else s
        val uri = Uri.parse(url)
        return url.takeIf { uri.scheme=="https" && uri.host?.endsWith(".zhimg.com")==true && uri.userInfo==null }
    }
    fun cards(response:JSONObject):List<ZhihuCard> {
        val list = response.optJSONArray("data") ?: throw ReaderError("知乎未返回内容，请确认账号状态。")
        return (0 until list.length()).mapNotNull { i ->
            val item = list.optJSONObject(i) ?: return@mapNotNull null
            val obj = item.optJSONObject("target") ?: item.optJSONObject("object") ?: item
            val type = obj.optString("type").lowercase()
            val id = obj.optString("id")
            if (type !in listOf("article","answer") || !id.matches(Regex("[0-9]+"))) return@mapNotNull null
            val q = obj.optJSONObject("question")
            val title = clean(q?.optString("title") ?: obj.optString("title"))
            if (title.isBlank()) return@mapNotNull null
            ZhihuCard(type,id,title,obj.optJSONObject("author")?.optString("name") ?: "知乎用户",
                clean(obj.optString("excerpt").ifBlank { obj.optString("excerpt_new") }).take(250),
                image(obj.optString("thumbnail")) ?: image(obj.optString("image_url")),
                q?.optString("id").orEmpty(),obj.optInt("voteup_count"))
        }.distinctBy { it.key }
    }
    fun article(card:ZhihuCard, detail:JSONObject):JSONObject {
        if (detail.optString("id") != card.id || detail.optString("type",card.type).lowercase()!=card.type)
            throw ReaderError("正文与卡片不匹配，请刷新")
        val html = detail.optString("content")
        if (detail.isNull("content") || html.isBlank() || detail.optBoolean("is_truncated") ||
            detail.optJSONObject("paid_info")?.optBoolean("has_purchased",true)==false)
            throw ReaderError("未获取到完整正文，请确认阅读权限。")
        val body = Jsoup.parseBodyFragment(html).body()
        body.select("script,style,noscript,iframe").remove()
        val images = JSONArray()
        for (img in body.select("img")) {
            val src = listOf("data-original","data-actualsrc","src").firstNotNullOfOrNull { image(img.attr(it)) }
            if (src != null) {
                images.put(src)
                img.replaceWith(TextNode("\n\n〔图 "+images.length()+"〕\n\n"))
            } else img.remove()
        }
        body.select("p,h1,h2,h3,h4,pre,li,blockquote,figure").forEach { it.after(TextNode("\n\n")) }
        body.select("br").forEach { it.replaceWith(TextNode("\n")) }
        val text = body.wholeText().replace(Regex("\n{3,}"),"\n\n").trim()
        if (text.isBlank()) throw ReaderError("正文为空，未存入书库")
        val q = detail.optJSONObject("question")?.optString("id") ?: card.question
        val url = if (card.type=="article") "https://zhuanlan.zhihu.com/p/"+card.id
            else if (q.matches(Regex("[0-9]+"))) ZhihuSite.HOME+"question/$q/answer/"+card.id
            else ZhihuSite.HOME+"answer/"+card.id
        val origin = JSONObject().put("key",card.key).put("url",url).put("images",images)
            .put("author",card.author).put("kind",card.kind)
        return JSONObject().put("title",card.title).put("text",text).put("origin",origin)
    }
}
