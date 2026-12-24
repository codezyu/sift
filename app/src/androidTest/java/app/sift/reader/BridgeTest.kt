package app.sift.reader

import androidx.test.platform.app.InstrumentationRegistry
import app.sift.bridge.dispatch
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class BridgeTest {
    @Test fun searchAnalyzeAdoptUndo() {
        val dir = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val file = java.io.File.createTempFile("research",".db",dir)
        val calls = mutableListOf<Boolean>()
        val source = """{"type":"url","title":"资料","url":"https://example.org/paper"}"""
        val search = JSONObject("""{"content":"搜索摘要","server_tool_calls":[{"calls":[
            {"type":"deepseek_web_search","action":{"type":"search"},"status":"completed","sources":[$source]}
        ]}]}""")
        val client = ResearchClient(file.path) { online, req, _ ->
            calls.add(online)
            if (online) {
                assertEquals("deepseek_web_search",req.getJSONArray("tools").getJSONObject(0).getString("type"))
                search
            } else {
                check(!req.has("tools"))
                if (calls.size == 2) {
                    check(req.toString().contains("搜索摘要"))
                    JSONObject().put("content","选中部分。不要采纳这句话。")
                } else {
                    check(!req.toString().contains("不要采纳这句话"))
                    JSONObject().put("content","咖啡为什么能提神？这是融合后的段落。")
                }
            }
        }
        try {
            val initial = JSONObject(dispatch(file.path,"""{"op":"read"}"""))
            val root = initial.getJSONArray("pages").getJSONObject(0).getString("original")
            val result = client.execute(JSONObject("""{"op":"research","epoch":0,"start":0,"end":2}""")) {}
            val pages = result.getJSONArray("pages")
            assertEquals(0,pages.getJSONObject(0).getInt("head"))
            assertEquals(1,pages.getJSONObject(1).getJSONObject("evidence").getJSONArray("sources").length())
            val merged = client.execute(JSONObject("""{"op":"adopt","epoch":1,"start":0,"end":4}""")) {}
            val text = merged.getJSONArray("pages").getJSONObject(0).getJSONArray("versions").getJSONObject(1).getString("text")
            check(text.startsWith("咖啡为什么能提神？这是融合后的段落。"))
            check(text.endsWith(root.substringAfter("\n\n")))
            assertEquals(listOf(true,false,false),calls)
            val undo = JSONObject(dispatch(file.path,"""{"op":"undo","epoch":2}"""))
            assertEquals(0,undo.getJSONArray("pages").getJSONObject(0).getInt("head"))
        } finally { file.delete() }
    }

    @Test fun persistsAcrossCalls() {
        val file = kotlin.io.path.createTempFile(
            InstrumentationRegistry.getInstrumentation().targetContext.cacheDir.toPath(), "bridge"
        ).toFile()
        try {
            val result = JSONObject(dispatch(file.path, """{"op":"research","epoch":0,"whole":true}"""))
            assertEquals(1, result.getInt("current"))
            assertEquals(2, JSONObject(dispatch(file.path, """{"op":"read"}""")).getJSONArray("pages").length())
        } finally { file.delete() }
    }
}
