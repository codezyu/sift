package app.sift.reader

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.speech.*
import android.view.MotionEvent
import android.widget.Button
import android.widget.EditText

/** Only a held microphone button can create an active recognition session. */
class Dictation(private val host:Activity) {
    private var stop: (() -> Unit)?=null
    fun cancel() { stop?.invoke(); stop=null }
    val active get()=stop!=null
    fun bind(button:Button,field:EditText) {
        val prefs=host.getSharedPreferences("reading-options",0)
        val local=Build.VERSION.SDK_INT>=31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(host)
        fun permission()=host.checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED
        var release: (() -> Unit)?=null
        var y=0f
        button.setOnTouchListener { _,event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (active) return@setOnTouchListener true
                    if (!local && !SpeechRecognizer.isRecognitionAvailable(host)) {
                        field.error="系统没有语音识别服务，请用文字提问"
                        return@setOnTouchListener true
                    }
                    if (!permission() || (!local && !prefs.getBoolean("systemSpeech",false))) {
                        AlertDialog.Builder(host).setTitle("按住说话")
                            .setMessage((if (local) "使用设备端识别。" else "系统语音识别服务可能将音频发送到服务商，可能产生费用。")+
                                "深搜不保存音频。允许后需再次按住说话，松手后可修改文字。")
                            .setPositiveButton("允许") { _,_ ->
                                if (!local) prefs.edit().putBoolean("systemSpeech",true).apply()
                                if (!permission()) host.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO),73)
                            }.setNegativeButton("改用文字",null).show()
                        return@setOnTouchListener true
                    }
                    val engine=try {
                        if (local && Build.VERSION.SDK_INT>=31) SpeechRecognizer.createOnDeviceSpeechRecognizer(host)
                        else SpeechRecognizer.createSpeechRecognizer(host)
                    } catch (_:Exception) { field.error="语音不可用，请用文字提问"; return@setOnTouchListener true }
                    val before=field.text.toString()
                    val at=field.selectionStart.takeIf { it>=0 } ?: before.length
                    var ended=false
                    fun applyText(phrase:String) {
                        field.setText(before.substring(0,at)+phrase+before.substring(at))
                        field.setSelection(at+phrase.length)
                    }
                    fun finish(result:String?,error:String?=null) {
                        if (ended) return
                        ended=true
                        stop=null
                        release=null
                        field.isEnabled=true
                        applyText(result.orEmpty())
                        button.text="按住说话"
                        button.parent?.requestDisallowInterceptTouchEvent(false)
                        if (result==null) engine.cancel()
                        engine.destroy()
                        if (error!=null) field.error=error
                    }
                    engine.setRecognitionListener(object:RecognitionListener {
                        override fun onReadyForSpeech(params:Bundle?) {}
                        override fun onBeginningOfSpeech() {}
                        override fun onRmsChanged(rmsdB:Float) {}
                        override fun onBufferReceived(buffer:ByteArray?) {}
                        override fun onEndOfSpeech() {}
                        override fun onError(error:Int) = finish(null,"未能转写，请重试或用文字提问")
                        override fun onEvent(eventType:Int,params:Bundle?) {}
                        fun phrase(bundle:Bundle?)=bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                        override fun onPartialResults(partialResults:Bundle?) {
                            if (!ended) phrase(partialResults)?.let { applyText(it) }
                        }
                        override fun onResults(results:Bundle?)=finish(phrase(results))
                    })
                    y=event.rawY
                    button.parent?.requestDisallowInterceptTouchEvent(true)
                    button.text="正在听 · 上滑取消"
                    field.isEnabled=false
                    stop={ finish(null) }
                    release={
                        button.text="正在转写…"
                        engine.stopListening()
                        button.postDelayed({ if (!ended) finish(null,"转写超时") },8000)
                    }
                    try {
                        engine.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS,true)
                        })
                    } catch (_:Exception) { finish(null,"语音不可用") }
                }
                MotionEvent.ACTION_MOVE -> if (event.rawY<y-56*button.resources.displayMetrics.density) cancel()
                MotionEvent.ACTION_UP -> { release?.invoke(); release=null }
                MotionEvent.ACTION_CANCEL -> cancel()
            }
            true
        }
    }
}
