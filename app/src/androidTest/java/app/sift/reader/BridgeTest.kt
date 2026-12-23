package app.sift.reader

import androidx.test.platform.app.InstrumentationRegistry
import app.sift.bridge.dispatch
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class BridgeTest {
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
