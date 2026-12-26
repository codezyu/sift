package app.sift.reader

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.text.style.QuoteSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Test

class MarkdownReaderTest {
    @Test fun zhihuExtractsFormulaBeforeNumberingPhotos() {
        val raw="""<p>前<img src="https://www.zhihu.com/equation?tex=x%2By" eeimg="1"/>后</p>
            <p><img eeimg="2" alt="\frac{a}{b}" src="broken"/></p>
            <img src="https://pic1.zhimg.com/photo.jpg">"""
        val card=ZhihuCard("article","7","公式","作者","",null,"",0)
        val saved=ZhihuFeed.article(card,JSONObject().put("id",7).put("content",raw))
        val text=saved.getString("text")
        check("前\\(x+y\\)后" in text && "\\[\\frac{a}{b}\\]" in text)
        check(saved.getJSONObject("origin").getJSONArray("images").length()==1 && "〔图 1〕" in text)
    }

    @Test fun commonSyntaxPreservesOffsetsAndCode()=runBlocking {
        val raw="# 题目📖\n\n> **粗体**和*斜体*\n\n- [引用](https://example.org)\n\n`\\(x\\)`\n\n```kt\n\\[y\\]\n```"
        val styled=MarkdownReader.render(raw,560,32f,Color.BLACK)
        check(styled.toString()==raw)
        check(styled.getSpans(0,raw.length,StyleSpan::class.java).size>=3)
        check(styled.getSpans(0,raw.length,TypefaceSpan::class.java).size==2)
        check(styled.getSpans(0,raw.length,QuoteSpan::class.java).isNotEmpty())
        val link=styled.getSpans(0,raw.length,ReadingLink::class.java).single()
        check(styled.getSpanStart(link)==raw.indexOf("引用") && link.url=="https://example.org")
        check(styled.getSpans(0,raw.length,FormulaSpan::class.java).isEmpty())
    }

    @Test fun offlineFormulaDrawsAndFitsColumn()=runBlocking {
        val raw="📕 \\(x^2+y^2\\) 与 \$a_1\$\n\n\\[\n\\frac{a}{b}\n\\]\n\n$$\\sqrt{x}$$\n\n末尾"
        val text=MarkdownReader.render(raw,100,36f,Color.BLACK)
        val math=text.getSpans(0,text.length,FormulaSpan::class.java)
        check(math.size==4) { "Parsed formulas: "+math.map { it.tex } }
        check(math.count { it.display }==2)
        check(text.length==raw.length && text.toString().indexOf("末尾")==raw.indexOf("末尾"))
        val bitmap=Bitmap.createBitmap(160,160,Bitmap.Config.ARGB_8888)
        val canvas=Canvas(bitmap)
        val paint=Paint().apply { textSize=36f }
        math.forEach { span ->
            val a=text.getSpanStart(span)
            val b=text.getSpanEnd(span)
            val fm=Paint.FontMetricsInt()
            check(span.getSize(paint,text,a,b,fm) in 1..100)
            bitmap.eraseColor(Color.TRANSPARENT)
            span.draw(canvas,text,a,b,0f,0,-fm.ascent,160,paint)
            val pixels=IntArray(160*160)
            bitmap.getPixels(pixels,0,160,0,0,160,160)
            check(pixels.any { Color.alpha(it)>0 })
        }
    }

    @Test fun zhihuEquationTagsAndCurrencyStayIntact()=runBlocking {
        val raw="原价 \$20，现价 \$10。\n\n\\[E=mc^2 \\tag{1}\\]"
        val styled=MarkdownReader.render(raw,400,32f,Color.BLACK)
        val math=styled.getSpans(0,styled.length,FormulaSpan::class.java).single()
        check(styled.getSpanStart(math)==raw.indexOf("\\[") && styled.toString()==raw)
    }

    @Test fun markdownMediaLinksAndCodeStayDistinct()=runBlocking {
        val raw="![照片](https://media.example.org/photo.png)\n\n[课程](https://media.example.org/lesson.mp4?part=2)\n\nhttps://media.example.org/audio.mp3\n\n`https://media.example.org/code.mp4`"
        val text=MarkdownReader.render(raw,600,40f,Color.BLACK)
        val links=text.getSpans(0,text.length,ReadingLink::class.java)
        check(links.map { it.kind }==listOf(MediaKind.IMAGE,MediaKind.VIDEO,MediaKind.AUDIO))
        check(links[1].label=="课程")
        check(text.toString()==raw)
    }

    @Test fun webSourcesKeepRelativePicturesAndMediaTypes()=runBlocking {
        val html="""<article><h2>测试</h2><p>${"内容".repeat(60)}</p>
            <img src="/photo.jpg"><video><source src="/stream"></video><audio src="/sound.mp3"></audio></article>"""
        val source=WebSource.extract(html,"https://example.org/post","文章").getString("text")
        val styled=MarkdownReader.render(source,640,40f,Color.BLACK)
        val links=styled.getSpans(0,styled.length,ReadingLink::class.java)
        check(links.map { it.kind }==listOf(MediaKind.IMAGE,MediaKind.VIDEO,MediaKind.AUDIO)) { source }
        check(links[0].url=="https://example.org/photo.jpg")
    }
}
