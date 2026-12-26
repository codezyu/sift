package app.sift.reader

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.Drawable
import kotlin.math.roundToInt
import android.graphics.Matrix
import android.graphics.RectF
import android.text.style.ImageSpan
import android.view.*
import android.widget.*
import coil.load
import coil.imageLoader

// Keep the marker in the same text layout for selection and scroll anchors. ReadingText
// draws the image after TextView restores its canvas, outside the text padding.
internal open class ArticlePicture(drawable:Drawable,image:String,width:Int,private val column:Int,
                                   originalWidth:Int=drawable.intrinsicWidth,originalHeight:Int=drawable.intrinsicHeight) :
    ImageSpan(drawable,image) {
    init {
        val height=(width.toDouble()*originalHeight/originalWidth.coerceAtLeast(1))
            .roundToInt().coerceAtLeast(1)
        drawable.setBounds(0,0,width,height)
    }

    override fun getSize(paint:Paint,text:CharSequence,start:Int,end:Int,fm:Paint.FontMetricsInt?):Int {
        super.getSize(paint,text,start,end,fm)
        return column
    }

    override fun draw(canvas:Canvas,text:CharSequence,start:Int,end:Int,x:Float,top:Int,y:Int,bottom:Int,paint:Paint) {
        // Reserved here, painted once in the full-width pass.
    }
}

internal class WaitingPicture(width:Int,column:Int,w:Int,h:Int) :
    ArticlePicture(android.graphics.drawable.ColorDrawable(Color.rgb(240,236,228)),"",width,column,w,h)

internal open class WebPicture(drawable:Drawable,image:String,width:Int,column:Int) :
    ArticlePicture(drawable,image,width,column)

internal class ResearchPicture(drawable:Drawable,image:String,val pageUrl:String,width:Int,column:Int) :
    WebPicture(drawable,image,width,column)

internal fun showPicture(host: Activity, picture: ImageSpan) {
    val dialog = Dialog(host,android.R.style.Theme_Material_NoActionBar_Fullscreen)
    val root = FrameLayout(host).apply { setBackgroundColor(Color.BLACK) }
    val view = ZoomImage(host)
    root.addView(view,FrameLayout.LayoutParams(-1,-1))
    val pad = (20*host.resources.displayMetrics.density).toInt()
    if (picture is ResearchPicture) {
        val page = android.net.Uri.parse(picture.pageUrl)
        root.addView(TextView(host).apply {
            text = "图片出处 · "+page.host+"  ↗"
            setTextColor(Color.WHITE)
            setBackgroundColor(0x88000000.toInt())
            setPadding(pad,pad,pad,pad)
            setOnClickListener {
                try {
                    host.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,page))
                } catch (_:android.content.ActivityNotFoundException) {
                    Toast.makeText(host,"无法打开来源网页",Toast.LENGTH_SHORT).show()
                }
            }
        },FrameLayout.LayoutParams(-2,-2,Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
    }
    root.addView(TextView(host).apply {
        text = "关闭"
        textSize = 16f
        setTextColor(Color.WHITE)
        setBackgroundColor(0x66000000)
        setPadding(pad,pad,pad,pad)
        setOnClickListener { dialog.dismiss() }
    },FrameLayout.LayoutParams(-2,-2,Gravity.TOP or Gravity.END))
    dialog.setContentView(root)
    dialog.show()
    val thumbnail = picture.drawable.constantState?.newDrawable(host.resources)?.mutate()
    val loader=if (picture is WebPicture) WebSource.pictureLoader(host) else host.imageLoader
    view.load(picture.source,loader) {
        if (picture !is WebPicture) addHeader("Referer",ZhihuSite.HOME)
        size(2560,3200)
        placeholder(thumbnail)
        error(thumbnail)
        listener(onSuccess={ _,_ -> view.fit() },onError={ _,_ -> view.fit() })
    }
}

private class ZoomImage(host:Activity) : ImageView(host) {
    private var zoom = 1f
    private val transform = Matrix()
    private val pinch = ScaleGestureDetector(context,object:ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector:ScaleGestureDetector):Boolean {
            scale(zoom*detector.scaleFactor,detector.focusX,detector.focusY)
            return true
        }
    })
    private val taps = GestureDetector(context,object:GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e:MotionEvent) = true
        override fun onDoubleTap(e:MotionEvent):Boolean {
            if (zoom>1.01f) fit() else scale(3f,e.x,e.y)
            return true
        }
        override fun onScroll(e1:MotionEvent?,e2:MotionEvent,dx:Float,dy:Float):Boolean {
            if (!pinch.isInProgress && e2.pointerCount==1) {
                transform.postTranslate(-dx,-dy)
                constrain()
            }
            return true
        }
    })
    init { scaleType=ScaleType.MATRIX; contentDescription="图片，双击放大或还原" }

    override fun onSizeChanged(w:Int,h:Int,oldw:Int,oldh:Int) {
        super.onSizeChanged(w,h,oldw,oldh)
        fit()
    }
    fun fit() {
        val d=drawable ?: return
        if (width==0 || height==0 || d.intrinsicWidth<=0 || d.intrinsicHeight<=0) return
        zoom=1f
        transform.setRectToRect(RectF(0f,0f,d.intrinsicWidth.toFloat(),d.intrinsicHeight.toFloat()),
            RectF(0f,0f,width.toFloat(),height.toFloat()),Matrix.ScaleToFit.CENTER)
        imageMatrix=transform
    }
    private fun scale(target:Float,x:Float,y:Float) {
        val value=target.coerceIn(1f,8f)
        transform.postScale(value/zoom,value/zoom,x,y)
        zoom=value
        constrain()
    }
    private fun constrain() {
        val d=drawable ?: return
        val rect=RectF(0f,0f,d.intrinsicWidth.toFloat(),d.intrinsicHeight.toFloat())
        transform.mapRect(rect)
        fun shift(lo:Float,hi:Float,limit:Int) = when {
            hi-lo<limit -> (limit-lo-hi)/2
            lo>0 -> -lo
            hi<limit -> limit-hi
            else -> 0f
        }
        transform.postTranslate(shift(rect.left,rect.right,width),shift(rect.top,rect.bottom,height))
        imageMatrix=transform
    }
    override fun onTouchEvent(event:MotionEvent):Boolean {
        pinch.onTouchEvent(event)
        taps.onTouchEvent(event)
        return true
    }
}
