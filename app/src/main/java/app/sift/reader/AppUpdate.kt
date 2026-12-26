package app.sift.reader

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Environment
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

private const val REPO="codezyu/sift"
private const val PROXY="https://gh-proxy.com/"
private const val LATEST="https://api.github.com/repos/$REPO/releases/latest"
private const val APK="application/vnd.android.package-archive"
private val versionFormat=Regex("""\d+\.\d+\.\d+""")

internal data class SiftRelease(val version:String,val changes:String,val digest:String?) {
    init { require(versionFormat.matches(version)) }

    fun newerThan(installed:String):Boolean {
        require(versionFormat.matches(installed))
        val current=installed.split('.')
        for ((i,part) in version.split('.').withIndex()) {
            val diff=part.toInt().compareTo(current[i].toInt())
            if (diff!=0) return diff>0
        }
        return false
    }

    fun url(fast:Boolean):String {
        val direct="https://github.com/$REPO/releases/download/v$version/Sift.apk"
        return if (fast) PROXY+direct else direct
    }

    companion object {
        fun parse(data:JSONObject):SiftRelease {
            require(!data.optBoolean("draft") && !data.optBoolean("prerelease"))
            val version=data.getString("tag_name").removePrefix("v")
            val assets=data.getJSONArray("assets")
            val apk=(0 until assets.length()).map { assets.getJSONObject(it) }.firstOrNull {
                it.optString("name")=="Sift.apk" && it.optString("state")=="uploaded"
            }
            val digest=apk?.optString("digest")?.takeIf { it.matches(Regex("sha256:[a-fA-F0-9]{64}")) }
                ?.removePrefix("sha256:")?.lowercase()
            val changes=if (data.isNull("body")) "" else data.getString("body")
                .replace(Regex("(?s)<!-- sift-downloads -->.*?<!-- /sift-downloads -->"),"")
                .lineSequence().filterNot { it.startsWith("**Full Changelog**") }
                .joinToString("\n") { it.trimStart('#',' ') }.trim()
            return SiftRelease(version,changes,digest)
        }
    }
}

internal fun latestSiftRelease():SiftRelease {
    val client=OkHttpClient.Builder().callTimeout(8,TimeUnit.SECONDS).build()
    for (endpoint in listOf(LATEST,PROXY+LATEST)) {
        try {
            val request=Request.Builder().url(endpoint).header("User-Agent","Sift-Android")
                .header("Accept","application/vnd.github+json").build()
            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) return SiftRelease.parse(JSONObject(requireNotNull(response.body).string()))
            }
        } catch (_:Exception) { /* Try the next public release endpoint. */ }
    }
    throw ReaderError("暂时无法获取最新版本，请检查网络后重试。")
}

internal fun installIntent(uri:Uri)=Intent(Intent.ACTION_VIEW)
    .setDataAndType(uri,APK).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

internal data class PendingApk(val id:Long,val version:String,val digest:String,val file:String)

internal sealed interface UpdateState {
    data class Downloading(val percent:Int?):UpdateState
    data class Ready(val uri:Uri):UpdateState
}

internal interface UpdateTransfer {
    fun pending():PendingApk?
    fun start(release:SiftRelease,fast:Boolean):PendingApk
    fun clear(apk:PendingApk)
    fun status(apk:PendingApk):UpdateState
}

// DownloadManager owns the transfer, including across app restarts.
internal class UpdateDownloads(private val ctx:Context):UpdateTransfer {
    private val manager=ctx.getSystemService(DownloadManager::class.java)
    private val prefs=ctx.getSharedPreferences("sift-update",Context.MODE_PRIVATE)

    override fun pending():PendingApk? {
        val id=prefs.getLong("id",-1)
        if (id<0) return null
        return PendingApk(id,prefs.getString("version",null)!!,prefs.getString("digest",null)!!,
            prefs.getString("file",null)!!)
    }

    override fun start(release:SiftRelease,fast:Boolean):PendingApk {
        val digest=requireNotNull(release.digest)
        val file="Sift-"+release.version+"-"+System.currentTimeMillis()+".apk"
        val request=DownloadManager.Request(Uri.parse(release.url(fast)))
            .setTitle("深搜 v"+release.version).setMimeType(APK)
            .setDestinationInExternalFilesDir(ctx,Environment.DIRECTORY_DOWNLOADS,file)
        val id=manager.enqueue(request)
        prefs.edit().putLong("id",id).putString("version",release.version)
            .putString("digest",digest).putString("file",file).apply()
        return PendingApk(id,release.version,digest,file)
    }

    override fun clear(apk:PendingApk) {
        if (prefs.getLong("id",-1)==apk.id) prefs.edit().clear().apply()
        runCatching { manager.remove(apk.id) }
    }

    override fun status(apk:PendingApk):UpdateState {
        manager.query(DownloadManager.Query().setFilterById(apk.id))?.use { cursor ->
            if (cursor.moveToFirst()) {
                fun value(column:String)=cursor.getLong(cursor.getColumnIndexOrThrow(column))
                when (value(DownloadManager.COLUMN_STATUS).toInt()) {
                    DownloadManager.STATUS_PENDING,DownloadManager.STATUS_RUNNING,DownloadManager.STATUS_PAUSED -> {
                        val total=value(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
                        val done=value(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                        return UpdateState.Downloading(if (total>0) (100L*done/total).toInt() else null)
                    }
                    DownloadManager.STATUS_SUCCESSFUL -> {
                        val file=File(ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS),apk.file)
                        if (!validUpdate(ctx,file,apk.version,apk.digest)) {
                            throw ReaderError("安装包校验未通过，请换一条线路重新下载。")
                        }
                        return UpdateState.Ready(requireNotNull(manager.getUriForDownloadedFile(apk.id)))
                    }
                }
            }
        }
        throw ReaderError("下载失败或已取消，可换一条线路重试。")
    }
}

@Suppress("DEPRECATION")
internal fun validUpdate(ctx:Context,file:File,version:String,digest:String):Boolean {
    val sha=MessageDigest.getInstance("SHA-256")
    file.inputStream().buffered().use { stream ->
        val buffer=ByteArray(65536)
        while (true) {
            val count=stream.read(buffer)
            if (count<0) break
            sha.update(buffer,0,count)
        }
    }
    if (sha.digest().joinToString("") { "%02x".format(it) }!=digest) return false
    // The mirror may also have supplied metadata. Bind the package to the installed app.
    val pm=ctx.packageManager
    val flags=PackageManager.GET_SIGNING_CERTIFICATES
    val current=pm.getPackageInfo(ctx.packageName,flags)
    val next=pm.getPackageArchiveInfo(file.absolutePath,flags) ?: return false
    val signers=current.signingInfo?.apkContentsSigners?.toSet() ?: return false
    return next.packageName==ctx.packageName && next.versionName==version &&
        next.longVersionCode>current.longVersionCode && next.signingInfo?.apkContentsSigners?.toSet()==signers
}
