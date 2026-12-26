package app.sift.reader

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.view.View
import android.widget.TextView
import android.widget.ScrollView
import android.text.style.*
import kotlinx.coroutines.*
import org.commonmark.ext.gfm.strikethrough.Strikethrough
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.node.*
import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.Parser
import ru.noties.jlatexmath.JLatexMathDrawable
import kotlin.math.roundToInt

/** Keep every UTF-16 offset: the mark is hidden visually but remains valid source for research. */
internal class MarkdownMark(private val replacement:String=""):ReplacementSpan() {
    override fun getSize(paint:Paint,text:CharSequence,start:Int,end:Int,fm:Paint.FontMetricsInt?)=
        paint.measureText(replacement).roundToInt()
    override fun draw(canvas:Canvas,text:CharSequence,start:Int,end:Int,x:Float,top:Int,y:Int,bottom:Int,paint:Paint) {
        if (replacement.isNotEmpty()) canvas.drawText(replacement,x,y.toFloat(),paint)
    }
}

internal class FormulaSpan(val tex:String,val display:Boolean,private val math:JLatexMathDrawable,width:Int):ReplacementSpan() {
    val drawnWidth=minOf(width,math.intrinsicWidth)
    private val scale=drawnWidth.toFloat()/math.intrinsicWidth
    private val height=(math.intrinsicHeight*scale).roundToInt().coerceAtLeast(1)
    private val depth=(math.icon().iconDepth*scale).roundToInt()
    private val advance=if (display) width else drawnWidth

    init { math.setBounds(0,0,drawnWidth,height) }

    override fun getSize(paint:Paint,text:CharSequence,start:Int,end:Int,fm:Paint.FontMetricsInt?):Int {
        if (fm!=null) {
            fm.ascent=minOf(paint.fontMetricsInt.ascent,depth-height)
            fm.descent=maxOf(paint.fontMetricsInt.descent,depth)
            fm.top=fm.ascent
            fm.bottom=fm.descent
        }
        return advance
    }
    override fun draw(canvas:Canvas,text:CharSequence,start:Int,end:Int,x:Float,top:Int,y:Int,bottom:Int,paint:Paint) {
        val saved=canvas.save()
        try {
            canvas.translate(x+(advance-drawnWidth)/2f,(y+depth-height).toFloat())
            math.draw(canvas)
        } finally { canvas.restoreToCount(saved) }
    }
}

internal class ReadingLink(val url:String,val label:String,val kind:MediaKind?=null):UnderlineSpan()

internal object MarkdownReader {
    private val parser=Parser.builder()
        .extensions(listOf(StrikethroughExtension.create()))
        .includeSourceSpans(IncludeSourceSpans.BLOCKS_AND_INLINES).build()
    private val standalone=Regex("""(?m)^https://[^\s<>]+$""")
    private val heading=Regex("""^#{1,6}[ \t]+""")
    private val bullet=Regex("""^ *[-+*](?=[ \t])""")
    private val quote=Regex("""^ *> ?""")
    private val mathOpen=Regex("""(?<!\\)(\\\(|\\\[|\$\$|\$(?![\s$])|\\begin\{(?:equation|align|aligned|gather|gathered|multline|cases|matrix|pmatrix|bmatrix)\*?\})""")
    private val equationEnv=Regex("""\\(?:begin|end)\{equation\*?\}""")
    private val starredEnv=Regex("""\\(begin|end)\{(align|gather|multline)\*\}""")
    private val numberTag=Regex("""\\tag\*?\{([^{}]+)\}""")
    private fun forTypesetting(tex:String)=tex.replace(equationEnv,"")
        .replace(starredEnv) { "\\"+it.groupValues[1]+"{"+it.groupValues[2]+"}" }
        .replace(numberTag) { "\\quad ("+it.groupValues[1]+")" }

    private const val FLAGS=Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
    private data class Formula(val start:Int,val end:Int,val tex:String,val block:Boolean)

    private fun formulas(raw:String,code:BooleanArray):List<Formula> = buildList {
        var from=0
        while (from<raw.length) {
            val candidate=mathOpen.find(raw,from) ?: break
            val a=candidate.range.first
            val open=candidate.value
            val content=a+open.length
            from=content
            if (code[a]) continue
            val close=when (open) {
                "\\(" -> "\\)"
                "\\[" -> "\\]"
                "$","$$" -> open
                else -> open.replace("begin","end")
            }
            var b=raw.indexOf(close,content)
            while (b>0 && raw[b-1]=='\\' && open.startsWith('$')) b=raw.indexOf(close,b+close.length)
            if (b<=content) continue
            if (open=="$" && (raw[b-1].isWhitespace() || raw.getOrNull(b+1)?.isDigit()==true ||
                    raw.getOrNull(b+1)=='$' || raw.substring(content,b).contains('\n'))) continue
            val end=b+close.length
            if ((content until end).any { code[it] }) continue
            val tex=if (open.startsWith("\\begin")) raw.substring(a,end) else raw.substring(content,b).trim()
            if (tex.isBlank()) continue
            val ownLine=raw.substring(raw.lastIndexOf('\n',a)+1,a).isBlank() &&
                raw.substring(end,raw.indexOf('\n',end).let { if(it<0) raw.length else it }).isBlank()
            add(Formula(a,end,tex,ownLine && open!="$" && open!="\\("))
            from=end
        }
    }

    private fun nodes(root:Node):List<Node> = buildList {
        val stack=ArrayDeque<Node>()
        stack.add(root)
        while (stack.isNotEmpty()) {
            val node=stack.removeLast()
            if (node !is Text && node.sourceSpans.isNotEmpty()) add(node)
            var child=node.lastChild
            while (child!=null) {
                stack.add(child)
                child=child.previous
            }
        }
    }

    private fun media(text:SpannableString,start:Int,end:Int,url:String,label:String,kind:MediaKind) {
        val title=when (kind) {
            MediaKind.AUDIO -> "▶ 播放音频"
            MediaKind.VIDEO -> "▶ 播放视频"
            MediaKind.IMAGE -> "图片"
        }
        val caption=label.takeUnless { it==url || it.isBlank() || it==title.removePrefix("▶ ") }
        val shown=title+(caption?.let { " · "+it.take(12) }.orEmpty())
        text.setSpan(ReadingLink(url,caption ?: title,kind),start,end,FLAGS)
        text.setSpan(ForegroundColorSpan(Color.rgb(158,66,43)),start,end,FLAGS)
        text.setSpan(MarkdownMark(shown),start,end,FLAGS)
    }

    suspend fun render(raw:String,width:Int,size:Float,color:Int):SpannableString {
        val blocks=nodes(parser.parse(raw))
        val codeMask=BooleanArray(raw.length)
        for (n in blocks) if (n is Code || n is FencedCodeBlock || n is IndentedCodeBlock) {
            for (s in n.sourceSpans) codeMask.fill(true,s.inputIndex,s.inputIndex+s.length)
        }
        val formulas=formulas(raw,codeMask)
        val normalized=StringBuilder(raw)
        for (eq in formulas) {
            for (i in eq.start until eq.end) if (raw[i]=='\n' || raw[i]=='\r') normalized[i]=' '
        }
        val output=SpannableString(normalized)
        fun decorate(span:Any,start:Int,end:Int) {
            if (start<end && end<=raw.length) output.setSpan(span,start,end,FLAGS)
        }
        fun hide(start:Int,end:Int)=decorate(MarkdownMark(),start,end)
        fun styleCode(a:Int,b:Int) {
            decorate(TypefaceSpan("monospace"),a,b)
            decorate(BackgroundColorSpan(Color.rgb(240,234,222)),a,b)
            decorate(RelativeSizeSpan(.91f),a,b)
        }
        for (n in blocks) {
            val lines=n.sourceSpans
            val a=lines.first().inputIndex
            val b=lines.last().let { it.inputIndex+it.length }
            if (a>=b || b>raw.length) continue
            if (n !is Block && formulas.any { a>=it.start && a<it.end }) continue
            when (n) {
                is Heading -> {
                    val first=raw.substring(a,a+lines.first().length)
                    heading.find(first)?.let { hide(a,a+it.value.length) }
                    if (lines.size>1 && raw.substring(lines.last().inputIndex,b).trim().all { it=='=' || it=='-' })
                        hide(lines.last().inputIndex,b)
                    decorate(StyleSpan(Typeface.BOLD),a,b)
                    decorate(RelativeSizeSpan(when(n.level) { 1->1.42f; 2->1.26f; else->1.12f }),a,b)
                }
                is StrongEmphasis,is Emphasis,is Strikethrough -> {
                    val count=if (n is Emphasis) 1 else 2
                    if (b-a<=2*count) continue
                    hide(a,a+count)
                    hide(b-count,b)
                    decorate(when(n) {
                        is Strikethrough -> StrikethroughSpan()
                        is Emphasis -> StyleSpan(Typeface.ITALIC)
                        else -> StyleSpan(Typeface.BOLD)
                    },a+count,b-count)
                }
                is Code -> {
                    val count=raw.substring(a,b).takeWhile { it=='`' }.length
                    hide(a,a+count)
                    hide(b-count,b)
                    styleCode(a+count,b-count)
                }
                is FencedCodeBlock -> {
                    hide(a,a+lines.first().length)
                    val end=if (n.closingFenceLength!=null) lines.last().inputIndex else b
                    hide(end,b)
                    if (lines.size>1) styleCode(lines[1].inputIndex,end)
                }
                is IndentedCodeBlock -> styleCode(a,b)
                is BlockQuote -> {
                    for (line in lines) {
                        val i=line.inputIndex
                        quote.find(raw.substring(i,i+line.length))?.let { hide(i,i+it.value.length) }
                    }
                    decorate(QuoteSpan(Color.rgb(186,117,86), (size*.09f).toInt(), (size*.5f).toInt()),a,b)
                }
                is ListItem -> bullet.find(raw.substring(a,a+lines.first().length))?.let {
                    decorate(MarkdownMark("•"),a+it.value.length-1,a+it.value.length)
                }
                is ThematicBreak -> decorate(MarkdownMark("──────"),a,b)
                is Link,is Image -> {
                    val url=if (n is Link) n.destination else (n as Image).destination
                    if (Uri.parse(url).scheme !in listOf("http","https")) continue
                    val left=n.firstChild?.sourceSpans?.firstOrNull()?.inputIndex
                    val right=n.lastChild?.sourceSpans?.lastOrNull()?.let { it.inputIndex+it.length }
                    val hint=if (n is Link) n.title else (n as Image).title
                    val kind=mediaKind(url,n is Image,hint)
                    if (kind!=null) {
                        val label=if (left!=null && right!=null) raw.substring(left,right) else ""
                        media(output,a,b,url,label,kind)
                    } else if (left!=null && right!=null) {
                        hide(a,left)
                        hide(right,b)
                        decorate(ReadingLink(url,raw.substring(left,right)),left,right)
                        decorate(ForegroundColorSpan(Color.rgb(158,66,43)),left,right)
                    }
                }
            }
        }
        for (match in standalone.findAll(raw)) {
            val start=match.range.first
            if (codeMask[start] || formulas.any { start>=it.start && start<it.end }) continue
            val kind=mediaKind(match.value) ?: continue
            media(output,start,start+match.value.length,match.value,"",kind)
        }
        for (eq in formulas) {
            currentCoroutineContext().ensureActive()
            val math=try {
                synchronized(JLatexMathDrawable::class.java) {
                    JLatexMathDrawable.builder(forTypesetting(eq.tex)).textSize(size).color(color).build()
                }
            } catch (_:Exception) { continue }
            if (math.intrinsicWidth>0 && math.intrinsicHeight>0)
                decorate(FormulaSpan(eq.tex,eq.block,math,width),eq.start,eq.end)
        }
        return output
    }
}

// Styling is separate from storage. The source and all research offsets stay unchanged.
internal fun TextView.renderReadingMarkdown(scope:CoroutineScope,reader:ScrollView?=null,ready:()->Unit={}) {
    val original=text
    val raw=original.toString()
    if (!raw.contains("https://") && raw.none { it in "#*_`~>[-+!$\\<" }) {
        post { if (isAttachedToWindow) ready() }
        return
    }
    post {
        val column=width-totalPaddingLeft-totalPaddingRight
        if (!isAttachedToWindow || column<=0 || text!==original) return@post
        val size=textSize
        val ink=currentTextColor
        val job=scope.launch {
            val formatted=try {
                withContext(Dispatchers.Default) { MarkdownReader.render(raw,column,size,ink) }
            } catch (e:CancellationException) { throw e }
            catch (_:Exception) { ready(); return@launch }
            if (!isAttachedToWindow || text!==original) return@launch
            // Don't move the handles or the selection popup while the reader is asking a question.
            while (this@renderReadingMarkdown is ReadingText && selectedRange!=null) delay(100)
            if (!isAttachedToWindow || text!==original) return@launch
            if (formatted.getSpans(0,formatted.length,Any::class.java).isEmpty()) {
                ready()
                return@launch
            }
            if (original is Spanned) {
                TextUtils.copySpansFrom(original,0,original.length,CharacterStyle::class.java,formatted,0)
                TextUtils.copySpansFrom(original,0,original.length,ParagraphStyle::class.java,formatted,0)
            }
            val old=layout
            val y=reader?.scrollY ?: 0
            val line=old?.getLineForVertical((y-top-totalPaddingTop).coerceAtLeast(0)) ?: 0
            val anchor=old?.getLineStart(line) ?: 0
            val baseline=old?.getLineTop(line) ?: 0
            setText(formatted,TextView.BufferType.SPANNABLE)
            post {
                if (isAttachedToWindow) {
                    if (reader!=null && reader.scrollY==y && y>top && layout!=null) {
                        reader.scrollBy(0,layout.getLineTop(layout.getLineForOffset(anchor))-baseline)
                    }
                    ready()
                }
            }
        }
        addOnAttachStateChangeListener(object:View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view:View) {}
            override fun onViewDetachedFromWindow(view:View) {
                job.cancel()
                view.removeOnAttachStateChangeListener(this)
            }
        })
    }
}
