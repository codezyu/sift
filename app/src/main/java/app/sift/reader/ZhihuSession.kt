package app.sift.reader

import android.app.Application
import android.content.Context
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import androidx.webkit.CookieManagerCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.HttpsURLConnection
import kotlin.coroutines.resume

class SiftApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // This WebView store is reserved for Zhihu. Other links open externally.
        WebView.setDataDirectorySuffix("zhihu")
    }
}

object ZhihuSite {
    fun denial(body:String):Exception {
        val error = runCatching { JSONObject(body).optJSONObject("error") }.getOrNull()
        val text = error?.optString("message").orEmpty()
        val code = error?.optString("code")?.takeIf { it.matches(Regex("[0-9]{1,10}")) }
        val status = if (code==null) "403" else "403 · $code"
        return when {
            listOf("验证","验证码","异常请求","安全检查").any { text.contains(it) } ->
                LoginNeeded("知乎要求安全验证（$status）")
            text.contains("登录") -> LoginNeeded("知乎要求重新确认登录（$status）")
            listOf("付费","会员","权限","无权","不可见","已删除","被删除").any { text.contains(it) } ->
                ReaderError("知乎限制了此内容的阅读权限（$status）")
            else -> ReaderError("知乎拒绝了此次请求（$status），未说明具体原因。")
        }
    }
    const val HOME = "https://www.zhihu.com/"
    const val LOGIN = "https://www.zhihu.com/signin"
    const val ME = "https://www.zhihu.com/api/v4/me"
    fun allowed(uri: Uri): Boolean {
        val host = uri.host ?: return false
        return uri.scheme == "https" && uri.userInfo == null && uri.port in listOf(-1,443) &&
            (host == "zhihu.com" || host.endsWith(".zhihu.com")) &&
            uri.encodedAuthority == host + if (uri.port == 443) ":443" else ""
    }
    fun search(query: String): String = Uri.parse(HOME+"api/v4/search_v3?gk_version=gz-gaokao&t=general&correction=1&offset=0&limit=20&search_source=Normal").buildUpon()
        .appendQueryParameter("q",query).build().toString()
}

sealed class Account {
    data class SignedIn(val name: String) : Account()
    object SignedOut : Account()
    object Unavailable : Account()
    object Verification : Account()
}

class ZhihuSession(context: Context) {
    private val prefs = context.getSharedPreferences("zhihu-session",Context.MODE_PRIVATE)
    private val jar get() = CookieManager.getInstance()
    private val alias = "sift-zhihu-1"
    companion object {
        private val lock = Mutex()
        private const val SEALED = "sealed"
        private const val CLEARING = "clearing"
    }
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias,null) as? SecretKey)?.let { return it }
        val spec = KeyGenParameterSpec.Builder(alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore")
            .apply { init(spec) }.generateKey()
    }

    private suspend fun clearCookies() {
        suspendCancellableCoroutine<Unit> { c -> jar.removeAllCookies { c.resume(Unit) } }
        flush()
    }
    private suspend fun install(url: String, line: String) {
        suspendCancellableCoroutine<Unit> { c -> jar.setCookie(url,line) { c.resume(Unit) } }
    }
    suspend fun flush() = withContext(Dispatchers.IO) { jar.flush() }

    // The browser jar is authoritative while browsing. Only restore a cleanly
    // parked snapshot once, never a stale backup after a server-side logout.
    suspend fun resume() = lock.withLock { restoreJar() }
    private suspend fun restoreJar() {
        jar.setAcceptCookie(true)
        if (prefs.getBoolean(CLEARING,false)) {
            erase()
            return
        }
        val blob = prefs.getString(SEALED,null) ?: return
        val rows = withContext(Dispatchers.IO) {
            val bytes = Base64.decode(blob,Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE,key(),GCMParameterSpec(128,bytes,0,12))
            JSONArray(String(cipher.doFinal(bytes,12,bytes.size-12),Charsets.UTF_8))
        }
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val url = row.getString("url")
            if (ZhihuSite.allowed(Uri.parse(url))) install(url,row.getString("line"))
        }
        flush()
        check(prefs.edit().remove(SEALED).commit())
    }

    suspend fun park() = lock.withLock { archiveJar() }
    private suspend fun archiveJar() {
        flush()
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO)) return
        val rows = JSONArray()
        val origins = listOf(ZhihuSite.HOME,"https://zhuanlan.zhihu.com/",ZhihuSite.ME)
        val seen = mutableSetOf<String>()
        for (url in origins) {
            for (line in CookieManagerCompat.getCookieInfo(jar,url)) {
                // Keep the server's absolute expiry. Never turn session cookies
                // into persistent ones or restart a relative Max-Age timer.
                val parts = line.split(';')
                if (parts.drop(1).none { it.trim().startsWith("expires=",true) }) continue
                val saved = parts.filterNot { it.trim().startsWith("max-age=",true) }.joinToString(";")
                val identity = if (parts.drop(1).any { it.trim().startsWith("domain=",true) }) saved else url+saved
                if (seen.add(identity)) rows.put(JSONObject().put("url",url).put("line",saved))
            }
        }
        if (rows.length() == 0) return
        withContext(Dispatchers.IO) {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE,key())
            val blob = Base64.encodeToString(cipher.iv+cipher.doFinal(rows.toString().toByteArray()),Base64.NO_WRAP)
            check(prefs.edit().putString(SEALED,blob).commit())
        }
        // Do not delete cookies outside the sampled paths, or session cookies.
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val parts = row.getString("line").split(';')
            val attrs = parts.drop(1).filterNot { it.trim().startsWith("expires=",true) }
            install(row.getString("url"),parts[0].substringBefore("=")+"=; Max-Age=0; "+attrs.joinToString(";"))
        }
        flush()
    }

    // One session owner at a time: the account screen must not replace
    // cookies between an API request and processing its response.
    suspend fun fetch(url: String): JSONObject = lock.withLock {
        require(url.startsWith("https://www.zhihu.com/api/") && ZhihuSite.allowed(Uri.parse(url)))
        restoreJar()
        try {
            val cookies = jar.getCookie(url)?.takeIf { it.isNotBlank() }
                ?: throw LoginNeeded("登录知乎后，在这里阅读推荐内容。")
            val (status,updates,body) = withContext(Dispatchers.IO) {
                val conn = URL(url).openConnection() as HttpsURLConnection
                try {
                    conn.instanceFollowRedirects = false
                    conn.useCaches = false
                    conn.connectTimeout = 9000
                    conn.readTimeout = 16000
                    conn.setRequestProperty("Cookie",cookies)
                    conn.setRequestProperty("Accept","application/json")
                    conn.setRequestProperty("Referer",ZhihuSite.HOME)
                    val status = conn.responseCode
                    val updates = conn.headerFields.entries.filter {
                        it.key.equals("Set-Cookie",true)
                    }.flatMap { it.value }
                    val body = when(status) {
                        200 -> conn.inputStream.bufferedReader().use { it.readText() }
                        403 -> conn.errorStream?.bufferedReader()?.use { reader ->
                            val buffer = CharArray(8192)
                            String(buffer,0,reader.read(buffer).coerceAtLeast(0))
                        }.orEmpty()
                        else -> ""
                    }
                    Triple(status,updates,body)
                } finally { conn.disconnect() }
            }
            updates.forEach { install(url,it) }
            when (status) {
                200 -> if (!body.trimStart().startsWith("{")) throw LoginNeeded("请先完成知乎登录或验证。")
                401, in 300..399 -> throw LoginNeeded("知乎登录已失效，请重新登录。")
                403 -> throw ZhihuSite.denial(body)
                429 -> throw ReaderError("知乎请求过于频繁，请稍后刷新。")
                else -> throw ReaderError("知乎暂时无法加载（HTTP $status）")
            }
            withContext(Dispatchers.Default) { JSONObject(body) }
        } finally {
            withContext(kotlinx.coroutines.NonCancellable) { archiveJar() }
        }
    }

    suspend fun logout() = lock.withLock { erase() }
    private suspend fun erase() {
        check(prefs.edit().clear().putBoolean(CLEARING,true).commit())
        clearCookies()
        WebStorage.getInstance().deleteAllData()
        withContext(Dispatchers.IO) {
            KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(alias) }
        }
        check(prefs.edit().clear().commit())
    }

    // Never forward the browser's session to an arbitrary URL or a redirect.
    suspend fun account(): Account {
        val cookies = jar.getCookie(ZhihuSite.ME) ?: return Account.SignedOut
        val result = withContext(Dispatchers.IO) {
            val conn = URL(ZhihuSite.ME).openConnection() as HttpsURLConnection
            try {
                conn.instanceFollowRedirects = false
                conn.connectTimeout = 9000
                conn.readTimeout = 10000
                conn.useCaches = false
                conn.setRequestProperty("Cookie",cookies)
                conn.setRequestProperty("Accept","application/json")
                val status = conn.responseCode
                val updates = conn.headerFields.entries.filter { it.key.equals("Set-Cookie",true) }.flatMap { it.value }
                val account = when (status) {
                    200 -> {
                        val info = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                        if (info.optString("id").isBlank() || info.isNull("id") || info.optString("id") == "0")
                            Account.SignedOut
                        else Account.SignedIn(info.optString("name").ifBlank { "知乎用户" })
                    }
                    401 -> Account.SignedOut
                    403,429 -> Account.Verification
                    else -> Account.Unavailable
                }
                account to updates
            } finally { conn.disconnect() }
        }
        lock.withLock {
            if (cookies == jar.getCookie(ZhihuSite.ME)) {
                result.second.forEach { install(ZhihuSite.ME,it) }
                flush()
            }
        }
        return result.first
    }
}
