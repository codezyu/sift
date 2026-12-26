package app.sift.reader

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.net.Uri
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.TextView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView

internal enum class MediaKind { IMAGE, VIDEO, AUDIO }

internal fun mediaKind(url:String,image:Boolean=false,hint:String?=null):MediaKind? {
    if (WebSource.imageUrl(url)==null) return null
    return when (Uri.parse(url).lastPathSegment?.substringAfterLast('.', "")?.lowercase()) {
        "mp4","mov","m4v","webm","mkv","m3u8" -> MediaKind.VIDEO
        "mp3","wav","m4a","ogg","opus","aac","flac" -> MediaKind.AUDIO
        "png","jpg","jpeg","gif","webp","avif","bmp" -> MediaKind.IMAGE
        else -> when {
            hint=="video" -> MediaKind.VIDEO
            hint=="audio" -> MediaKind.AUDIO
            image -> MediaKind.IMAGE
            else -> null
        }
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class MediaPlayback(private val host:Activity,private val client:okhttp3.Call.Factory=WebSource.mediaHttp) {
    private var dialog:Dialog?=null
    private var player:ExoPlayer?=null

    fun pause() { player?.pause() }
    fun close() { dialog?.dismiss() }

    fun open(link:ReadingLink):Player {
        close()
        val audio=link.kind==MediaKind.AUDIO
        val padding=(16*host.resources.displayMetrics.density).toInt()
        val panel=Dialog(host,android.R.style.Theme_Material_NoActionBar_Fullscreen)
        val root=FrameLayout(host).apply { setBackgroundColor(Color.BLACK) }
        val engine=ExoPlayer.Builder(host)
            .setMediaSourceFactory(DefaultMediaSourceFactory(OkHttpDataSource.Factory(client)))
            .build()
        val view=PlayerView(host).apply {
            player=engine
            setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
            if (audio) controllerShowTimeoutMs=0
        }
        val title=TextView(host).apply {
            setTextColor(Color.WHITE)
            textSize=18f
            text=link.label
            gravity=Gravity.CENTER
            setPadding(padding,padding,padding,padding)
            visibility=if (audio) android.view.View.VISIBLE else android.view.View.GONE
        }
        root.addView(view,FrameLayout.LayoutParams(-1,-1))
        root.addView(title,FrameLayout.LayoutParams(-1,-2,Gravity.TOP).apply { topMargin=padding*4 })
        root.addView(TextView(host).apply {
            text="关闭"
            textSize=16f
            setTextColor(Color.WHITE)
            setBackgroundColor(0x77000000)
            setPadding(padding,padding,padding,padding)
            setOnClickListener { panel.dismiss() }
        },FrameLayout.LayoutParams(-2,-2,Gravity.TOP or Gravity.END))
        panel.setContentView(root)
        panel.setOnDismissListener {
            view.player=null
            engine.release()
            if (dialog===panel) { dialog=null; player=null }
        }
        panel.show()
        player=engine
        dialog=panel
        engine.addListener(object:Player.Listener {
            override fun onPlayerError(error:PlaybackException) {
                title.visibility=android.view.View.VISIBLE
                title.text="暂时无法播放，点此重试"
                title.setOnClickListener {
                    title.text=link.label
                    title.visibility=if (audio) android.view.View.VISIBLE else android.view.View.GONE
                    title.setOnClickListener(null)
                    engine.prepare()
                    engine.play()
                }
            }
        })
        engine.setMediaItem(MediaItem.fromUri(link.url))
        engine.prepare()
        engine.play()
        return engine
    }
}
