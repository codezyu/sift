package app.sift.reader

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.icu.text.BreakIterator
import android.text.Spanned
import android.view.*
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min

/** The range belongs to this view. No TextView selection or Android ActionMode is started. */
internal class ReadingText(context: Context) : TextView(context) {
    private val density = resources.displayMetrics.density
    private fun dp(value: Int) = (value*density).toInt()
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color=Color.rgb(157,65,41); strokeWidth=2*density }
    private val shade = Paint().apply { color=Color.argb(90,220,150,91) }
    private val highlight = Path()
    private val visibleArea=Rect()
    private var hasPictures=false
    private var reservePictures:((Int)->Unit)?=null
    private var leftEdge = -1
    private var rightEdge = -1
    private var downX = 0f
    private var downY = 0f
    private var moved = false
    private var drag = 0
    private var popup:PopupWindow? = null
    internal val visiblePanel get() = popup?.takeIf { it.isShowing }?.contentView
    private val character by lazy { BreakIterator.getCharacterInstance(Locale.CHINESE) }
    private val word by lazy { BreakIterator.getWordInstance(Locale.CHINESE) }
    var researchPanel: ((Int,Int,Boolean)->View?)? = null
    var onSelectionBegin:(()->Unit)?=null
    var onClear: (() -> Unit)? = null
    var wordRange: ((Int)->Pair<Int,Int>?)? = null
    private var fresh=false
    var adopt: ((Int,Int)->Unit)? = null
    var copyText: ((Int,Int)->String)? = null
    val selectedRange get() = if (leftEdge<0) null else leftEdge until rightEdge
    internal val tools get() = listOfNotNull(
if (adopt!=null) "采纳选中" else null,"复制","全选")

    init {
        isLongClickable=false
        isClickable=true
        setTextClassifier(android.view.textclassifier.TextClassifier.NO_OP)
        setPadding(0,dp(10),0,dp(14))
    }

    private val hold = Runnable {
        if (layout==null || moved || text.isEmpty() || !isAttachedToWindow) return@Runnable
        val line=layout.getLineForVertical((downY-totalPaddingTop).toInt())
        if (downY<totalPaddingTop || downY>height-totalPaddingBottom ||
            downX<layout.getLineLeft(line)+totalPaddingLeft || downX>layout.getLineRight(line)+totalPaddingLeft) return@Runnable
        val hit=getOffsetForPosition(downX,downY)
        val offset=(if (hit>0 && x(hit)>downX && layout.getLineForOffset(hit)==line) hit-1 else hit)
            .coerceIn(0,text.length-1)
        if (text is android.text.Spanned && (text as android.text.Spanned)
                .getSpans(offset,offset+1,android.text.style.ImageSpan::class.java).isNotEmpty()) return@Runnable
        val value=text.toString()
        word.setText(value)
        character.setText(value)
        val rich=text as? Spanned
        val formula=rich?.getSpans(offset,offset+1,FormulaSpan::class.java)?.firstOrNull()
        val bounds=if (rich!=null && formula!=null) rich.getSpanStart(formula) to rich.getSpanEnd(formula)
            else wordRange?.invoke(offset)
        val a=bounds?.first ?: word.preceding(offset+1).coerceAtLeast(0)
        val b=bounds?.second ?: word.following(offset).let { if (it<0) value.length else it }
        if (a>=b || value.substring(a,b).isBlank()) return@Runnable
        onSelectionBegin?.invoke()
        leftEdge=a
        rightEdge=b
        drag=2
        parent?.requestDisallowInterceptTouchEvent(true)
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        fresh=true
        invalidate()
    }

    fun clearRange():Boolean {
        removeCallbacks(hold)
        popup?.setOnDismissListener(null)
        popup?.dismiss()
        popup=null
        drag=0
        parent?.requestDisallowInterceptTouchEvent(false)
        if (leftEdge<0) return false
        onClear?.invoke()
        fresh=false
        leftEdge=-1
        rightEdge=-1
        invalidate()
        return true
    }

    private fun x(pos:Int) = totalPaddingLeft + layout.getPrimaryHorizontal(pos)
    private fun y(pos:Int, first:Boolean):Int {
        val line=layout.getLineForOffset(pos)
        return totalPaddingTop + if (first) layout.getLineTop(line) else layout.getLineBottom(line)
    }
    private fun near(event:MotionEvent,pos:Int,first:Boolean) =
        abs(event.x-x(pos))<=dp(21) && abs(event.y-y(pos,first))<=dp(21)

    override fun onTouchEvent(event:MotionEvent):Boolean {
        if (layout==null) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX=event.x
                downY=event.y
                moved=false
                drag=when {
                    leftEdge<0 -> 0
                    near(event,leftEdge,true) -> -1
                    near(event,rightEdge,false) -> 1
                    else -> 0
                }
                if (drag==0) postDelayed(hold,ViewConfiguration.getLongPressTimeout().toLong())
                else {
                    popup?.setOnDismissListener(null)
                    popup?.dismiss()
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (abs(event.x-downX)>slop || abs(event.y-downY)>slop) {
                    moved=true
                    removeCallbacks(hold)
                }
                if (drag!=0 && moved) {
                    popup?.setOnDismissListener(null)
                    popup?.dismiss()
                    val offset=getOffsetForPosition(event.x,event.y).coerceIn(0,text.length)
                    if (drag==2) drag=if (offset<leftEdge) -1 else 1
                    if (drag<0 && offset<rightEdge) {
                        leftEdge=if (character.isBoundary(offset)) offset else character.preceding(offset)
                    } else if (drag>0 && offset>leftEdge) {
                        rightEdge=if (character.isBoundary(offset)) offset else character.following(offset)
                    }
                    val visible=Rect()
                    if (getLocalVisibleRect(visible)) {
                        if (event.y<visible.top+dp(24) || event.y>visible.bottom-dp(24)) {
                            requestRectangleOnScreen(Rect(0,event.y.toInt()-dp(36),width,event.y.toInt()+dp(36)),true)
                        }
                    }
                    invalidate()
                }
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(hold)
                parent?.requestDisallowInterceptTouchEvent(false)
                if (drag!=0) {
                    drag=0
                    showTools()
                } else if (!moved && !clearRange()) performClick()
            }
            MotionEvent.ACTION_CANCEL -> clearRange()
        }
        return true
    }

    override fun performClick() = super.performClick()

    fun setArticleGutter(gutter:Int,spacing:Float) {
        setPadding(gutter,paddingTop,gutter,paddingBottom)
        // A line multiplier would also multiply each image's height by the reading preference.
        val metrics=paint.fontMetricsInt
        setLineSpacing((metrics.descent-metrics.ascent)*(spacing-1f),1f)
    }

    fun reserveImageSpace(notes:ReadingNotes,sizes:org.json.JSONArray) {
        if (sizes.length()==0) return
        reservePictures={ width ->
            val column=width-totalPaddingLeft-totalPaddingRight
            for (i in 0 until sizes.length()) {
                val size=sizes.optJSONArray(i) ?: continue
                val marker="〔图 "+(i+1)+"〕"
                val offset=notes.body.indexOf(marker)
                if (offset<0) continue
                val start=notes.displayOffset(offset)
                insertPicture(WaitingPicture(width,column,size.getInt(0),size.getInt(1)),start,start+marker.length)
            }
        }
    }

    override fun onMeasure(widthMeasureSpec:Int,heightMeasureSpec:Int) {
        val width=MeasureSpec.getSize(widthMeasureSpec)
        if (width>totalPaddingLeft+totalPaddingRight) {
            val reserve=reservePictures
            reservePictures=null
            reserve?.invoke(width)
        }
        super.onMeasure(widthMeasureSpec,heightMeasureSpec)
    }

    fun insertPicture(picture:ArticlePicture,start:Int,end:Int) {
        hasPictures=true
        (text as android.text.Spannable).setSpan(picture,start,end,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    fun linkAt(x:Float,y:Float):ReadingLink? {
        val content=text as? Spanned ?: return null
        val offset=getOffsetForPosition(x,y)
        val line=layout.getLineForVertical((y-totalPaddingTop).toInt())
        if (x-totalPaddingLeft !in layout.getLineLeft(line)..layout.getLineRight(line)) return null
        return content.getSpans(offset,offset,ReadingLink::class.java).firstOrNull()
    }

    fun pictureAt(x:Float,y:Float):ArticlePicture? {
        val lines=layout ?: return null
        if (!hasPictures || x<0 || x>=width) return null
        val content=text as Spanned
        val local=y-totalPaddingTop
        val line=lines.getLineForVertical(local.toInt())
        val top=lines.getLineTop(line)
        return content.getSpans(lines.getLineStart(line),lines.getLineEnd(line),ArticlePicture::class.java)
            .firstOrNull { it !is WaitingPicture && local>=top && local<top+it.drawable.bounds.height() }
    }

    private fun drawPictures(canvas:Canvas) {
        val lines=layout ?: return
        if (!canvas.getClipBounds(visibleArea)) return
        val first=lines.getLineForVertical(visibleArea.top-totalPaddingTop)
        val last=lines.getLineForVertical(visibleArea.bottom-totalPaddingTop)
        val content=text as Spanned
        val pictures=content.getSpans(lines.getLineStart(first),lines.getLineEnd(last),ArticlePicture::class.java)
        for (picture in pictures) {
            val line=lines.getLineForOffset(content.getSpanStart(picture))
            val saved=canvas.save()
            canvas.translate(0f,(totalPaddingTop+lines.getLineTop(line)).toFloat())
            picture.drawable.draw(canvas)
            canvas.restoreToCount(saved)
        }
    }

    override fun onDraw(canvas:Canvas) {
        super.onDraw(canvas)
        if (hasPictures) drawPictures(canvas)
        if (leftEdge<0 || rightEdge>text.length || layout==null) return
        highlight.reset()
        layout.getSelectionPath(leftEdge,rightEdge,highlight)
        highlight.offset(totalPaddingLeft.toFloat(),totalPaddingTop.toFloat())
        canvas.drawPath(highlight,shade)
        for (first in listOf(true,false)) {
            val pos=if (first) leftEdge else rightEdge
            val px=x(pos)
            val py=y(pos,first).toFloat()
            canvas.drawLine(px,py,px,y(pos,!first).toFloat(),ink)
            canvas.drawCircle(px,py+(if (first) -4 else 4)*density,5*density,ink)
        }
    }

    fun selectAllText() {
        leftEdge=0
        rightEdge=text.length
        invalidate()
        showTools()
    }

    private fun choose(label:String) {
        val a=leftEdge
        val b=rightEdge
        if (a<0 || b>text.length) return
        if (label=="全选") {
            leftEdge=0
            rightEdge=text.length
            invalidate()
            showTools()
            return
        }
        clearRange()
        when (label) {
            "采纳选中" -> adopt?.invoke(a,b)
            "复制" -> context.getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("Sift",copyText?.invoke(a,b) ?: text.subSequence(a,b).toString()))
        }
    }

    private fun showTools() {
        if (leftEdge<0 || !isAttachedToWindow) return
        popup?.setOnDismissListener(null)
        popup?.dismiss()
        val custom=researchPanel
        val controls=custom?.invoke(leftEdge,rightEdge,fresh)
        fresh=false
        if (custom!=null && controls==null) { clearRange(); return }
        val row=LinearLayout(context).apply {
            background=GradientDrawable().apply { setColor(Color.rgb(55,48,41)); cornerRadius=dp(12).toFloat() }
        }
        if (controls==null) for (name in tools) {
            row.addView(TextView(context).apply {
                text=name
                gravity=Gravity.CENTER
                setTextColor(if (name=="深搜") Color.rgb(255,199,156) else Color.WHITE)
                textSize=15f
                setPadding(dp(11),0,dp(11),0)
                minWidth=dp(48)
                minHeight=dp(46)
                setOnClickListener { choose(name) }
            })
        }
        val area=Rect()
        if (!getLocalVisibleRect(area)) return
        val panel=controls ?: row
        val w=if (custom==null) width else min(width,dp(400))
        panel.measure(MeasureSpec.makeMeasureSpec(w,if (custom!=null) MeasureSpec.EXACTLY else MeasureSpec.AT_MOST),
            MeasureSpec.makeMeasureSpec((area.height().coerceAtLeast(dp(240))).coerceAtMost((rootView.height*0.75f).toInt()),MeasureSpec.AT_MOST))
        val location=IntArray(2)
        getLocationInWindow(location)
        val start=y(leftEdge,true)
        val end=y(rightEdge,false)
        val top=if (start-dp(16)-panel.measuredHeight>=area.top) start-dp(16)-panel.measuredHeight
            else min(end+dp(16),area.bottom-panel.measuredHeight).coerceAtLeast(area.top)
        val center=(x(leftEdge)+x(rightEdge))/2
        val left=(center-panel.measuredWidth/2).toInt().coerceIn(0,(width-panel.measuredWidth).coerceAtLeast(0))
        popup=PopupWindow(panel,panel.measuredWidth,panel.measuredHeight,custom!=null).apply {
            setTouchModal(false)
            isOutsideTouchable=false
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            softInputMode=WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            setOnDismissListener {
                if (drag==0 && popup===this) {
                    popup=null
                    clearRange()
                }
            }
            elevation=dp(5).toFloat()
            isClippingEnabled=true
            showAtLocation(this@ReadingText,Gravity.TOP or Gravity.LEFT,location[0]+left,location[1]+top)
        }
    }

    override fun onDetachedFromWindow() {
        clearRange()
        super.onDetachedFromWindow()
    }
}
