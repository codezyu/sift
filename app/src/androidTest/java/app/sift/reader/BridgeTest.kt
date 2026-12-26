package app.sift.reader

import androidx.test.platform.app.InstrumentationRegistry
import app.sift.bridge.dispatch
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class BridgeTest {
    @Test fun combineUsesTwoPinnedSourcesAndOneWritingCall() {
        val file=java.io.File.createTempFile("combine",".db",InstrumentationRegistry.getInstrumentation().targetContext.cacheDir)
        try {
            dispatch(file.path,"""{"op":"new","epoch":0,"text":"左边材料"}""")
            dispatch(file.path,"""{"op":"new","epoch":1,"text":"右边材料"}""")
            var calls=0
            val result=ResearchClient(file.path) { role,payload,_ ->
                calls++
                check(role==Role.COMBINE && !payload.has("tools"))
                val user=payload.getJSONArray("messages").getJSONObject(1).getString("content")
                check(user.contains("左边材料") && user.contains("右边材料") && user.contains("找出差异"))
                JSONObject().put("content","从两种角度看\n材料一[1]与材料二[2]")
            }.execute(JSONObject("""{"op":"combine","question":"找出差异","taskId":"t","books":[
                {"key":"revision:0","version":0},{"key":"revision:1","version":0}]}""")) {}
            check(calls==1 && result.getInt("current")==1)
            val combined=result.getJSONArray("pages").getJSONObject(2)
            check(combined.getJSONArray("references").length()==2 && combined.getString("title")=="从两种角度看")
        } finally { file.delete() }
    }

    @Test fun illustrationsReuseTheExistingTwoModelCalls() {
        val dir = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val file = java.io.File.createTempFile("illustration",".db",dir)
        val calls = mutableListOf<Role>()
        val client = ResearchClient(file.path) { role, request, _ ->
            calls.add(role)
            if (role==Role.RESEARCH) {
                check(request.getJSONArray("tools").length()==1)
                JSONObject("""{"content":"检索摘要","server_tool_calls":[{"calls":[{
                    "type":"deepseek_web_search","kind":"image_search","action":{"type":"search","queries":[]},
                    "status":"completed","sources":[{"title":"月球轨道","url":"https://example.org/source",
                    "image_url":"https://cdn.example.org/orbit.jpg"}]}]}]}""")
            } else {
                check(role==Role.ANALYZE && !request.has("tools"))
                val messages=request.getJSONArray("messages")
                val candidate=JSONObject(messages.getJSONObject(1).getString("content")).getJSONArray("images").getJSONObject(0)
                assertEquals("月球轨道",candidate.getString("title"))
                JSONObject().put("content","第一段\n[[SIFT_IMAGE:1]]\n第二段")
            }
        }
        try {
            dispatch(file.path,"""{"op":"new","epoch":0,"text":"月球"}""")
            client.execute(JSONObject("""{"op":"research","epoch":1,"whole":true}""")) {}
            assertEquals(listOf(Role.RESEARCH,Role.ANALYZE),calls)
            val saved=JSONObject(dispatch(file.path,"""{"op":"read"}""")).getJSONArray("pages").getJSONObject(1)
            assertEquals("第一段\n\n〔配图 1〕\n\n第二段",saved.getString("original"))
            assertEquals("https://cdn.example.org/orbit.jpg",
                saved.getJSONObject("evidence").getJSONArray("figures").getJSONObject(0).getString("image"))
            check(WebSource.imageUrl("https://127.0.0.1/a")==null)
            check(WebSource.imageUrl("https://user:pw@images.example.org/pic")==null)
        } finally { file.delete() }
    }

    @Test fun noSearchMeansNoAnalysisAndNoSave() {
        val dir = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val file = java.io.File.createTempFile("missing",".db",dir)
        try {
            val client = ResearchClient(file.path) { search, _, _ ->
                check(search.service == Service.SEARCH)
                JSONObject().put("content","未检索的回答 https://example.org")
            }
            val args = JSONObject("""{"op":"search","question":"为什么","epoch":0}""")
            val failure = runCatching { client.execute(args) {} }.exceptionOrNull()
            check(failure is ReaderError && failure.explanation.contains("联网搜索结果"))
            check(!args.optBoolean("retryAnalysis"))
            assertEquals(0,JSONObject(dispatch(file.path,"""{"op":"read"}""")).getInt("epoch"))
        } finally { file.delete() }
    }

    @Test fun retryAnalysisReusesSearchAndCreatesRoot() {
        val dir = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val file = java.io.File.createTempFile("retry",".db",dir)
        val args = JSONObject("""{"op":"search","question":"为什么","epoch":0}""")
        val calls = mutableListOf<Boolean>()
        val client = ResearchClient(file.path) { search, _, _ ->
            calls.add(search.service == Service.SEARCH)
            if (search == Role.SEARCH) JSONObject("""{"content":"检索结果","server_tool_calls":[{"calls":[
                {"type":"deepseek_web_search","action":{"type":"search"},"status":"completed",
                "sources":[{"url":"https://example.org"}]}]}]}""")
            else if (calls.size == 2) throw ReaderError("分析超时")
            else JSONObject().put("content","完整回答")
        }
        try {
            check(runCatching { client.execute(args) {} }.exceptionOrNull() is ReaderError)
            check(args.getBoolean("retryAnalysis"))
            val saved = client.execute(args) {}.getJSONArray("pages").getJSONObject(0)
            assertEquals("完整回答",saved.getString("original"))
            check(!saved.has("parent"))
            assertEquals(listOf(true,false,false),calls)
        } finally { file.delete() }
    }

    @Test fun searchAnalyzeAdoptUndo() {
        val dir = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val file = java.io.File.createTempFile("research",".db",dir)
        val calls = mutableListOf<Boolean>()
        val source = """{"type":"url","title":"资料","url":"https://example.org/paper"}"""
        val search = JSONObject("""{"content":"搜索摘要","server_tool_calls":[{"calls":[
            {"type":"deepseek_web_search","action":{"type":"search"},"status":"completed","sources":[$source]}
        ]}]}""")
        val client = ResearchClient(file.path) { online, req, _ ->
            calls.add(online.service == Service.SEARCH)
            if (online == Role.RESEARCH) {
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
            val initial = JSONObject(dispatch(file.path,"""{"op":"new","epoch":0,"text":"第一段\n\n第二段"}"""))
            val root = initial.getJSONArray("pages").getJSONObject(0).getString("original")
            val result = client.execute(JSONObject("""{"op":"research","epoch":1,"start":0,"end":2}""")) {}
            val pages = result.getJSONArray("pages")
            assertEquals(0,pages.getJSONObject(0).getInt("head"))
            assertEquals(1,pages.getJSONObject(1).getJSONObject("evidence").getJSONArray("sources").length())
            val merged = client.execute(JSONObject("""{"op":"adopt","epoch":2,"start":0,"end":4}""")) {}
            val text = merged.getJSONArray("pages").getJSONObject(0).getJSONArray("versions").getJSONObject(1).getString("text")
            check(text.startsWith("咖啡为什么能提神？这是融合后的段落。"))
            check(text.endsWith(root.substringAfter("\n\n")))
            assertEquals(listOf(true,false,false),calls)
            val undo = JSONObject(dispatch(file.path,"""{"op":"undo","epoch":3}"""))
            assertEquals(0,undo.getJSONArray("pages").getJSONObject(0).getInt("head"))
        } finally { file.delete() }
    }

    @Test fun persistsAcrossCalls() {
        val file = kotlin.io.path.createTempFile(
            InstrumentationRegistry.getInstrumentation().targetContext.cacheDir.toPath(), "bridge"
        ).toFile()
        try {
            val result = JSONObject(dispatch(file.path, """{"op":"new","epoch":0,"text":"我的笔记"}"""))
            assertEquals(0, result.getInt("current"))
            assertEquals(1, JSONObject(dispatch(file.path, """{"op":"read"}""")).getJSONArray("pages").length())
        } finally { file.delete() }
    }
}
