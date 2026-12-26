package app.sift.reader

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test

class LauncherIconTest {
    @Test fun launcherLayersFitTheAdaptiveIconSafeZone() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val icon=context.getDrawable(context.applicationInfo.icon) as AdaptiveIconDrawable
        checkLayer(icon.foreground)
        if (Build.VERSION.SDK_INT>=33) checkLayer(checkNotNull(icon.monochrome))
    }

    private fun checkLayer(layer:Drawable) {
        // Render the full 108 dp layer at 4x, before the launcher applies its mask.
        val size=108*4
        val radius=33*4
        val bitmap=Bitmap.createBitmap(size,size,Bitmap.Config.ARGB_8888)
        layer.setBounds(0,0,size,size)
        layer.draw(Canvas(bitmap))
        val pixels=IntArray(size*size)
        bitmap.getPixels(pixels,0,size,0,0,size,size)
        check(pixels.any { Color.alpha(it)>0 })
        for ((i,pixel) in pixels.withIndex()) {
            if (Color.alpha(pixel)==0) continue
            val x=i%size+0.5-size/2
            val y=i/size+0.5-size/2
            check(x*x+y*y<=radius*radius) { "Launcher foreground outside safe zone at ($x,$y)" }
        }
    }
}
