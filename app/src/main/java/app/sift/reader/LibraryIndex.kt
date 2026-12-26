package app.sift.reader

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray

internal data class LibraryBook(
    val index:Int, val key:String, val title:String, val tags:List<String>,
    val questions:Int, val body:String
) {
    val detail=buildList {
        for (tag in tags) add("#$tag")
        if (questions>0) add("$questions 个问题")
    }.joinToString("  ")
    val excerpt=body.take(120).replace('\n',' ')
}

// Keep references to the current text. Search never walks revision history or copies full articles.
internal class LibraryIndex(pages:JSONArray) {
    val books=buildList {
        val counts=IntArray(pages.length())
        for (i in pages.length()-1 downTo 0) {
            val item=pages.getJSONObject(i)
            val parent=item.optInt("parent",-1)
            if (parent>=0) {
                counts[parent]+=counts[i]+if (item.optBoolean("summary")) 0 else 1
                continue
            }
            val tags=item.optJSONArray("tags")
            val labels=if (tags==null) emptyList() else List(tags.length()) { tags.getString(it) }
            val body=item.getJSONArray("versions").getJSONObject(item.getInt("head")).getString("text")
            add(LibraryBook(i,bookKey(item,i),item.getString("title"),labels,counts[i],body))
        }
    }
    val tags=books.flatMap { it.tags }.distinct().sorted()

    suspend fun filter(input:String,tag:String?):List<LibraryBook> {
        val query=input.trim()
        if (query.isEmpty() && tag==null) return books
        val tagQuery=query.trimStart('#')
        val context=currentCoroutineContext()
        return books.filter { book ->
            context.ensureActive()
            val matches=when (tag) {
                null -> true
                "" -> book.tags.isEmpty()
                else -> tag in book.tags
            }
            matches && (query.isEmpty() || book.title.contains(query,true) ||
                book.tags.any { it.contains(tagQuery,true) } || book.body.contains(query,true))
        }
    }
}
