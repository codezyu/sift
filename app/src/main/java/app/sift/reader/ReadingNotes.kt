package app.sift.reader

import android.graphics.Color
import android.text.SpannableString
import android.text.Spanned
import android.text.style.*
import org.json.JSONArray
import org.json.JSONObject

class ReadingNotes(val body:String, children:List<Pair<Int,JSONObject>>, density:Float, fusion:JSONObject? = null) {
    companion object {
        val changeColor=Color.rgb(251,228,198)
        fun visibleBranches(pages:JSONArray,parent:Int,merged:Int):List<Pair<Int,JSONObject>> {
            val article=pages.getJSONObject(parent)
            val hidden=article.optLong("hideNotesThrough",-1L)
            val children = (0 until pages.length()).filter {
                pages.getJSONObject(it).optInt("parent",-1)==parent && !pages.getJSONObject(it).optBoolean("summary")
            }
            val adopted=mutableSetOf<Int>()
            val versions=article.getJSONArray("versions")
            var v=article.getInt("head")
            while (v>=0) {
                val revision=versions.getJSONObject(v)
                revision.optJSONObject("source")?.let { adopted.add(it.optInt("page",-1)) }
                v=revision.optInt("previous",-1)
            }
            val latest=children.groupBy {
                val p=pages.getJSONObject(it)
                p.optInt("focusStart",-1) to p.optString("quote")
            }.values.map { group ->
                group.maxWithOrNull(compareBy<Int> { pages.getJSONObject(it).optLong("askedAt",0L) }.thenBy { it })
            }.toSet()
            return children.filter { index ->
                index==merged || (index in latest && index !in adopted && pages.getJSONObject(index).optLong("askedAt",0L)>hidden)
            }.map { it to pages.getJSONObject(it) }
        }
    }
    private data class Insert(val index:Int,val anchor:Int,val begin:Int,val end:Int)
    private val inserts = mutableListOf<Insert>()
    private val answers=mutableListOf<Triple<Int,IntRange,Int>>()
    fun answerRange(a:Int,b:Int):Triple<Int,Int,Int>? {
        val (child,range,skip)=answers.firstOrNull { a in it.second && b-1 in it.second } ?: return null
        return Triple(child,a-range.first+skip,b-range.first+skip)
    }
    val display: SpannableString
    init {
        val out = StringBuilder()
        var offset = 0
        val notes = children.map { (index,child) ->
            if (fusion!=null && fusion.optInt("page",-1)==index) {
                return@map Triple((fusion.getInt("start")+fusion.getInt("length")).coerceIn(0,body.length),index,child)
            }
            val quote = child.optString("quote")
            val saved = child.optInt("focusStart",-1)
            val start = when {
                quote.isBlank() -> -1
                saved>=0 && body.startsWith(quote,saved) -> saved
                body.indexOf(quote) == body.lastIndexOf(quote) -> body.indexOf(quote)
                else -> -1
            }
            val anchor = if (start<0) body.length else
                body.indexOf("\n\n",start+quote.length).let { if (it<0) body.length else it }
            Triple(anchor,index,child)
        }.sortedBy { it.first }
        for ((anchor,index,child) in notes) {
            out.append(body,offset,anchor)
            offset=anchor
            val begin=out.length
            if (fusion!=null && fusion.optInt("page",-1)==index) {
                out.append("\n\n已融合 · 查看修改与来源  ›")
                inserts.add(Insert(-1,anchor,begin,out.length))
                continue
            }
            val focus = child.optString("quote").take(48).replace('\n',' ')
            val question = child.optString("question")
            out.append("\n\n").append(if(question.isBlank()) "关于「$focus」" else "我问　$question")
                .append("\n")
            if (index < -1) {
                out.append(child.getString("status"))
                inserts.add(Insert(index,anchor,begin,out.length))
                continue
            }
            val answer = child.getJSONArray("versions").getJSONObject(child.getInt("head")).getString("text")
            val shown=Journey.answer(answer)
            answers.add(Triple(index,out.length until out.length+shown.length,answer.indexOf(shown)))
            out.append(shown).append("   查看 ›")
            inserts.add(Insert(index,anchor,begin,out.length))
        }
        out.append(body,offset,body.length)
        display=SpannableString(out)
        for (entry in inserts) {
            val flags=Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            val from=entry.begin+2
            display.setSpan(ForegroundColorSpan(Color.rgb(127,70,48)),from,entry.end,flags)
            display.setSpan(RelativeSizeSpan(0.82f),from,entry.end,flags)
            display.setSpan(QuoteSpan(Color.rgb(202,128,92),(density*3).toInt(),(density*10).toInt()),from,entry.end,flags)
        }
    }
    // Inserts are sorted in both coordinate systems. Only the last preceding
    // insertion is needed, including when several answers share an anchor.
    private inline fun preceding(test:(Insert)->Boolean):Insert? {
        var lo=0
        var hi=inserts.size
        while (lo<hi) {
            val mid=(lo+hi) ushr 1
            if (test(inserts[mid])) lo=mid+1 else hi=mid
        }
        return inserts.getOrNull(lo-1)
    }
    fun sourceOffset(position:Int):Int {
        val note=preceding { it.begin<=position } ?: return position
        return note.anchor+(position-note.end).coerceAtLeast(0)
    }
    fun displayOffset(position:Int):Int {
        val note=preceding { it.anchor<position } ?: return position
        return position+(note.end-note.anchor)
    }
    private fun afterNotes(position:Int):Int {
        val note=preceding { it.anchor<=position } ?: return position
        return position+(note.end-note.anchor)
    }
    fun markProtected(marks:JSONArray?) {
        if (marks==null) return
        for (i in 0 until marks.length()) {
            val mark=marks.getJSONObject(i)
            val color=if (mark.getString("kind")=="lock") Mark.LOCK.tint else Mark.KEEP.tint
            var start=mark.getInt("start")
            val end=mark.getInt("end")
            if (start !in 0 until end || end>body.length) continue
            for (boundary in inserts.map { it.anchor }.filter { it>start && it<end }.distinct()+end) {
                val from=afterNotes(start)
                display.setSpan(BackgroundColorSpan(color),from,displayOffset(boundary),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                start=boundary
            }
        }
    }

    fun markChanges(old:String,start:Int,length:Int) {
        val end = start+length
        val priorEnd = old.length-(body.length-end)
        if (start !in 0..priorEnd || priorEnd>old.length || end>body.length) return
        val oldPart = old.substring(start,priorEnd)
        val newPart = body.substring(start,end)
        val changed = BooleanArray(length) { true }
        // Bound memory for whole-article rewrites. Ordinary paragraphs use
        // a character diff so edits in Chinese do not depend on whitespace.
        val m = oldPart.length
        if (m.toLong()*length<=400000 && m>0 && length>0) {
            val lcs = Array(m+1) { IntArray(length+1) }
            for (i in 1..m) for (j in 1..length) {
                lcs[i][j] = if (oldPart[i-1]==newPart[j-1]) 1+lcs[i-1][j-1] else maxOf(lcs[i-1][j],lcs[i][j-1])
            }
            var i=m
            var j=length
            while (i>0 && j>0) {
                if (oldPart[i-1]==newPart[j-1]) { changed[j-1]=false; i--; j-- }
                else if (lcs[i-1][j]>=lcs[i][j-1]) i-- else j--
            }
        } else {
            val lines = oldPart.lines().toHashSet()
            var index=0
            for (line in newPart.lines()) {
                if (line in lines) changed.fill(false,index,index+line.length)
                index+=line.length+1
            }
        }
        for (i in 1 until length) if (newPart[i].isLowSurrogate() && changed[i]!=changed[i-1]) {
            changed[i]=true
            changed[i-1]=true
        }
        var run = -1
        var cursor=0
        for (i in 0..length) {
            while (cursor<inserts.size && inserts[cursor].anchor<i+start) cursor++
            val boundary = cursor<inserts.size && inserts[cursor].anchor==i+start
            if (run>=0 && (i==length || !changed[i] || boundary)) {
                val from=afterNotes(start+run)
                val to=displayOffset(start+i)
                display.setSpan(BackgroundColorSpan(changeColor),from,to,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                display.setSpan(ForegroundColorSpan(Color.rgb(129,55,32)),from,to,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                run=-1
            }
            if (i<length && changed[i] && run<0) run=i
        }
    }
    fun childAt(position:Int) = preceding { it.begin<=position }?.takeIf { position<it.end }?.index
}
