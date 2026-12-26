package app.sift.reader

import android.os.SystemClock
import androidx.media3.common.Player
import androidx.test.core.app.ActivityScenario
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger

class MediaPlaybackTest {
    @Test fun playbackIsUserInitiatedAndDecodesAudioInApp() {
        // A local second of silence avoids a network dependency or a copyrighted recording.
        val wav=ByteBuffer.allocate(16044).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(16036); put("WAVEfmt ".toByteArray())
            putInt(16); putShort(1); putShort(1); putInt(8000); putInt(16000)
            putShort(2); putShort(16); put("data".toByteArray()); putInt(16000)
        }.array()
        val calls=AtomicInteger()
        val client=OkHttpClient.Builder().addInterceptor { chain ->
            calls.incrementAndGet()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(wav.toResponseBody("audio/wav".toMediaType())).build()
        }.build()
        ActivityScenario.launch(ReaderActivity::class.java).use { scenario ->
            lateinit var playback:MediaPlayback
            lateinit var player:Player
            scenario.onActivity {
                playback=MediaPlayback(it,client)
                check(calls.get()==0)
                player=playback.open(ReadingLink("https://media.example.org/sample.wav","示例",MediaKind.AUDIO))
            }
            val end=SystemClock.elapsedRealtime()+8000
            var decoded=false
            while (SystemClock.elapsedRealtime()<end && !decoded) {
                Thread.sleep(60)
                scenario.onActivity {
                    check(player.playerError==null) { player.playerError.toString() }
                    decoded=player.playbackState in listOf(Player.STATE_READY,Player.STATE_ENDED)
                }
            }
            scenario.onActivity {
                playback.pause()
                check(!player.playWhenReady)
                playback.close()
            }
            check(calls.get()>0 && decoded)
        }
    }
}
