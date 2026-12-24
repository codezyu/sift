package app.sift.reader

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.intent.Intents
import androidx.test.espresso.intent.matcher.IntentMatchers.hasAction
import androidx.test.espresso.intent.matcher.IntentMatchers.hasData
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test

class TabsTest {
    @Test fun navigateAndOpenRelease() {
        ActivityScenario.launch(ReaderActivity::class.java).use { scenario ->
            val deadline = android.os.SystemClock.elapsedRealtime() + 5000
            var loaded = false
            while (!loaded && android.os.SystemClock.elapsedRealtime() < deadline) {
                scenario.onActivity { loaded = it.window.decorView.findViewById<android.view.ViewGroup>(android.R.id.content).childCount > 0 }
                if (!loaded) Thread.sleep(50)
            }
            onView(withText("主页")).check(matches(isSelected()))
            onView(withText("搜索")).perform(click())
            onView(withText("联网搜索")).check(matches(isDisplayed()))
            onView(withText("设置")).perform(click())
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val version = context.packageManager.getPackageInfo(context.packageName,0).versionName
            onView(withSubstring("当前版本 $version")).check(matches(isDisplayed()))
            Intents.init()
            try {
                Intents.intending(hasAction(Intent.ACTION_VIEW))
                    .respondWith(Instrumentation.ActivityResult(Activity.RESULT_OK,null))
                onView(withText("检查更新")).perform(click())
                Intents.intended(hasData("https://github.com/codezyu/sift/releases/latest"))
            } finally { Intents.release() }
            onView(withText("主页")).perform(click())
            onView(withText("新建书页")).check(matches(isDisplayed()))
        }
    }
}
