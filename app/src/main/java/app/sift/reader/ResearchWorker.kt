package app.sift.reader

import android.content.Context
import androidx.work.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import java.io.File

class ResearchWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context,params) {
    companion object {

        const val TAG = "sift-research"
        fun owner(identity:String) = "page:"+java.util.UUID.nameUUIDFromBytes(identity.toByteArray())
        fun file(context: Context, id: String) = File(context.noBackupFilesDir,"research-$id.json")
        fun tag(context:Context, source:JSONObject) {
            if (ApiKeys.shared(context).pool(Service.ANALYSIS).names.isEmpty()) return
            if (source.optBoolean("merge")) queue(context,JSONObject(source.toString())
                .put("op","commentMerge").put("taskLabel","融合采纳的评论"))
            if (source.optBoolean("manual")) return
            queue(context,source.put("op","tags").put("taskLabel","自动标签"))
        }
        fun queue(context: Context, args: JSONObject) {
            if (!args.has("prompts")) args.put("prompts",PromptSettings.snapshot(context,args))
            val signature = listOf("op","parts","marks","verify","books","direct","prompts","sourceKey","sourceVersion","start","end","whole","question","searchOnly")
                .map { args.optString(it) } + listOf(args.optJSONObject("preview")?.optJSONObject("origin")?.optString("key").orEmpty())
            val name = "sift-" + java.util.UUID.nameUUIDFromBytes(org.json.JSONArray(signature).toString().toByteArray())
            val work = OneTimeWorkRequestBuilder<ResearchWorker>()
                .addTag(TAG)
                .addTag(owner(args.optString("sourceKey").ifBlank {
                    args.optJSONObject("preview")?.optJSONObject("origin")?.optString("key") ?: args.getString("op")
                }))
                .addTag("op:"+args.getString("op"))
                .addTag("label:"+args.optString("taskLabel").ifBlank { args.optString("question") }.take(30))
                .apply {
                    if (args.getString("op") in listOf("summary","research")) {
                        val start=args.optInt("start",0)
                        val end=args.optInt("end",-1)
                        addTag("range:$start:$end:"+args.optInt("sourceVersion",0))
                    }
                }
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            args.put("taskId",work.id.toString())
            val manager = WorkManager.getInstance(context)
            val input = file(context,work.id.toString())
            input.writeText(args.toString())
            val cleanup = java.util.concurrent.Executor { kotlinx.coroutines.Dispatchers.IO.dispatch(kotlin.coroutines.EmptyCoroutineContext,it) }
            manager.enqueueUniqueWork(name,ExistingWorkPolicy.KEEP,work).result.addListener({
                val info = manager.getWorkInfoById(work.id)
                info.addListener({ if (runCatching { info.get() }.getOrNull()==null) input.delete() },cleanup)
            },cleanup)
        }
    }
    override suspend fun doWork(): Result = TaskCapacity.run(applicationContext, "op:tags" in tags) { executeTask() }
    private suspend fun executeTask(): Result = withContext(Dispatchers.IO) {
        val input = file(applicationContext,id.toString())
        val path = applicationContext.filesDir.resolve("reading-demo.db").path
        try {
            if (runAttemptCount > 0) {
                val state = JSONObject(app.sift.bridge.dispatch(path,"""{"op":"read"}"""))
                val pages = state.getJSONArray("pages")
                if ((0 until pages.length()).any { i ->
                    val p = pages.getJSONObject(i)
                    val versions = p.getJSONArray("versions")
                    p.optString("taskId")==id.toString() || (0 until versions.length()).any {
                        versions.getJSONObject(it).optString("taskId")==id.toString()
                    }
                }) {
                    input.delete()
                    return@withContext Result.success()
                }
                return@withContext Result.failure(workDataOf("error" to "任务曾中断，请确认后再试，避免重复计费。"))
            }
            val args = JSONObject(input.readText()).put("compact",true)
            val transport = ModelTransport(ApiKeys.shared(applicationContext))
            val job = currentCoroutineContext().job
            val client = ResearchClient(path,transport::post)
            val result = client.execute(args) { phase ->
                job.ensureActive()
                if (isStopped) throw CancellationException("已取消")
                if (phase == Phase.ANALYZE && args.has("searchMessage")) {
                    input.writeText(args.toString())
                }
                setProgressAsync(workDataOf("phase" to phase.label))
            }
            result.optJSONObject("tag")?.let { runCatching { tag(applicationContext,it) } }
            input.delete()
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: ReaderError) {
            Result.failure(workDataOf("error" to e.explanation))
        } catch (_: Exception) {
            Result.failure(workDataOf("error" to "后台处理失败，请检查网络或重新选择原文"))
        }
    }
}

// The OS schedules workers. This process-wide gate limits chargeable requests
// even while the user changes the limit. Never preempt in-flight requests.
object TaskCapacity {
    private val changes = MutableStateFlow(0L)
    private var active = 0
    private fun prefs(context:Context) = context.getSharedPreferences("tasks",Context.MODE_PRIVATE)
    fun limit(context:Context) = prefs(context).getInt("parallel",3).coerceIn(1,8)
    @Synchronized fun configure(context:Context, value:Int) {
        require(value in 1..8)
        prefs(context).edit().putInt("parallel",value).apply()
        changes.value++
    }
    private class Waiter(val background:Boolean, val since:Long=android.os.SystemClock.elapsedRealtime())
    private val waiting=mutableListOf<Waiter>()
    suspend fun <T> run(context:Context, background:Boolean=false, operation:suspend ()->T):T {
        val token=Waiter(background)
        var acquired=false
        synchronized(this) { waiting.add(token) }
        try {
            while (!acquired) {
                val observed = changes.value
                synchronized(this) {
                    val oldest=waiting.first()
                    val next = if (android.os.SystemClock.elapsedRealtime()-oldest.since>60000) oldest
                        else waiting.firstOrNull { !it.background } ?: oldest
                    if (active<limit(context) && next===token) {
                        active++
                        acquired=true
                        waiting.remove(token)
                        changes.value++
                    }
                }
                if (!acquired) changes.first { it!=observed }
            }
            currentCoroutineContext().ensureActive()
            return operation()
        } finally {
            synchronized(this) {
                if (acquired) active-- else waiting.remove(token)
                changes.value++
            }
        }
    }
}
