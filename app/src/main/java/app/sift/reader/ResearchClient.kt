package app.sift.reader

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import app.sift.bridge.dispatch
import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URL
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.HttpsURLConnection

class ReaderError(val explanation: String) : Exception(explanation)

class ApiKeys(context: Context) {
    private val prefs = context.getSharedPreferences("providers", Context.MODE_PRIVATE)
    val enabled get() = prefs.contains("keys")
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val alias = "sift-api-v1"
        (store.getKey(alias,null) as? SecretKey)?.let { return it }
        val spec = KeyGenParameterSpec.Builder(alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore")
            .apply { init(spec) }.generateKey()
    }
    fun save(search: String, analysis: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE,key())
        val bytes = JSONObject().put("search",search).put("analysis",analysis).toString().toByteArray()
        val encrypted = cipher.iv + cipher.doFinal(bytes)
        prefs.edit().putString("keys",Base64.encodeToString(encrypted,Base64.NO_WRAP)).apply()
    }
    fun get(): JSONObject {
        if (!enabled) throw ReaderError("请先在「更多 → 联网与模型」配置两个渠道。")
        return try {
            val bytes = Base64.decode(prefs.getString("keys",""),Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE,key(),GCMParameterSpec(128,bytes,0,12))
            JSONObject(String(cipher.doFinal(bytes,12,bytes.size-12),Charsets.UTF_8))
        } catch (_: Exception) { throw ReaderError("密钥无法解密，请重新配置。") }
    }
    fun clear() { prefs.edit().clear().apply() }
}

class ModelTransport(private val keys: ApiKeys) {
    fun post(search: Boolean, payload: JSONObject, session: String): JSONObject {
        val channel = if (search) "DeepSeek 联网搜索" else "OpenCode Go"
        val endpoint = if (search) "https://api.deepseek.com/chat/completions"
            else "https://opencode.ai/inference/go/openai/v1/chat/completions"
        val key = keys.get().getString(if (search) "search" else "analysis")
        val connection = URL(endpoint).openConnection() as HttpsURLConnection
        try {
            connection.apply {
                instanceFollowRedirects = false
                connectTimeout = 15000
                readTimeout = 150000
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Authorization","Bearer $key")
                setRequestProperty("Content-Type","application/json; charset=utf-8")
                setRequestProperty("User-Agent","Sift-Android/0.2")
                if (!search) setRequestProperty("x-opencode-session",session)
                val data = payload.toString().toByteArray()
                setFixedLengthStreamingMode(data.size)
                outputStream.use { it.write(data) }
            }
            when (val status = connection.responseCode) {
                200 -> Unit
                401,403 -> throw ReaderError("$channel 拒绝访问，请检查密钥和模型权限。")
                402,429 -> throw ReaderError("$channel 额度不足或请求过于频繁，请稍后再试。")
                else -> throw ReaderError("$channel 请求失败（HTTP $status）。")
            }
            val choice = connection.inputStream.bufferedReader().use {
                JSONObject(it.readText()).getJSONArray("choices").getJSONObject(0)
            }
            if (choice.optString("finish_reason") != "stop")
                throw ReaderError("$channel 没有完整返回结果，本次不写入。")
            return choice.getJSONObject("message")
        } catch (_: SocketTimeoutException) {
            throw ReaderError("$channel 请求超时，服务端可能已计费。")
        } catch (_: IOException) {
            throw ReaderError("$channel 连接失败，请检查网络。")
        } catch (_: org.json.JSONException) {
            throw ReaderError("$channel 的响应格式无法识别。")
        } finally { connection.disconnect() }
    }
}

enum class Phase(val label: String) {
    SEARCH("正在联网检索来源…"), ANALYZE("正在核对来源并撰写研究页…"),
    MERGE("正在融合已采纳的内容…"), COMMIT("保存书页…")
}

// No SQL transaction spans a network call.
class ResearchClient(
    private val path: String,
    private val post: (Boolean, JSONObject, String) -> JSONObject
) {
    fun execute(args: JSONObject, checkpoint: (Phase)->Unit): JSONObject {
        val session = args.optString("session").ifBlank { java.util.UUID.randomUUID().toString() }
        args.put("session",session)
        fun callCore(): JSONObject {
            val result = JSONObject(dispatch(path,args.toString()))
            if (result.has("error")) throw ReaderError(result.getString("error"))
            return result
        }
        val merge = args.getString("op") == "adopt"
        args.put("online",true).put("plan",true)
        if (!merge && !args.has("searchMessage")) {
            checkpoint(Phase.SEARCH)
            args.put("searchMessage",post(true,callCore(),session))
        }
        checkpoint(if (merge) Phase.MERGE else Phase.ANALYZE)
        val draft = callCore()
        args.put("retryAnalysis",!merge)
        args.put("analysis",post(false,draft,session))
        args.remove("retryAnalysis")
        checkpoint(Phase.COMMIT)
        args.remove("plan")
        return callCore()
    }
}
