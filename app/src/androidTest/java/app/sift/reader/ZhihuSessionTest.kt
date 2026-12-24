package app.sift.reader

import android.net.Uri
import android.webkit.CookieManager
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import org.junit.Test
import kotlin.coroutines.resume

class ZhihuSessionTest {
    @Test fun restrictNavigation() {
        check(ZhihuSite.allowed(Uri.parse("https://zhuanlan.zhihu.com/p/1")))
        check(!ZhihuSite.allowed(Uri.parse("http://www.zhihu.com/")))
        check(!ZhihuSite.allowed(Uri.parse("https://www.zhihu.com.example.org/")))
        check(!ZhihuSite.allowed(Uri.parse("https://other.org@www.zhihu.com/")))
        check(!ZhihuSite.allowed(Uri.parse("file:///data/test")))
        val q = "中文 & a+b#"
        check(Uri.parse(ZhihuSite.search(q)).getQueryParameter("q") == q)
    }

    @Test fun acrossProcesses() = runBlocking(Dispatchers.Main) {
        val phase = InstrumentationRegistry.getArguments().getString("cookiePhase") ?: return@runBlocking
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val session = ZhihuSession(context)
        val jar = CookieManager.getInstance()
        suspend fun set(value: String) {
            val line = "sift_test=$value; Domain=.zhihu.com; Path=/; Max-Age=86400; Secure; HttpOnly; SameSite=Lax"
            val accepted = suspendCancellableCoroutine<Boolean> { c ->
                jar.setCookie(ZhihuSite.HOME,line) { c.resume(it) }
            }
            check(accepted)
        }
        fun contains(value: String) = jar.getCookie(ZhihuSite.ME)?.contains("sift_test=$value") == true
        when (phase) {
            "write" -> {
                session.logout()
                session.resume()
                set("one")
                check(contains("one"))
                set("two")
                check(contains("two") && !contains("one"))
                session.park()
            }
            "restore" -> {
                session.resume()
                check(contains("two") && !contains("one"))
                check(jar.getCookie("https://api.deepseek.com/").isNullOrEmpty())
                session.logout()
                check(!contains("two"))
            }
            "empty" -> {
                session.resume()
                check(!contains("two"))
            }
            else -> error("Unexpected session test stage")
        }
        Unit
    }
}
