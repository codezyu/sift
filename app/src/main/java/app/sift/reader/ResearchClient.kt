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

class ApiKeys private constructor(context: Context) {
    companion object {
        @Volatile private var instance: ApiKeys? = null
        fun shared(context:Context):ApiKeys = instance ?: synchronized(this) {
            instance ?: ApiKeys(context.applicationContext).also { instance=it }
        }
    }
    private val prefs = context.getSharedPreferences("providers", Context.MODE_PRIVATE)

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
    private fun save(data: JSONObject) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE,key())
        val bytes = data.toString().toByteArray()
        val encrypted = cipher.iv + cipher.doFinal(bytes)
        prefs.edit().putString("keys",Base64.encodeToString(encrypted,Base64.NO_WRAP)).apply()
    }
    private fun read(): JSONObject {
        if (!prefs.contains("keys")) return JSONObject()
        return try {
            val bytes = Base64.decode(prefs.getString("keys",""),Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE,key(),GCMParameterSpec(128,bytes,0,12))
            JSONObject(String(cipher.doFinal(bytes,12,bytes.size-12),Charsets.UTF_8))
        } catch (_: Exception) { throw ReaderError("密钥无法解密，请重新配置。") }
    }
    @Synchronized fun pool(service: Service) = KeyPool(read(),service)
    @Synchronized fun update(service: Service, block: KeyPool.()->Unit) {
        val data = read()
        KeyPool(data,service).block()
        save(data)
    }
    @Synchronized fun route(task: Role): String {
        val data = read()
        val pool = KeyPool(data,task.service)
        val token = pool.resolve(task)
        if (pool.rotation) save(data)
        return token
    }
}

enum class Service(val slot: String, val title: String) {
    SEARCH("search","DeepSeek · 联网搜索"), ANALYSIS("analysis","OpenCode Go · 内容分析")
}
enum class Role(val service: Service, val title: String) {
    REVISE(Service.ANALYSIS,"整理与改写"), RECAP(Service.ANALYSIS,"探索回顾"), COMBINE(Service.ANALYSIS,"融合两篇"), GLOSS(Service.ANALYSIS,"术语预分析"), TOPICS(Service.SEARCH,"主题推荐"), RANK(Service.ANALYSIS,"知乎推荐筛选"),
    FEEDBACK(Service.ANALYSIS,"推荐提示词优化"),
    SEARCH(Service.SEARCH,"主动搜索"), RESEARCH(Service.SEARCH,"选区与全文深搜"),
    DIRECT(Service.ANALYSIS,"直接解答"), ANALYZE(Service.ANALYSIS,"研究分析"), SUMMARY(Service.ANALYSIS,"文章摘要"),
    COMMENTS(Service.ANALYSIS,"评论归纳"), TAGS(Service.ANALYSIS,"自动标签"), MERGE(Service.ANALYSIS,"采纳融合")
}

// Names and routing rules are encrypted in the same record as the credentials.
class KeyPool(root: JSONObject, val service: Service) {
    private val config = root.optJSONObject(service.slot) ?: JSONObject().also {
        val previous = root.optString(service.slot)
        if (previous.isNotBlank()) it.put("entries",JSONObject().put("默认",previous))
        root.put(service.slot,it)
    }
    private fun child(name: String) = config.optJSONObject(name) ?: JSONObject().also { config.put(name,it) }
    private val entries = child("entries")
    private val routes = child("routes")
    val names get() = entries.keys().asSequence().toList().sorted()
    val rotation get() = config.optBoolean("rotate")
    val primary get() = config.optString("primary").takeIf(entries::has) ?: names.firstOrNull()
    fun pinned(role: Role) = routes.optString(role.name).takeIf(entries::has)
    fun add(name: String, token: String) {
        require(name.isNotBlank() && name.length <= 32 && !entries.has(name)) { "请输入不同的密钥名称（最多 32 字）" }
        require(token.isNotEmpty() && token.all { it.code in 33..126 } && names.none { entries.getString(it) == token }) {
            "密钥无效或已存在"
        }
        val old = primary
        entries.put(name,token)
        config.put("primary",old ?: name)
    }
    fun remove(name: String) {
        entries.remove(name)
        Role.entries.forEach { if (routes.optString(it.name) == name) routes.remove(it.name) }
        if (entries.length() < 2) config.put("rotate",false)
    }
    fun policy(fixed: String?) {
        require(if (fixed == null) names.size > 1 else entries.has(fixed))
        config.put("rotate",fixed == null).put("next",0)
        if (fixed != null) config.put("primary",fixed)
    }
    fun pin(role: Role, name: String?) {
        require(role.service == service && (name == null || entries.has(name)))
        if (name == null) routes.remove(role.name) else routes.put(role.name,name)
    }
    fun resolve(role: Role): String {
        require(role.service == service)
        val fallback = primary ?: throw ReaderError("请先在设置中添加 " + service.title + " 密钥")
        val name = pinned(role) ?: if (rotation) {
            val available = names
            val index = config.optInt("next") % available.size
            config.put("next",(index+1)%available.size)
            available[index]
        } else fallback
        return entries.getString(name)
    }
}

class ModelTransport(private val keys: ApiKeys) {
    fun post(role: Role, payload: JSONObject, session: String): JSONObject {
        val search = role.service == Service.SEARCH
        val channel = if (search) "DeepSeek 联网搜索" else "OpenCode Go"
        val endpoint = if (search) "https://api.deepseek.com/chat/completions"
            else "https://opencode.ai/inference/go/openai/v1/chat/completions"
        val key = keys.route(role)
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
                setRequestProperty("User-Agent","Sift-Android/0.4")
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
    REVISE("正在整理文字…"), DIRECT("正在直接解答…"), SEARCH("正在联网检索来源…"), ANALYZE("正在核对来源并撰写研究页…"),
    MERGE("正在融合已采纳的内容…"), COMMIT("保存书页…")
}

// No SQL transaction spans a network call.
class ResearchClient(
    private val path: String,
    private val post: (Role, JSONObject, String) -> JSONObject
) {
    fun execute(args: JSONObject, checkpoint: (Phase)->Unit): JSONObject {
        val session = args.optString("session").ifBlank { java.util.UUID.randomUUID().toString() }
        args.put("session",session)
        fun callCore(): JSONObject {
            val result = JSONObject(dispatch(path,args.toString()))
            if (result.has("error")) throw ReaderError(result.getString("error"))
            return result
        }
        if (args.optString("op") in listOf("tidy","rewrite")) {
            args.put("plan",true)
            if (args.optBoolean("verify") && !args.has("searchMessage")) {
                checkpoint(Phase.SEARCH)
                args.put("searchMessage",post(Role.RESEARCH,callCore(),session))
            }
            checkpoint(if (args.has("searchMessage")) Phase.ANALYZE else Phase.REVISE)
            args.put("analysis",post(Role.REVISE,callCore(),session))
            checkpoint(Phase.COMMIT)
            args.remove("plan")
            return callCore()
        }
        if (args.optBoolean("direct")) {
            args.put("plan",true)
            checkpoint(Phase.DIRECT)
            args.put("analysis",post(Role.DIRECT,callCore(),session))
            checkpoint(Phase.COMMIT)
            args.remove("plan")
            return callCore()
        }
        if (args.getString("op")=="tags") {
            args.put("plan",true)
            val draft=callCore()
            if (draft.optBoolean("skip")) return draft
            checkpoint(Phase.ANALYZE)
            args.put("analysis",post(Role.TAGS,draft,session))
            checkpoint(Phase.COMMIT)
            args.remove("plan")
            return callCore()
        }
        val merge = args.getString("op") in listOf("adopt","commentMerge","combine")
        args.put("plan",true)
        val summary = args.getString("op") == "summary"
        if (!merge && !summary && !args.has("searchMessage")) {
            checkpoint(Phase.SEARCH)
            args.put("searchMessage",post(if (args.getString("op") == "search") Role.SEARCH else Role.RESEARCH,callCore(),session))
        }
        if (args.optBoolean("searchOnly")) {
            checkpoint(Phase.COMMIT)
            args.remove("plan")
            return callCore()
        }
        checkpoint(if (merge) Phase.MERGE else Phase.ANALYZE)
        val draft = callCore()
        args.put("retryAnalysis",!merge && !summary)
        args.put("analysis",post(if (args.getString("op")=="combine") Role.COMBINE else if (merge) Role.MERGE else if (summary) Role.SUMMARY else Role.ANALYZE,draft,session))
        args.remove("retryAnalysis")
        checkpoint(Phase.COMMIT)
        args.remove("plan")
        return callCore()
    }
}
