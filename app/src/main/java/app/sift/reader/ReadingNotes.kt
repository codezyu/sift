package app.sift.reader

import android.graphics.Color
import android.text.SpannableString
import android.text.Spanned
import android.text.style.*
import org.json.JSONArray
import org.json.JSONObject

class ReadingNotes(val body:String, children:List<Pair<Int,JSONObject>>, density:Float) {
    private data class Insert(val index:Int,val anchor:Int,val begin:Int,val end:Int)
    private val inserts = mutableListOf<Insert>()
    val display: SpannableString
    init {
        val out = StringBuilder()
        var offset = 0
        val notes = children.map { (index,child) ->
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
            val focus = child.optString("quote").replace('\n',' ').take(24)
            val question = child.optString("question").ifBlank { "深入理解「$focus」" }
            val answer = child.getJSONArray("versions").getJSONObject(child.getInt("head"))
                .getString("text").replace('\n',' ')
            out.append("\n\n").append("问  ").append(question.take(90))
                .append("\n").append("答  ").append(answer.take(140))
                .append(if (answer.length>140) "…   查看 ›" else "   查看 ›")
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
    fun sourceOffset(position:Int):Int = position-inserts.sumOf {
        (position-it.begin).coerceIn(0,it.end-it.begin)
    }
    fun displayOffset(position:Int):Int = position+inserts.filter { it.anchor<position }.sumOf { it.end-it.begin }
    fun childAt(position:Int) = inserts.firstOrNull { position in it.begin until it.end }?.index
}
