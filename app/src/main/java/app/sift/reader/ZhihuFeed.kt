package app.sift.reader

import android.net.Uri
import org.json.*
import org.jsoup.Jsoup
import org.jsoup.nodes.TextNode

class LoginNeeded(message:String):Exception(message)

data class ZhihuCard(val type:String,val id:String,val title:String,val author:String,
                     val excerpt:String,val thumbnail:String?,val question:String,val votes:Int,val supplied:JSONObject? = null) {
    val key get() = "zhihu:$type:$id"
    val kind get() = if (type=="answer") "回答" else "文章"
    val canonical get() = if (type=="article") "https://zhuanlan.zhihu.com/p/$id"
        else if (question.matches(Regex("[0-9]+"))) ZhihuSite.HOME+"question/$question/answer/$id"
        else ZhihuSite.HOME+"answer/$id"
    val detail get():String {
        val fields = if (type=="answer") "content,excerpt,paid_info,attachment,question.topics,author.badge_v2"
            else "content,topics,paid_info,excerpt,author.badge_v2"
        return Uri.parse(ZhihuSite.HOME+"api/v4/"+type+"s/"+id).buildUpon()
            .appendQueryParameter("include",fields).build().toString()
    }
}

object ZhihuFeed {
    const val RECOMMEND = "https://www.zhihu.com/api/v3/feed/topstory/recommend?desktop=true&limit=12"
    private fun clean(s:String) = Jsoup.parseBodyFragment(s).text()
    fun image(raw:String):String? {
        val s = raw.trim()
        val url = when {
            s.startsWith("//") -> "https:$s"
            s.startsWith("http://") -> "https://"+s.removePrefix("http://")
            s.matches(Regex("v2-[a-zA-Z0-9_.-]+")) -> "https://pic1.zhimg.com/$s"
            else -> s
        }
        val uri = Uri.parse(url)
        val host = uri.host ?: return null
        return url.takeIf { uri.scheme=="https" && host.endsWith(".zhimg.com") &&
            uri.encodedAuthority==host && host.matches(Regex("[a-zA-Z0-9.-]+")) }
    }
    private fun candidates(img:org.jsoup.nodes.Element):List<String> =
        listOf("data-actualsrc","data-original","data-src","data-default-watermark-src",
            "data-thumbnail","data-original-token","data-fallback","src").mapNotNull { image(img.attr(it)) }.distinct()

    private fun cover(obj:JSONObject):String? {
        for (field in listOf("thumbnail","image_url","thumbnail_url","title_image","cover","image")) {
            val nested = obj.optJSONObject(field)
            image(nested?.optString("url") ?: obj.optString(field))?.let { return it }
        }
        return Jsoup.parseBodyFragment(obj.optString("content")).select("img")
            .firstNotNullOfOrNull { candidates(it).firstOrNull() }
    }
    private fun restricted(obj:JSONObject):Boolean {
        val paid = obj.optJSONObject("paid_info")
        return obj.optBoolean("is_truncated") || obj.optBoolean("is_preview") ||
            obj.optBoolean("is_partial") || !obj.optBoolean("can_read",true) ||
            (paid != null && (!paid.optBoolean("has_purchased",true) || !paid.optBoolean("can_read",true)))
    }
    private fun suppliedBody(obj:JSONObject):JSONObject? {
        if (restricted(obj) || obj.isNull("content")) return null
        val html = obj.optString("content")
        val plain = clean(html)
        if (plain.isBlank() || plain.endsWith("…") || plain.endsWith("...") ||
            plain.endsWith("阅读全文") || plain.endsWith("展开阅读全文")) return null
        val excerpt = clean(obj.optString("excerpt").ifBlank { obj.optString("excerpt_new") })
        val explicit = obj.optBoolean("is_full_content") ||
            (!obj.isNull("is_truncated") && !obj.optBoolean("is_truncated",true))
        if (!explicit && (excerpt.isBlank() || plain.length <= excerpt.length ||
            !plain.startsWith(excerpt.trimEnd('…','.',' ').take(20)) ||
            !html.contains("</p>",true))) return null
        return JSONObject().put("id",obj.get("id")).put("type",obj.get("type")).put("content",html)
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
                cover(obj) ?: cover(item),
                q?.optString("id").orEmpty(),obj.optInt("voteup_count"),suppliedBody(obj))
        }.distinctBy { it.key }
    }
    fun article(card:ZhihuCard, detail:JSONObject):JSONObject {
        if (detail.optString("id") != card.id || detail.optString("type",card.type).lowercase()!=card.type)
            throw ReaderError("正文与卡片不匹配，请刷新")
        val html = detail.optString("content")
        if (detail.isNull("content") || html.isBlank() || restricted(detail))
            throw ReaderError("未获取到完整正文，请确认阅读权限。")
        val body = Jsoup.parseBodyFragment(html).body()
        ArticleSource.equations(body)
        body.select("script,style,iframe").remove()
        for (fallback in body.select("noscript")) {
            val other = fallback.nextElementSibling()?.takeIf { it.tagName()=="img" }
            val nested = fallback.selectFirst("img") ?: Jsoup.parseBodyFragment(fallback.html()).selectFirst("img")
            if (nested != null) {
                if (other == null) fallback.after(nested.clone())
                else candidates(nested).firstOrNull()?.let { other.attr("data-fallback",it) }
            }
            fallback.remove()
        }
        ArticleSource.media(body,false)
        val images = JSONArray()
        val alternatives = JSONArray()
        val sizes=JSONArray()
        for (img in body.select("img")) {
            val urls = candidates(img)
            val src = urls.firstOrNull()
            if (src != null) {
                images.put(src)
                fun dimensions(prefix:String):JSONArray? {
                    val w=img.attr(prefix+"width").toIntOrNull() ?: return null
                    val h=img.attr(prefix+"height").toIntOrNull() ?: return null
                    return if (w>0 && h>0) JSONArray().put(w).put(h) else null
                }
                sizes.put(dimensions("data-raw") ?: dimensions("") ?: JSONObject.NULL)
                alternatives.put(JSONArray(urls.drop(1)))
                img.replaceWith(TextNode("\n\n〔图 "+images.length()+"〕\n\n"))
            } else img.remove()
        }
        ArticleSource.format(body)
        body.select("p,h1,h2,h3,h4,h5,h6,pre,li,blockquote,figure").forEach { it.after(TextNode("\n\n")) }
        body.select("br").forEach { it.replaceWith(TextNode("\n")) }
        val text = body.wholeText().replace(Regex("\n{3,}"),"\n\n").trim()
        if (text.isBlank()) throw ReaderError("正文为空，未存入书库")
        val q = detail.optJSONObject("question")?.optString("id") ?: card.question
        val url = if (card.type=="article") "https://zhuanlan.zhihu.com/p/"+card.id
            else if (q.matches(Regex("[0-9]+"))) ZhihuSite.HOME+"question/$q/answer/"+card.id
            else ZhihuSite.HOME+"answer/"+card.id
        val origin = JSONObject().put("key",card.key).put("url",url).put("images",images)
            .put("alternatives",alternatives).put("imageSizes",sizes)
            .put("author",card.author).put("kind",card.kind)
        return JSONObject().put("title",card.title).put("text",text).put("origin",origin)
    }
}
