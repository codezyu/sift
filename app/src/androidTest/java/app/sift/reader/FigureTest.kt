package app.sift.reader

import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.view.View
import android.widget.LinearLayout
import android.text.Spannable
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import coil.ImageLoader
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import org.json.JSONObject
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger

class FigureTest {
    @Test fun fullWidthImageKeepsTextGuttersAndBothEdgesAreTappable() {
        ActivityScenario.launch(ReaderActivity::class.java).use { screen ->
            screen.onActivity { host ->
                val card=ZhihuCard("article","89","测试","作者","",null,"",0)
                val html="""<p>图前文字</p><img src="https://pic.zhimg.com/a.png" width="12" height="12"
                    data-rawwidth="400" data-rawheight="300"><p>图后文字</p>"""
                val articleData=ZhihuFeed.article(card,JSONObject().put("id","89").put("content",html))
                val marker="〔图 1〕"
                val body=articleData.getString("text")
                val notes=ReadingNotes(body,emptyList(),host.resources.displayMetrics.density)
                val gutter=50
                val width=640
                val column=width-2*gutter
                val article=ReadingText(host).apply {
                    textSize=18f
                    includeFontPadding=false
                    setText(body,TextView.BufferType.SPANNABLE)
                    setArticleGutter(gutter,1.85f)
                    reserveImageSpace(notes,articleData.getJSONObject("origin").getJSONArray("imageSizes"))
                }
                val page=LinearLayout(host).apply {
                    orientation=LinearLayout.VERTICAL
                    setPadding(gutter,0,gutter,0)
                    clipToPadding=false
                    addView(article,LinearLayout.LayoutParams(-1,-2).apply {
                        leftMargin=-gutter
                        rightMargin=-gutter
                    })
                }
                val src=Bitmap.createBitmap(40,30,Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
                val pic=ArticlePicture(BitmapDrawable(host.resources,src),"https://pic.zhimg.com/a.png",width,column)
                val start=body.indexOf(marker)
                fun layoutPage() {
                    page.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED))
                    page.layout(0,0,width,page.measuredHeight)
                }
                layoutPage()
                val spans=article.text as Spannable
                val waiting=spans.getSpans(start,start+marker.length,WaitingPicture::class.java).single()
                check(waiting.drawable.bounds.height()==480)
                val reserved=page.height
                spans.removeSpan(waiting)
                article.insertPicture(pic,start,start+marker.length)
                layoutPage()
                check(page.height==reserved)
                check(article.width==width && article.layout.width==column && article.totalPaddingLeft==gutter)
                val layout=article.layout
                val line=layout.getLineForOffset(start)
                val height=layout.getLineBottom(line)-layout.getLineTop(line)
                check(pic.drawable.bounds.height()==480)
                check(height in 480 until 480+article.lineHeight)
                val y=article.totalPaddingTop+layout.getLineTop(line)+240
                val output=Bitmap.createBitmap(width,page.height,Bitmap.Config.ARGB_8888)
                page.draw(Canvas(output))
                for (x in listOf(1,width/2,width-2)) {
                    check(output.getPixel(x,y)==Color.BLUE)
                    check(article.pictureAt(x.toFloat(),y.toFloat())===pic)
                }
                check(article.pictureAt(10f,article.totalPaddingTop+8f)==null)
                val tall=ArticlePicture(BitmapDrawable(host.resources,
                    Bitmap.createBitmap(20,240,Bitmap.Config.ARGB_8888)),"tall",width,column)
                check(tall.drawable.bounds.height()==width*12)
            }
        }
    }

    @Test fun imageRendersAtModelPositionWithoutCredentials()=renderImage(false)
    @Test fun markdownPhotoAndFormulaKeepOriginalSelectionOffsets()=renderImage(true)

    private fun renderImage(markdown:Boolean) {
        val marker=if (markdown) "![插图](https://images.example.org/chart.png)" else "〔配图 1〕"
        val notes = ReadingNotes("第一段 \\(a^2\\)\n\n$marker\n\n第二段",emptyList(),1f)
        val images = if (markdown) JSONObject() else
            JSONObject("""{"figures":[{"image":"https://images.example.org/chart.png","url":"https://example.org/source"}]}""")
        val scope=MainScope()
        val pixels = ByteArrayOutputStream().use { stream ->
            val bitmap=Bitmap.createBitmap(40,30,Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(android.graphics.Color.BLUE)
            bitmap.compress(Bitmap.CompressFormat.PNG,100,stream)
            bitmap.recycle()
            stream.toByteArray()
        }
        val calls=AtomicInteger()
        val client=OkHttpClient.Builder().addInterceptor { chain ->
            val request=chain.request()
            check(request.url.toString()=="https://images.example.org/chart.png")
            for (name in listOf("Authorization","Cookie","Referer")) check(request.header(name)==null)
            calls.incrementAndGet()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(pixels.toResponseBody("image/png".toMediaType())).build()
        }.build()
        val instrument=InstrumentationRegistry.getInstrumentation()
        val loader=ImageLoader.Builder(instrument.targetContext).okHttpClient(client)
            .diskCache(null).memoryCache(null).build()
        ActivityScenario.launch(ReaderActivity::class.java).use { scenario ->
            lateinit var article:ReadingText
            lateinit var dialog:Dialog
            scenario.onActivity { host ->
                article=ReadingText(host).apply { setText(notes.display,TextView.BufferType.SPANNABLE) }
                dialog=Dialog(host)
                dialog.setContentView(article)
                dialog.show()
            }
            instrument.waitForIdleSync()
            scenario.onActivity { host ->
                article.renderReadingMarkdown(scope) {
                    host.renderImages(article,images,TextView(host),notes,loader)
                }
            }
            var loaded=false
            val deadline=android.os.SystemClock.elapsedRealtime()+5000
            while (!loaded && android.os.SystemClock.elapsedRealtime()<deadline) {
                Thread.sleep(50)
                scenario.onActivity {
                    val text=article.text as Spannable
                    val span=text.getSpans(0,text.length,WebPicture::class.java).singleOrNull()
                    if (span!=null) {
                        check(text.getSpanStart(span)==notes.body.indexOf(marker))
                        check(text.getSpanEnd(span)==notes.body.indexOf(marker)+marker.length)
                        check(text.getSpans(0,text.length,FormulaSpan::class.java).size==1)
                        check(text.toString()==notes.body)
                        if (!markdown) check(span is ResearchPicture && span.pageUrl=="https://example.org/source")
                        check(span.drawable.bounds.width()==article.width)
                        loaded=true
                    }
                }
            }
            scenario.onActivity { dialog.dismiss() }
            scope.cancel()
            loader.shutdown()
            check(loaded && calls.get()==1)
        }
    }
}
