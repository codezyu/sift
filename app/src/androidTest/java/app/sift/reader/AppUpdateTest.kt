package app.sift.reader

import android.content.Intent
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test

class AppUpdateTest {
    private val sha="09ab".repeat(16)
    private fun data()=JSONObject().put("tag_name","v0.11.0")
        .put("body","<!-- sift-downloads -->\n[链接](https://example.org)\n<!-- /sift-downloads -->\n## 更新内容\n支持直接安装\n**Full Changelog**: https://github.com/codezyu/sift/compare/old...new")
        .put("assets",JSONArray().put(JSONObject().put("name","Sift.apk").put("state","uploaded")
            .put("digest","sha256:$sha").put("browser_download_url","https://example.org/not-sift.apk")))

    @Test fun signedReleaseUsesOnlyVersionedSiftLinks() {
        val info=SiftRelease.parse(data())
        check(info.newerThan("0.9.99") && info.newerThan("0.10.3"))
        check(!info.newerThan("0.11.0") && !info.newerThan("0.12.0"))
        check(info.changes=="更新内容\n支持直接安装")
        check(info.digest==sha)
        check(info.url(false)=="https://github.com/codezyu/sift/releases/download/v0.11.0/Sift.apk")
        check(info.url(true)=="https://gh-proxy.com/"+info.url(false))
    }

    @Test fun unpublishedOrUnreadyReleasesAreNotOffered() {
        for (field in listOf("draft","prerelease")) {
            check(runCatching { SiftRelease.parse(data().put(field,true)) }.isFailure)
        }
        check(runCatching { SiftRelease.parse(data().put("tag_name","v0.12.0/other")) }.isFailure)
        for ((field,value) in listOf("digest" to "sha256:bad","name" to "debug.apk","state" to "new")) {
            val json=data()
            json.getJSONArray("assets").getJSONObject(0).put(field,value)
            check(SiftRelease.parse(json).digest==null)
        }
    }

    @Test fun installerReceivesTheDownloadedContentUri() {
        val uri=Uri.parse("content://downloads/all_downloads/123")
        val intent=installIntent(uri)
        check(intent.data==uri && intent.action==Intent.ACTION_VIEW)
        check(intent.type=="application/vnd.android.package-archive")
        check(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION!=0)
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        val info=ctx.packageManager.getPackageInfo(ctx.packageName,android.content.pm.PackageManager.GET_PERMISSIONS)
        check("android.permission.REQUEST_INSTALL_PACKAGES" in info.requestedPermissions.orEmpty())
    }
}
