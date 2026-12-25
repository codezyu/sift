package app.sift.reader

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

fun bookKey(item:JSONObject,index:Int) = if (item.has("positionId")) item.getInt("positionId").toString()
    else item.optString("scrollKey","book:$index")

class ReadingHistory(context:Context) {
    private val prefs = context.getSharedPreferences("reading-history",Context.MODE_PRIVATE)
    fun list():List<JSONObject> {
        val data = JSONArray(prefs.getString("recent","[]"))
        return (0 until data.length()).map { data.getJSONObject(it) }
    }
    private fun save(items:List<JSONObject>) {
        prefs.edit().putString("recent",JSONArray(items.take(100)).toString()).apply()
    }
    fun record(item:JSONObject,index:Int) {
        val origin = item.optJSONObject("origin")
        val key = origin?.optString("key") ?: bookKey(item,index)
        val entry = JSONObject().put("key",key).put("title",item.getString("title"))
            .put("time",System.currentTimeMillis()).put("url",origin?.optString("url"))
            .put("author",origin?.optString("author"))
        save(listOf(entry)+list().filterNot { it.getString("key")==key })
    }
    fun remove(key:String) = save(list().filterNot { it.getString("key")==key })
    fun clear() = save(emptyList())
}
