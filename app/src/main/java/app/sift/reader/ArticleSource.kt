package app.sift.reader

import android.net.Uri
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode

// Convert supported source structure before stripping HTML. Existing books keep their original text.
internal object ArticleSource {
    private fun equation(el:Element):String? {
        val src=sequenceOf("data-actualsrc","data-original","data-src","src")
            .map { Uri.parse(el.attr(it)) }.firstOrNull { it.path=="/equation" && it.isHierarchical }
        val tex=el.attr("data-tex").ifBlank { src?.getQueryParameter("tex").orEmpty() }
            .ifBlank { if (src!=null || el.hasAttr("eeimg")) el.attr("alt") else "" }.trim()
        if (tex.isBlank()) return null
        val block=el.attr("eeimg")=="2" || tex.startsWith("\\displaystyle") ||
            tex.startsWith("\\begin{") || tex.contains("\\tag{")
        return if (block) "\n\n\\[$tex\\]\n\n" else "\\($tex\\)"
    }

    fun equations(root:Element) {
        for (el in root.select("img,script[type^=math/tex],math")) {
            if (el.parents().any { it.normalName()=="pre" || it.normalName()=="code" }) continue
            val source=when (el.normalName()) {
                "img" -> equation(el)
                "script" -> el.data().takeIf { it.isNotBlank() }?.let {
                    if (el.attr("type").contains("display")) "\n\n\\[$it\\]\n\n" else "\\($it\\)"
                }
                else -> el.selectFirst("annotation[encoding=application/x-tex]")?.text()?.let {
                    if (el.attr("display")=="block") "\n\n\\[$it\\]\n\n" else "\\($it\\)"
                }
            }
            if (source!=null) el.replaceWith(TextNode(source))
        }
    }

    fun media(root:Element,webImages:Boolean) {
        val query=if (webImages) "video,audio,img" else "video,audio"
        for (el in root.select(query)) {
            if (el.parents().any { it.normalName() in setOf("pre","code","audio","video") }) continue
            val src=el.selectFirst("source[src]") ?: el
            val url=listOf("data-original","data-src","src").firstNotNullOfOrNull { name ->
                val link=src.absUrl(name).ifBlank { src.attr(name) }
                WebSource.imageUrl(if (link.startsWith("//")) "https:$link" else link)
            } ?: continue
            val dest=url.replace("(","%28").replace(")","%29")
            val link=when (el.normalName()) {
                "audio" -> "[播放音频]($dest \"audio\")"
                "video" -> "[播放视频]($dest \"video\")"
                else -> "![图片]($dest)"
            }
            val parent=el.parent()
            val target=if (parent!=null && parent.normalName()=="a" && parent.childrenSize()==1 && parent.text().isBlank()) parent else el
            target.replaceWith(TextNode("\n\n$link\n\n"))
        }
    }

    fun format(root:Element) {
        for (el in root.select("h1,h2,h3,h4,h5,h6,strong,b,em,i,code,pre,blockquote,li,a[href]").reversed()) {
            if (el.parents().any { it.normalName()=="pre" }) continue
            fun wrap(left:String,right:String=left) {
                el.before(TextNode(left))
                el.after(TextNode(right))
            }
            when (val tag=el.normalName()) {
                "pre" -> el.replaceWith(TextNode("\n\n```\n"+el.wholeText().trimEnd()+"\n```\n\n"))
                "code" -> wrap("`")
                "strong","b" -> wrap("**")
                "em","i" -> wrap("*")
                "blockquote" -> el.prependText("> ")
                "li" -> el.prependText(if (el.parent()?.normalName()=="ol") (el.elementSiblingIndex()+1).toString()+". " else "- ")
                "a" -> {
                    val url=el.absUrl("href").ifBlank { el.attr("href") }
                    if (url.startsWith("https://") && el.text().isNotBlank() && el.text()!=url)
                        wrap("[","]("+url.replace(")","%29")+")")
                }
                else -> el.prependText("#".repeat(tag.last().digitToInt())+" ")
            }
        }
    }
}
