package app.sift.reader

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import kotlinx.coroutines.*

internal class UpdateDialog(
    private val host:Activity,
    private val scope:CoroutineScope,
    private val downloads:UpdateTransfer=UpdateDownloads(host.applicationContext)
) {
    companion object { const val INSTALL_PERMISSION=64 }

    private val installed=host.packageManager.getPackageInfo(host.packageName,0).versionName.orEmpty()
    internal var lookup:()->SiftRelease=::latestSiftRelease
    internal var dialog:AlertDialog?=null
        private set

    fun open(authorized:Boolean=false) {
        if (dialog?.isShowing==true) return
        val pending=downloads.pending()
        if (pending!=null && SiftRelease(pending.version,"",pending.digest).newerThan(installed)) {
            transfer(pending.version,authorized) { pending }
        } else check(pending)
    }

    private fun check(discard:PendingApk?=null) {
        val progress=AlertDialog.Builder(host).setTitle("检查更新")
            .setMessage("正在检查最新版本…").setNegativeButton("关闭",null).show()
        dialog=progress
        val job=scope.launch {
            try {
                val latest=withContext(Dispatchers.IO) {
                    if (discard!=null) downloads.clear(discard)
                    lookup()
                }
                details(latest)
            } catch (e:CancellationException) { throw e }
            catch (e:Exception) { errorDialog(e) }
        }
        progress.setOnDismissListener { job.cancel() }
    }

    private fun show(next:AlertDialog.Builder) {
        dialog?.dismiss()
        dialog=next.show()
    }

    private fun errorDialog(e:Exception) {
        show(AlertDialog.Builder(host).setTitle("更新未完成")
            .setMessage((e as? ReaderError)?.explanation ?: "无法完成更新，请检查网络和系统下载管理器。")
            .setPositiveButton("重试") { dialog,_ -> dialog.dismiss(); open() }
            .setNegativeButton("关闭",null))
    }

    private fun details(release:SiftRelease) {
        val newer=release.newerThan(installed)
        val title=when {
            !newer -> "当前已是最新版本"
            release.digest==null -> "新版安装包暂未就绪"
            else -> "发现新版本"
        }
        val text=buildString {
            append("当前版本  v$installed")
            if (newer) append("\n最新版本  v"+release.version)
            if (release.changes.isNotBlank()) append("\n\n"+release.changes)
        }
        val builder=AlertDialog.Builder(host).setTitle(title).setMessage(text)
            .setNegativeButton("关闭",null)
        if (newer && release.digest!=null) {
            builder.setNeutralButton("直连下载") { _,_ -> download(release,false) }
                .setPositiveButton("加速下载") { _,_ -> download(release,true) }
        }
        show(builder)
    }

    private fun download(release:SiftRelease,fast:Boolean) {
        transfer(release.version,false) { downloads.start(release,fast) }
    }

    private fun transfer(version:String,authorized:Boolean,obtain:()->PendingApk) {
        val progress=AlertDialog.Builder(host).setTitle("下载深搜 v$version")
            .setMessage("正在读取下载进度…").setNegativeButton("后台下载",null)
            .setNeutralButton("取消下载",null).show()
        dialog=progress
        val cancel=progress.getButton(AlertDialog.BUTTON_NEUTRAL)
        cancel.isEnabled=false
        val job=scope.launch {
            try {
                val apk=withContext(Dispatchers.IO) { obtain() }
                cancel.isEnabled=true
                cancel.setOnClickListener {
                    progress.dismiss()
                    scope.launch(Dispatchers.IO) { downloads.clear(apk) }
                }
                monitor(progress,apk,authorized)
            } catch (e:CancellationException) { throw e }
            catch (e:Exception) { errorDialog(e) }
        }
        progress.setOnDismissListener { job.cancel() }
    }

    private suspend fun monitor(progress:AlertDialog,apk:PendingApk,authorized:Boolean) {
        while (true) {
            val state=withContext(Dispatchers.IO) {
                try { downloads.status(apk) }
                catch (e:Exception) { downloads.clear(apk); throw e }
            }
            if (!progress.isShowing) return
            when (state) {
                is UpdateState.Downloading -> {
                    val amount=state.percent?.let { " $it%" }.orEmpty()
                    progress.setMessage("正在下载$amount\n可在「设置 → 检查更新」继续查看。")
                    delay(1000)
                }
                is UpdateState.Ready -> {
                    if (authorized) {
                        progress.dismiss()
                        install(state.uri)
                    } else {
                        show(AlertDialog.Builder(host).setTitle("深搜 v"+apk.version+" 已下载")
                            .setMessage("安装包校验通过，安装时需要系统确认。")
                            .setNeutralButton("重新检查") { _,_ -> check(apk) }
                            .setNegativeButton("稍后",null)
                            .setPositiveButton("立即安装") { _,_ -> install(state.uri) })
                    }
                    return
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun install(uri:Uri) {
        try {
            if (host.packageManager.canRequestPackageInstalls()) {
                host.startActivity(installIntent(uri))
            } else {
                val settings=Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,Uri.parse("package:"+host.packageName))
                host.startActivityForResult(settings,INSTALL_PERMISSION)
            }
        } catch (_:Exception) {
            Toast.makeText(host,"无法启动系统安装，请检查安装权限。",Toast.LENGTH_LONG).show()
        }
    }
}
