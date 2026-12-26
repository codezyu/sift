package app.sift.reader

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.*
import android.widget.*
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

internal enum class Mark(val code:String,val label:String,val tint:Int) {
    KEEP("keep","保留",0xFFF9EAC0.toInt()),
    LOCK("lock","锁定",0xFFDCEBDD.toInt()),
    DELETE("delete","删除",0xFFF0EEEB.toInt()),
    NORMAL("plain","普通",Color.TRANSPARENT)
}

internal data class Piece(val start:Int,val end:Int,var mark:Mark=Mark.NORMAL) {
    fun asJson()=JSONObject().put("start",start).put("end",end).put("kind",mark.code)
}

internal class Paragraphs(val text:String, stored:JSONArray?, val focus:IntRange?=null) {
    val parts=mutableListOf<Piece>()
    private val changes=java.util.ArrayDeque<Pair<Int,Mark>>()
    init {
        val saved=mutableListOf<Piece>()
        val cuts=sortedSetOf(0,text.length)
        for (i in 0 until (stored?.length() ?: 0)) {
            val item=stored!!.getJSONObject(i)
            val a=item.getInt("start")
            val b=item.getInt("end")
            if (a !in 0 until b || b>text.length) continue
            val kind=Mark.entries.firstOrNull { it.code==item.getString("kind") } ?: continue
            saved.add(Piece(a,b,kind))
            cuts.add(a); cuts.add(b)
        }
        for (breaks in Regex("\\n+").findAll(text)) {
            cuts.add(breaks.range.first)
            cuts.add(breaks.range.last+1)
        }
        if (focus!=null) { cuts.add(focus.first); cuts.add(focus.last+1) }
        var next=0
        for ((a,b) in cuts.zipWithNext()) {
            if (text.substring(a,b).isBlank()) continue
            while (next<saved.size && saved[next].end<=a) next++
            val old=saved.getOrNull(next)?.takeIf { it.start<=a && b<=it.end }?.mark ?: Mark.NORMAL
            parts.add(Piece(a,b,old))
            if (focus!=null && a in focus && old==Mark.NORMAL) set(parts.lastIndex,Mark.KEEP)
        }
    }
    val dirty get()=changes.isNotEmpty()
    val count get()=parts.count { it.mark==Mark.KEEP || it.mark==Mark.LOCK }
    fun set(index:Int,kind:Mark) {
        val part=parts[index]
        if (part.mark==kind) return
        changes.push(index to part.mark)
        part.mark=kind
    }
    fun undo():Int? {
        val (index,before)=changes.poll() ?: return null
        parts[index].mark=before
        return index
    }
    fun marks(selectedOnly:Boolean=false):JSONArray {
        val array=JSONArray()
        for (part in parts) if (part.mark!=Mark.NORMAL && (!selectedOnly || part.mark!=Mark.DELETE)) array.put(part.asJson())
        return array
    }
}

internal class Organizer(
    private val host:Activity,
    private val doc:Paragraphs,
    private val child:Boolean,
    private val summary:Boolean,
    private val submit:(String,JSONObject)->Boolean,
    private val edit:(Int,Int)->Unit,
    private val parentTitle:String?=null
) {
    private val dialog=Dialog(host,android.R.style.Theme_Material_Light_NoActionBar)
    private val ink=Color.rgb(51,46,38)
    private val accent=Color.rgb(155,64,41)
    private val paper=Color.rgb(250,248,241)
    private val muted=Color.rgb(104,98,88)
    private var brush=Mark.KEEP
    private fun dp(n:Int)=(n*host.resources.displayMetrics.density).toInt()
    private fun group(row:Boolean=false)=LinearLayout(host).apply {
        orientation=if (row) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        if (row) gravity=Gravity.CENTER_VERTICAL
    }
    private fun label(value:String,size:Int,color:Int=ink)=TextView(host).apply {
        text=value
        textSize=size.toFloat()
        setTextColor(color)
    }
    private fun even(parent:LinearLayout,name:String,block:()->Unit):TextView {
        val view=label(name,15,accent).apply {
            gravity=Gravity.CENTER
            minHeight=dp(48)
            isFocusable=true
            setOnClickListener { block() }
        }
        parent.addView(view,LinearLayout.LayoutParams(0,-2,1f))
        return view
    }
    private val counter=label("",14,muted)
    private val palette=group(true)
    private val lines=group()
    private val scroller=ScrollView(host)
    private lateinit var undo:TextView
    private fun toast(msg:String)=Toast.makeText(host,msg,Toast.LENGTH_SHORT).show()

    private fun status() {
        val locked=doc.parts.count { it.mark==Mark.LOCK }
        val deleted=doc.parts.count { it.mark==Mark.DELETE }
        counter.text="已选 "+doc.count+" 处（锁定 $locked）   待删除 $deleted"
        undo.isEnabled=doc.dirty
        undo.alpha=if (doc.dirty) 1f else 0.4f
    }
    private fun paint(index:Int) {
        val part=doc.parts[index]
        val line=lines.getChildAt(index) as LinearLayout
        val text=line.getChildAt(1) as TextView
        val badge=line.getChildAt(0) as TextView
        val deleted=part.mark==Mark.DELETE
        badge.text=when(part.mark) {
            Mark.NORMAL -> (index+1).toString()
            Mark.KEEP -> "✓"
            Mark.LOCK -> "锁"
            Mark.DELETE -> "×"
        }
        line.contentDescription="第"+(index+1)+"段，"+part.mark.label+"。"+text.text
        text.paintFlags=if (deleted) text.paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
            else text.paintFlags and Paint.STRIKE_THRU_TEXT_FLAG.inv()
        text.setTextColor(if(deleted) muted else ink)
        line.background=GradientDrawable().apply {
            cornerRadius=dp(9).toFloat()
            setColor(part.mark.tint)
        }
    }
    private fun change(index:Int,kind:Mark) {
        val old=doc.parts[index].mark
        if (old==Mark.LOCK && kind!=Mark.NORMAL) {
            toast("先选择「普通」解锁这一段")
            return
        }
        doc.set(index,if (old==kind) Mark.NORMAL else kind)
        paint(index)
        status()
    }
    private fun palette() {
        for ((n,mark) in Mark.entries.withIndex()) {
            val button=palette.getChildAt(n) as TextView
            button.background=GradientDrawable().apply {
                cornerRadius=dp(8).toFloat()
                setColor(if (mark==brush) accent else paper)
            }
            button.setTextColor(if (mark==brush) Color.WHITE else ink)
            button.isSelected=mark==brush
        }
    }
    private fun row(n:Int,part:Piece) {
        val line=group(true).apply {
            setPadding(dp(4),dp(13),dp(12),dp(13))
            minimumHeight=dp(56)
            isFocusable=true
            setOnClickListener { change(n,brush) }
            setOnLongClickListener {
                AlertDialog.Builder(host).setItems(arrayOf("保留","锁定","删除","恢复普通","修改这一段")) { _,i ->
                    if (i<4) {
                        if (doc.parts[n].mark!=Mark.entries[i]) change(n,Mark.entries[i])
                    } else if (part.mark==Mark.LOCK) toast("先解锁并保存修改")
                    else if (doc.dirty) toast("请先保存修改，再修改文字")
                    else { dialog.dismiss(); edit(part.start,part.end) }
                }.show()
                true
            }
        }
        val detector=GestureDetector(host,object:GestureDetector.SimpleOnGestureListener(){
            override fun onDown(e:MotionEvent)=true
            override fun onSingleTapConfirmed(e:MotionEvent):Boolean = line.performClick()
            override fun onLongPress(e:MotionEvent) { line.performLongClick() }
            override fun onDoubleTap(e:MotionEvent):Boolean { change(n,Mark.KEEP); return true }
            override fun onFling(e1:MotionEvent?,e2:MotionEvent,velocityX:Float,velocityY:Float):Boolean {
                val start=e1 ?: return false
                if (start.x-e2.x<dp(60) || abs(velocityX)<2*abs(velocityY)) return false
                if (part.mark!=Mark.DELETE) change(n,Mark.DELETE)
                return true
            }
        })
        line.setOnTouchListener { _,e -> detector.onTouchEvent(e); true }
        line.addView(label("",15,accent).apply { gravity=Gravity.CENTER },dp(36),-2)
        line.addView(label(doc.text.substring(part.start,part.end),18).apply {
            typeface=Typeface.SERIF
            setLineSpacing(0f,1.38f)
        },LinearLayout.LayoutParams(0,-2,1f))
        lines.addView(line,LinearLayout.LayoutParams(-1,-2).apply { bottomMargin=dp(6) })
        paint(n)
    }
    private fun exit() {
        if (!doc.dirty) { dialog.dismiss(); return }
        AlertDialog.Builder(host).setMessage("放弃本次未应用的标记？")
            .setNegativeButton("继续整理",null).setPositiveButton("放弃") { _,_ -> dialog.dismiss() }.show()
    }
    private fun confirm(op:String,only:Boolean=false) {
        if ((only || op=="adopt" || op=="setSummary") && doc.count==0) { toast("请先标记保留或锁定的文字"); return }
        if (doc.parts.all { it.mark==Mark.DELETE }) { toast("至少保留一段正文"); return }
        if (op=="tidy" && doc.parts.none { it.mark==Mark.NORMAL }) {
            toast("没有可改写的普通文字，可直接保存修改")
            return
        }
        val args=JSONObject()
        val instruction=EditText(host).apply { hint="例如，合并重复论述，保留数据"; maxLines=4 }
        val target=parentTitle?.let { "《$it》" } ?: "上页"
        val title=when {
            only -> "仅保留所选"
            op=="tidy" -> "AI 整理"
            op=="adopt" -> "将选段补入$target"
            op=="setSummary" -> "固定到"+target+"文首"
            else -> "保存修改"
        }
        val count=doc.parts.count { it.mark==Mark.DELETE }
        val note=when {
            only -> "本文保留 "+doc.count+" 处选中文字，移除其余 "+(doc.parts.size-doc.count)+" 处。原始版本仍可查看。"
            op=="tidy" -> "移除 $count 处删除标记的内容。只将普通文字交给 OpenCode Go，保留和锁定的部分原样放回。"
            op=="adopt" -> "只将选中的 "+doc.count+" 处内容作为材料融合到上页。当前回答不变，锁定只保护本页。"
            op=="setSummary" -> "把选中的文字原样放在上页开头。当前回答不变。"
            else -> "保留普通、保留和锁定的文字，移除 $count 处标记删除的文字。"
        }
        val undoHint=when(op) {
            "setSummary" -> "可在上页摘要旁撤销固定。"
            "adopt" -> "可在上页点融合标记撤销。"
            else -> "可在本文的更多操作里撤销上次修改。"
        }
        val builder=AlertDialog.Builder(host).setTitle(title).setMessage(note+"\n"+undoHint)
            .setNegativeButton("取消",null)
        if (op=="tidy") builder.setView(instruction)
        builder.setPositiveButton("确定") { _,_ ->
            if (op=="adopt" || op=="setSummary") args.put("parts",doc.marks(true))
            else args.put("marks",doc.marks()).put("only",only)
            if (op=="tidy") args.put("question",instruction.text.toString().trim())
            if (submit(op,args)) dialog.dismiss()
        }.show()
    }
    fun show():Dialog {
        val main=group().apply { setBackgroundColor(paper); fitsSystemWindows=true; setPadding(dp(13),0,dp(13),dp(6)) }
        val top=group(true)
        even(top,"取消") { exit() }
        top.addView(label("整理文章",19).apply { gravity=Gravity.CENTER; typeface=Typeface.DEFAULT_BOLD },LinearLayout.LayoutParams(0,-2,2f))
        undo=even(top,"撤回标记") { doc.undo()?.let { paint(it); status() } }
        main.addView(top)
        for (mark in Mark.entries) even(palette,mark.label) { brush=mark; palette() }
        palette()
        main.addView(palette)
        main.addView(label("选择上方操作后点段落。双击保留，左滑删除，长按修改。",13,muted)
            .apply { setPadding(dp(6),dp(9),dp(6),dp(9)) })
        doc.parts.forEachIndexed { n,part -> row(n,part) }
        scroller.addView(lines)
        main.addView(scroller,LinearLayout.LayoutParams(-1,0,1f))
        counter.gravity=Gravity.CENTER
        main.addView(counter,-1,dp(32))
        val bottom=group(true)
        even(bottom,"只保留所选") { confirm("curate",true) }
        even(bottom,"保存修改") { confirm("curate") }
        main.addView(bottom)
        val other=group(true)
        even(other,"AI 整理") { confirm("tidy") }
        if (child) even(other,if (summary) "固定到文首" else "补入上页") { confirm(if(summary) "setSummary" else "adopt") }
        main.addView(other)
        status()
        dialog.setContentView(main)
        dialog.setCancelable(false)
        dialog.setOnKeyListener { _,key,e ->
            if(key==KeyEvent.KEYCODE_BACK && e.action==KeyEvent.ACTION_UP) { exit(); true } else false
        }
        dialog.show()
        val target=doc.parts.indexOfFirst { doc.focus?.contains(it.start)==true }
        if (target>=0) scroller.post { scroller.scrollTo(0,lines.getChildAt(target).top) }
        return dialog
    }
}
