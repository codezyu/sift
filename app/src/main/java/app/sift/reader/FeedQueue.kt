package app.sift.reader

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import android.view.View
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

internal const val FEED_BATCH = 8

// A Zhihu link found through web search represents the same item as a native card.
internal fun feedIdentity(key:String):String {
    if (!key.startsWith("web:")) return key
    val uri = Uri.parse(key.removePrefix("web:"))
    val path = uri.path.orEmpty().trimEnd('/')
    val host = uri.host?.lowercase() ?: return key
    if (host=="zhuanlan.zhihu.com") {
        Regex("/p/([0-9]+)").matchEntire(path)?.let { return "zhihu:article:"+it.groupValues[1] }
    }
    if (host=="www.zhihu.com" || host=="zhihu.com") {
        Regex("/(?:question/[0-9]+/)?answer/([0-9]+)").matchEntire(path)?.let {
            return "zhihu:answer:"+it.groupValues[1]
        }
    }
    val normalized=uri.buildUpon().fragment(null).clearQuery().encodedPath(uri.encodedPath?.trimEnd('/'))
    for (param in uri.queryParameterNames.sorted()) {
        if (!param.startsWith("utm_",true) && param !in listOf("fbclid","gclid")) {
            uri.getQueryParameters(param).forEach { normalized.appendQueryParameter(param,it) }
        }
    }
    return "web:"+normalized.build()
}

internal fun cardVisible(view:View):Boolean {
    if (!view.isShown || !view.hasWindowFocus() || view.height==0) return false
    val rect=android.graphics.Rect()
    return view.getGlobalVisibleRect(rect) && !rect.isEmpty
}

internal class FeedQueue(context:Context,name:String?):SQLiteOpenHelper(context,name,null,4) {
    companion object {
        @Volatile private var instance:FeedQueue?=null
        fun get(context:Context):FeedQueue = instance ?: synchronized(this) {
            instance ?: FeedQueue(context.applicationContext,"recommendations.db").also { instance=it }
        }
    }

    // Protect the interval between a UI impression and its durable write.
    private val consuming = ConcurrentHashMap.newKeySet<String>()
    private val writer = CoroutineScope(SupervisorJob()+Dispatchers.IO)

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE pending(seq INTEGER PRIMARY KEY,source TEXT,rev INTEGER,k TEXT,payload TEXT,ad INTEGER,priority INTEGER NOT NULL DEFAULT 1,UNIQUE(source,rev,k))")
        db.execSQL("CREATE TABLE shown(k TEXT PRIMARY KEY)")
        db.execSQL("CREATE INDEX pending_key ON pending(k)")
        createPriorityIndex(db)
    }
    private fun createPriorityIndex(db:SQLiteDatabase) {
        db.execSQL("CREATE INDEX pending_order ON pending(source,rev,ad,priority,seq)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Older topic batches also included search hits the model did not select.
        // Invalidate only the pending web cache. Keep impressions and all Zhihu rows.
        if (oldVersion<3 && newVersion>=3) db.delete("pending","source IN (?,?)",arrayOf(TOPICS,"topicLinks"))
        if (oldVersion<4 && newVersion>=4) {
            // v3 already verified these articles. Preserve them as standard recommendations.
            db.execSQL("ALTER TABLE pending ADD COLUMN priority INTEGER NOT NULL DEFAULT 1")
            createPriorityIndex(db)
        }
    }

    private fun write(block:(SQLiteDatabase)->Unit) {
        val db=writableDatabase
        db.beginTransaction()
        try { block(db); db.setTransactionSuccessful() } finally { db.endTransaction() }
    }

    fun known(source:String,rev:Int,key:String):Boolean {
        val k=feedIdentity(key)
        return k in consuming || readableDatabase.rawQuery(
            "SELECT 1 FROM shown WHERE k=? UNION ALL SELECT 1 FROM pending WHERE source=? AND rev=? AND k=? LIMIT 1",
            arrayOf(k,source,rev.toString(),k)).use { it.moveToFirst() }
    }

    fun append(source:String,rev:Int,items:List<FeedEntry>) = write { db ->
        for (item in items) {
            val k=feedIdentity(item.key)
            if (k in consuming || (source==TOPICS && item.grade==TopicGrade.C)) continue
            db.execSQL("INSERT OR IGNORE INTO pending(source,rev,k,payload,ad,priority) SELECT ?,?,?,?,?,? WHERE NOT EXISTS (SELECT 1 FROM shown WHERE k=?)",
                arrayOf(source,rev,k,item.json().toString(),if (item.ad) 1 else 0,item.priority,k))
        }
    }

    fun pending(source:String,rev:Int,exclude:Set<String>,hideAds:Boolean):List<FeedEntry> {
        val result=mutableListOf<FeedEntry>()
        readableDatabase.rawQuery(
            "SELECT k,payload FROM pending WHERE source=? AND rev=? AND ad<=? ORDER BY ad,priority,seq",
            arrayOf(source,rev.toString(),if (hideAds) "0" else "1")).use { cursor ->
            while (result.size<FEED_BATCH && cursor.moveToNext()) {
                val k=cursor.getString(0)
                if (k !in consuming && k !in exclude) result.add(FeedEntry.decode(JSONObject(cursor.getString(1))))
            }
        }
        return result
    }

    // Count only reserve-quality links outside this batch. Don't load cached article bodies.
    fun needsTopicRefill(rev:Int,exclude:Set<String>,target:Int):Boolean {
        readableDatabase.rawQuery(
            "SELECT k FROM pending WHERE source=? AND rev=? AND ad=0 AND priority<4",
            arrayOf(TOPICS,rev.toString())).use { cursor ->
            var count=0
            while (cursor.moveToNext()) {
                val key=cursor.getString(0)
                if (key !in consuming && key !in exclude && ++count>=target) return false
            }
        }
        return true
    }

    fun consume(keys:Collection<String>) = write { db ->
        for (k in keys) {
            db.execSQL("INSERT OR IGNORE INTO shown(k) VALUES(?)",arrayOf(k))
            db.execSQL("DELETE FROM pending WHERE k=?",arrayOf(k))
        }
    }

    fun markVisible(keys:List<String>) {
        val fresh=keys.filter { consuming.add(it) }
        if (fresh.isEmpty()) return
        writer.launch {
            try { consume(fresh) }
            catch (_:android.database.sqlite.SQLiteException) { android.util.Log.w("FeedQueue","Impression write failed") }
            finally { consuming.removeAll(fresh.toSet()) }
        }
    }

    fun discardBefore(source:String,revision:Int) {
        writer.launch { writableDatabase.delete("pending","source=? AND rev<?",arrayOf(source,revision.toString())) }
    }
}
