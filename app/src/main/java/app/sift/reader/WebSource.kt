package app.sift.reader

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import android.content.Context
import coil.ImageLoader
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.select.NodeVisitor
import okhttp3.HttpUrl
import okhttp3.Response
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

object WebSource {
    internal fun imageUrl(value:String):String? = publicUrl(value)?.toString()

    private fun publicUrl(value:String):HttpUrl? {
        val parsed=value.toHttpUrlOrNull() ?: return null
        if (!parsed.isHttps || parsed.port!=443 || parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null
        val host=parsed.host.trimEnd('.')
        if (!host.contains('.') || host.endsWith(".local") || host.endsWith(".localhost") ||
            host.contains(':') || host.all { it.isDigit() || it=='.' }) return null
        return parsed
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

    // Stream from the same public endpoints as article pictures without the picture byte limit.
    internal val mediaHttp by lazy {
        http.newBuilder().callTimeout(0,TimeUnit.SECONDS).addInterceptor { chain ->
            if (publicUrl(chain.request().url.toString())==null) throw java.io.IOException("不可用的媒体地址")
            chain.proceed(chain.request())
        }.build()
    }

    fun load(entry:JSONObject):JSONObject = load(entry) { request -> http.newCall(request).execute() }

    internal fun load(entry:JSONObject,fetch:(Request)->Response):JSONObject {
        val link=entry.getString("url")
        var url=publicUrl(link) ?: throw ReaderError("该链接不支持公开 HTTPS 阅读")
        val visited=mutableSetOf<HttpUrl>()
        repeat(6) {
            if (!visited.add(url)) throw ReaderError("原站跳转循环")
            val request=Request.Builder().url(url)
                .header("Accept","text/html,application/xhtml+xml")
                .header("Accept-Language","zh-CN,zh;q=0.9,en;q=0.7")
                .header("User-Agent","Sift/Android (article reader)").build()
            fetch(request).use { res ->
                if (res.isRedirect) {
                    val next=res.header("Location")?.let { url.resolve(it) }
                    url=next?.let { publicUrl(it.toString()) } ?: throw ReaderError("原站跳转地址不支持阅读")
                } else {
                    if (res.code!=200) throw ReaderError("原站返回 HTTP "+res.code)
                    val input=res.body ?: throw ReaderError("原站未返回内容")
                    val type=input.contentType()
                    if (type==null || (type.type+"/"+type.subtype) !in setOf("text/html","application/xhtml+xml"))
                        throw ReaderError("该来源不是 HTML 网页")
                    if (input.contentLength()>3_000_000 || input.source().request(3_000_001))
                        throw ReaderError("网页过大，无法提取正文")
                    val doc=Jsoup.parse(input.byteStream(),type.charset()?.name(),url.toString())
                    return article(doc,link,entry.optString("title"),url.host)
                }
            }
        }
        throw ReaderError("原站跳转次数过多")
    }

    fun extract(html:String,url:String,title:String):JSONObject =
        article(Jsoup.parse(html,url),url,title,android.net.Uri.parse(url).host.orEmpty())

    private val spaces=Regex("""[\s\u00a0]+""")
    private fun paragraphs(root:Element):String {
        val parts=mutableListOf<String>()
        val line=StringBuilder()
        fun flush() {
            val text=spaces.replace(line," ").trim()
            if (text.isNotEmpty()) parts.add(text)
            line.clear()
        }
        root.traverse(object:NodeVisitor {
            override fun head(node:Node,depth:Int) {
                if (node is TextNode) {
                    val value=node.wholeText
                    if (value.startsWith("\n\n") && value.endsWith("\n\n") && value.isNotBlank()) {
                        flush()
                        parts.add(value.trim())
                    } else line.append(value)
                }
                if (node is Element && (node.isBlock || node.normalName()=="br")) flush()
            }
            override fun tail(node:Node,depth:Int) {
                if (node is Element && node.isBlock) flush()
            }
        })
        flush()
        return parts.joinToString("\n\n")
    }

    private fun article(doc:Document,link:String,title:String,host:String):JSONObject {
        ArticleSource.equations(doc)
        doc.select("script,style,header,nav,footer,aside,form,noscript,iframe,template,[hidden],[aria-hidden=true],"+
            "[role=navigation],.m-zbTool,.u-moreText,.comments,#comments,.related,.recommend,.share,.advertisement").remove()
        doc.select("[style]").filter {
            val style=it.attr("style").lowercase().replace(" ","")
            "display:none" in style || "visibility:hidden" in style
        }.forEach { it.remove() }
        // Prefer the publisher's body, then semantic containers, then a cluster of prose paragraphs.
        fun best(candidates:Collection<Element>):Element? = candidates.asSequence().mapNotNull { region ->
            val length=paragraphs(region).length
            if (length !in 100..300000 || region.select("a").text().length>length/2) null else region to length
        }.maxByOrNull { it.second }?.first
        val region=best(doc.select("[itemprop=articleBody],.u-mainText,#js_content,#artibody,#articleContent,#content_views,"+
            "#article-content,.article-content,.article-body,.post-content,.entry-content,.rich_media_content,"+
            ".article_content,.article-detail,.news-content,.TRS_Editor,.markdown-body,.post_body,.content-detail"))
            ?: best(doc.select("article"))
            ?: best(doc.select("main,[role=main]"))
            ?: best(doc.select("p").filter { it.text().length>=30 && it.select("a").isEmpty() }
                .groupingBy { it.parent() }.eachCount().filterValues { it>=2 }.keys.filterNotNull())
            ?: throw ReaderError("未识别到可阅读的公开正文，网页可能需要登录或动态加载")
        ArticleSource.media(region,true)
        ArticleSource.format(region)
        val content=paragraphs(region)
        val origin=JSONObject().put("key","web:$link").put("url",link).put("kind","网页原文").put("author",host)
        return JSONObject().put("title",title.ifBlank { doc.title().ifBlank { host } })
            .put("text",content).put("origin",origin)
    }
}
