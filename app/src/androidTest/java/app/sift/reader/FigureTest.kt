package app.sift.reader

import android.app.Dialog
import android.graphics.Bitmap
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
import org.json.JSONObject
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger

class FigureTest {
    @Test fun imageRendersAtModelPositionWithoutCredentials() {
        val notes = ReadingNotes("第一段\n\n〔配图 1〕\n\n第二段",emptyList(),1f)
        val images = JSONObject("""{"figures":[{"image":"https://images.example.org/chart.png","url":"https://example.org/source"}]}""")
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
                host.renderImages(article,images,TextView(host),notes,loader)
            }
            var loaded=false
            val deadline=android.os.SystemClock.elapsedRealtime()+5000
            while (!loaded && android.os.SystemClock.elapsedRealtime()<deadline) {
                Thread.sleep(50)
                scenario.onActivity {
                    val text=article.text as Spannable
                    val span=text.getSpans(0,text.length,ResearchPicture::class.java).singleOrNull()
                    if (span!=null) {
                        check(text.getSpanStart(span)==notes.body.indexOf("〔配图"))
                        check(span.pageUrl=="https://example.org/source")
                        check(span.drawable.bounds.width()>0)
                        loaded=true
                    }
                }
            }
            scenario.onActivity { dialog.dismiss() }
            loader.shutdown()
            check(loaded && calls.get()==1)
        }
    }
}
