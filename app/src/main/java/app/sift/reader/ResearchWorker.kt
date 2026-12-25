package app.sift.reader

import android.content.Context
import androidx.work.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject
import java.io.File

class ResearchWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context,params) {
    companion object {
        private val slots = Semaphore(3)
        const val TAG = "sift-research"
        fun file(context: Context, id: String) = File(context.noBackupFilesDir,"research-$id.json")
        fun queue(context: Context, args: JSONObject) {
            val work = OneTimeWorkRequestBuilder<ResearchWorker>()
                .addTag(TAG)
                .addTag("label:"+args.optString("taskLabel").ifBlank { args.optString("question") }.take(30))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            args.put("taskId",work.id.toString())
            file(context,work.id.toString()).writeText(args.toString())
            WorkManager.getInstance(context).enqueue(work)
        }
    }
    override suspend fun doWork(): Result = slots.withPermit { executeTask() }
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
            val args = JSONObject(input.readText())
            val transport = ModelTransport(ApiKeys(applicationContext))
            val job = currentCoroutineContext().job
            val client = ResearchClient(path,transport::post)
            client.execute(args) { phase ->
                job.ensureActive()
                if (isStopped) throw CancellationException("已取消")
                if (phase == Phase.ANALYZE && args.has("searchMessage")) {
                    input.writeText(args.toString())
                }
                setProgressAsync(workDataOf("phase" to phase.label))
            }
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
