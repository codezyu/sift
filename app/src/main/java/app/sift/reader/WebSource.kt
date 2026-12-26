package app.sift.reader

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import android.content.Context
import coil.ImageLoader
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

object WebSource {
    internal fun imageUrl(value:String):String? {
        val parsed=value.toHttpUrlOrNull() ?: return null
        if (!parsed.isHttps || parsed.port!=443 || parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null
        val host=parsed.host.trimEnd('.')
        if (!host.contains('.') || host.endsWith(".local") || host.endsWith(".localhost") ||
            host.contains(':') || host.all { it.isDigit() || it=='.' }) return null
        return parsed.toString()
    }

    @Volatile private var loader:ImageLoader?=null
    fun pictureLoader(context:Context):ImageLoader = loader ?: synchronized(this) {
        loader ?: ImageLoader.Builder(context.applicationContext)
            .okHttpClient(http.newBuilder().addInterceptor { chain ->
                val req=chain.request()
                if (imageUrl(req.url.toString())==null) throw java.io.IOException("非公开图片地址")
                val response=chain.proceed(req)
                if (!response.isSuccessful || response.body?.contentLength()?.let { it>16L*1024*1024 }==true ||
                    response.header("Content-Type")?.startsWith("image/",true)!=true) {
                    response.close()
                    throw java.io.IOException("图片不可用")
                }
                response
            }.build()).build().also { loader=it }
    }
    // No provider credentials, browser cookies or arbitrary redirect targets.
    private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .callTimeout(20,TimeUnit.SECONDS).dns(object : okhttp3.Dns {
            override fun lookup(hostname:String):List<InetAddress> = InetAddress.getAllByName(hostname).toList().also { addresses ->
                if (addresses.any { it.isLoopbackAddress || it.isSiteLocalAddress ||
                    it.isAnyLocalAddress || it.isLinkLocalAddress || it.isMulticastAddress ||
                    (it.address.size == 4 && it.address[0].toInt()==0) ||
                    (it.address.size == 16 && (it.address[0].toInt() and 254)==252) ||
                    (it.address.size == 4 && (it.address[0].toInt() and 255)==100 &&
                        (it.address[1].toInt() and 255) in 64..127) }) throw UnknownHostException()
            }
        }).build()

    fun load(entry:JSONObject):JSONObject {
        val link = entry.getString("url")
        val request = Request.Builder().url(link).get().build()
        require(request.url.isHttps && request.url.port==443 && request.url.username.isBlank() && request.url.password.isBlank())
        return http.newCall(request).execute().use { res ->
            require(res.code==200 && res.header("Content-Type").orEmpty().contains("text/html",true))
            val input = requireNotNull(res.body)
            require(!input.source().request(3_000_001))
            extract(input.string(),link,entry.optString("title"))
        }
    }

    fun extract(html:String,url:String,title:String):JSONObject {
        val doc = Jsoup.parse(html)
        doc.select("script,style,nav,footer,aside,form,noscript,[hidden],[aria-hidden=true]").remove()
        val main = doc.selectFirst("article") ?: doc.selectFirst("main,[role=main],.article-content,.post-content")
            ?: throw ReaderError("无法识别原文区域")
        val content = main.select("p,h2,h3,li,pre").filter { it.parents().none { p -> p.tagName() in setOf("li","pre") } }
            .map { it.text() }.filter { it.isNotBlank() }.joinToString("\n\n")
        require(content.length in 100..300000)
        val origin = JSONObject().put("key","web:$url").put("url",url).put("kind","网页原文")
            .put("author",android.net.Uri.parse(url).host)
        return JSONObject().put("title",title.ifBlank { doc.title().ifBlank { origin.getString("author") } })
            .put("text",content).put("origin",origin)
    }
}
