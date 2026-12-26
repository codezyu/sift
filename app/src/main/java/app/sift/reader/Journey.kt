package app.sift.reader

import org.json.JSONArray
import org.json.JSONObject

/** Visits use durable keys. The parent chain describes the research, not the Back button. */
internal object Journey {
    fun path(pages:JSONArray,index:Int):List<Int> {
        val path=linkedSetOf<Int>()
        var n=index
        while (n in 0 until pages.length() && path.add(n)) n=pages.getJSONObject(n).optInt("parent",-1)
        return path.toList().asReversed()
    }

    fun locate(text:String,offset:Int,sample:String):Int? {
        if (sample.isBlank()) return null
        if (offset>=0 && text.startsWith(sample,offset)) return offset
        val match=text.indexOf(sample)
        return match.takeIf { it>=0 && it==text.lastIndexOf(sample) }
    }

    fun answer(text:String):String {
        val plain=text.trim()
        if (plain.length<=220) return plain
        val stop=plain.indexOfAny(charArrayOf('。','！','？','\n','.','!','?'),110)
        return if (stop<0) plain else plain.substring(0,stop+1).trimEnd()
    }

    fun recap(pages:JSONArray,index:Int):String {
        val path=path(pages,index)
        return buildString {
            val root=pages.getJSONObject(path.first())
            append("起点　").append(root.getString("title"))
            val first=path.getOrNull(1)?.let { pages.getJSONObject(it) } ?: root
            val question=root.optString("question").ifBlank { first.optString("question") }
            if (question.isNotBlank()) append("\n\n最初的问题\n").append(question)
            else if (first.has("quote")) append("\n\n出发原句\n").append(first.optString("quote").take(160))
            for (n in path.drop(1).takeLast(4)) {
                val p=pages.getJSONObject(n)
                val parent=pages.getJSONObject(p.getInt("parent"))
                val adopted=adoptedBy(parent,n)
                append("\n\n").append(if (adopted) "已采纳 · " else "已回答 · ")
                append(p.getString("title")).append("\n")
                val body=p.getJSONArray("versions").getJSONObject(p.getInt("head")).getString("text")
                append(answer(body))
            }
            append("\n\n当前　").append(pages.getJSONObject(index).getString("title"))
        }
    }

    private fun adoptedBy(parent:JSONObject,index:Int):Boolean {
        val versions=parent.getJSONArray("versions")
        var n=parent.getInt("head")
        while(n>=0) {
            val v=versions.getJSONObject(n)
            if (v.optJSONObject("source")?.optInt("page",-1)==index) return true
            n=v.optInt("previous",-1)
        }
        return false
    }
}
