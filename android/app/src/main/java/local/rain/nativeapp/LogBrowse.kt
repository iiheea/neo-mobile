package local.rain.nativeapp

import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

// Save only a page boundary and a pixel position. No View, Activity or log
// body is kept when opening detail or switching pages.
internal class LogCursor(
    val before:Long=Long.MAX_VALUE,val y:Int=0,val newer:LogCursor?=null
)

internal fun RainActivity.returnToLog(q:LogFilter,cursor:LogCursor) {
    parentSheet{history(q,cursor)}
}

private fun RainActivity.logFilter(q:LogFilter,cursor:LogCursor) {
    val body=row(true)
    var kind=q.kind
    var minutes=q.windowMinutes
    val window=listOf(0 to "不限",15 to "15 分钟",60 to "1 小时",1440 to "24 小时")
    fun choices(title:String,items:List<Pair<String,String>>,value:String,changed:(String)->Unit){
        body.put(note(title,Color.WHITE,16),top=7)
        val views=mutableMapOf<String,TextView>()
        fun mark(key:String) {
            views.forEach{(id,v)->
                v.isSelected=id==key
                v.background=pill(15,if(id==key)0xa53e81b4.toInt() else 0x45395170)
                v.setTextColor(if(id==key)Color.WHITE else muted)
            }
        }
        val cols=if(stackLabels)2 else 3
        for(group in items.chunked(cols)){
            val line=row()
            group.forEachIndexed{i,(id,label)->
                val button=choice(label){changed(id);mark(id)}
                views[id]=button
                line.put(button,0,WRAP,1f,left=if(i==0)0 else 7)
            }
            body.put(line,top=6)
        }
        mark(value)
    }
    choices("查看最近",window.map{it.first.toString() to it.second},minutes.toString()){minutes=it.toInt()}
    choices("事件类型",listOf("" to "全部") + logKinds.map{it.key to if(it.key=="flow")"站点连接" else it.value},kind){kind=it}
    if(q.session.isNotBlank())body.put(choice("取消会话限制"){history(q.copy(session=""))},top=8)
    body.put(primary("应用筛选"){
        history(q.copy(kind=kind,windowMinutes=minutes,since=0).refresh())
    },MATCH,maxOf(d(52),d(16)+note("",16).lineHeight),top=12)
    body.put(choice("重置全部条件"){history()},top=7)
    sheet("筛选日志",body)
    returnToLog(q,cursor)
}

private fun RainActivity.recordingOptions(q:LogFilter,cursor:LogCursor) {
    val body=row(true)
    body.put(note(captureLabel(),if(journal.recording)mint else muted,16))
    if(journal.recording)body.put(choice("停止记录站点",amber){
        journal.capture(Capture.OFF);history(q,cursor)
    },top=6)
    body.put(note("可记录域名或 IP、连接方向、耗时、流量和错误。开启后才会记录新的站点活动。",muted,14))
    body.put(choice("记录 15 分钟"){askCapture(Capture.BRIEF,q)},top=7)
    if(Tunnel.phase==Catalog.Phase.CONNECTED)
        body.put(choice("本次连接"){askCapture(Capture.SESSION,q)},top=7)
    body.put(choice("持续记录"){askCapture(Capture.ALWAYS,q)},top=7)
    body.put(note("限时记录会保留每次连接。其余模式可合并相邻的同站连接，错误单独保存。",muted,13))
    sheet("站点记录",body)
    returnToLog(q,cursor)
}

internal fun RainActivity.history(q:LogFilter=LogFilter(),cursor:LogCursor=LogCursor()) {
    val body=row(true)
    val scroll=ScrollView(this).apply{isVerticalScrollBarEnabled=true;addView(body,MATCH,WRAP)}
    val entry=lineInput(q.text,if(stackLabels)"搜索" else "搜索站点、IP 或事件")
    entry.contentDescription="搜索站点、IP 或事件"
    fun query()=q.copy(text=entry.text.toString().trim())
    fun search(){history(query().refresh())}
    entry.setOnEditorActionListener{_,id,_-> if(id==EditorInfo.IME_ACTION_DONE){search();true}else false}
    val top=row()
    top.put(entry,0,WRAP,1f)
    top.put(icon(R.drawable.ic_magnifyingglass,sky).apply{pad(12,12);action("查找"){search()}},d(48),d(48),left=5)
    top.put(icon(R.drawable.ic_arrowclockwise,muted).apply{pad(12,12);action("刷新"){search()}},d(48),d(48),left=4)
    var high=cursor.before
    fun position()=LogCursor(high,scroll.scrollY,cursor.newer)
    val filters=row()
    fun filter(label:String,description:String,selected:Boolean,run:()->Unit) {
        val v=txt(label,14,if(selected)Color.WHITE else muted,selected).apply {
            minimumHeight=d(48);pad(0,4)
            gravity=Gravity.CENTER
            background=pill(16,if(selected)0x9a3775a1.toInt() else 0x333e6080)
            isSelected=selected
            action(description,run)
        }
        filters.put(v,0,WRAP,1f,left=if(filters.childCount==0)0 else 6)
    }
    filter("全部","全部日志",q==LogFilter()){history()}
    filter("问题",if(q.issues)"取消仅看问题" else "仅看问题",q.issues){
        history(query().copy(issues=!q.issues).refresh())
    }
    filter("站点",if(q.kind=="flow")"取消仅看站点" else "仅看站点",q.kind=="flow"){
        history(query().copy(kind=if(q.kind=="flow")"" else "flow").refresh())
    }
    filter("筛选","筛选日志",q.since>0 || q.session.isNotEmpty() || q.kind !in listOf("","flow")){
        logFilter(query(),position())
    }
    val dock=row()
    val recording=txt(captureLabel(),13,if(journal.recording)mint else muted).wrapLines().apply{
        minimumHeight=d(48);pad(2,5)
    }
    val capture=row().apply {
        action("站点记录，"+captureLabel()){recordingOptions(q,position())}
    }
    capture.put(recording,0,WRAP,1f)
    capture.put(icon(R.drawable.ic_caretright,muted),d(14),d(14),left=3)
    val manage=choice("管理"){logSettings(q,position())}
    val export=choice("导出"){exportOptions(q,position())}
    val large=resources.configuration.fontScale>=1.55f
    val footer=row(true)
    if(large){
        footer.put(capture)
        dock.put(manage,0,WRAP,1f)
        dock.put(export,0,WRAP,1f,left=8)
    } else {
        dock.put(capture,0,WRAP,1f)
        dock.put(manage,WRAP,WRAP,left=8)
        dock.put(export,WRAP,WRAP,left=8)
    }
    footer.put(dock)
    val box=LogViewport(this,top,filters,scroll,body,footer)
    if(q.since>0 || q.session.isNotEmpty() || q.group.isNotEmpty() || q.kind !in listOf("","flow"))
        body.put(note(q.scope(),sky,13))
    if(cursor.newer!=null)
        tools(body,"上一页" to {history(q,cursor.newer)},"回到最新" to {history(q.refresh())})
    val pending=note("正在读取…",muted,13)
    body.put(pending,top=5)
    sheet("日志",box)
    val owner=dialog
    if(cursor.newer!=null)returnToLog(q,cursor.newer)
    val tick=object:Runnable {
        override fun run(){
            if(dialog!==owner || owner?.isShowing!=true || isDestroyed)return
            val label=captureLabel()
            recording.text=label
            capture.contentDescription="站点记录，$label"
            recording.setTextColor(if(journal.recording)mint else muted)
            if(journal.recording && journal.config.capture==Capture.BRIEF)recording.postDelayed(this,15_000)
        }
    }
    recording.addOnAttachStateChangeListener(object:View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v:View){}
        override fun onViewDetachedFromWindow(v:View){v.removeCallbacks(tick)}
    })
    if(journal.recording && journal.config.capture==Capture.BRIEF)recording.postDelayed(tick,15_000)
    journal.page(q,cursor.before){page->
        if(isDestroyed || dialog!==owner || owner?.isShowing!=true)return@page
        if(page==null){pending.text="读取失败，请检查可用空间";pending.setTextColor(amber);return@page}
        if(cursor.before==Long.MAX_VALUE)high=page.high+1L
        val info=buildList {
            if(page.rows.isEmpty())add(when {
                q.kind=="flow" && !journal.recording -> "暂时没有匹配的站点。点“站点记录”后，可开始记录新的访问。"
                q==LogFilter() && !journal.config.basic && !journal.recording -> "尚无日志。可在管理中开启基础日志。"
                q==LogFilter() -> "暂无日志"
                else -> "当前条件没有记录。点“全部”可清除筛选。"
            })
            if(journal.storageError)add("空间不足或写入失败")
            if(page.loss>0)add("有 ${page.loss} 条事件未写入")
            if(page.uncertain)add("上次会话异常结束或写入中断，可能有缺失")
            if(page.evicted>0)add("空间限制已淘汰 ${page.evicted} 条")
            if(page.active>0)add("${page.active} 条待处理")
        }
        pending.text=info.joinToString("\n")
        pending.visibility=if(info.isEmpty())View.GONE else View.VISIBLE
        if(page.uncertain || page.loss>0 || journal.storageError)pending.setTextColor(amber)
        page.rows.forEach{item->
            val r=item.record
            val line=row(true).apply{pad(11,10);minimumHeight=d(56)}
            val title=if(r.site.isNotEmpty())r.site else r.title
            val count=if(r.times>1)" ×${r.times}" else ""
            val head=row(stackLabels)
            val kind=if(r.kind=="flow")"站点连接" else logKinds[r.kind]?:"事件"
            val label=(if(r.problem)"问题 · " else "")+kind
            val category=txt(label,12,if(r.problem)amber else sky,true).wrapLines()
            val stamp=txt(r.displayTime().substringBeforeLast('.'),12,muted).wrapLines()
            if(stackLabels){head.put(category);head.put(stamp,top=3)}
            else {head.put(category,0,WRAP,1f);head.put(stamp,WRAP,left=7)}
            line.put(head)
            line.put(txt(title+count,15,Color.WHITE,true).wrapLines(),top=5)
            val details=buildList {
                if(r.site.isNotEmpty())add(r.title)
                if(r.open && r.detail)add("未收到结束记录")
                if(r.path.isNotEmpty() && r.path!="dns")add(pathLabel(r.path))
                if(r.duration>0)add("${r.duration} ms")
            }.joinToString(if(large)"\n" else " · ")
            if(details.isNotEmpty())line.put(txt(details,13,if(r.problem)amber else muted).wrapLines(),top=4)
            line.action{logEntry(item,q,position())}
            body.put(line)
            body.put(View(this).apply{setBackgroundColor(0x2fc9e2fa)},MATCH,1)
        }
        if(page.hasMore)body.put(choice("下一页"){history(q,LogCursor(page.rows.last().seq,newer=position()))},top=9)
        if(cursor.newer!=null)body.put(choice("上一页"){history(q,cursor.newer)},top=7)
        if(page.rows.any{it.record.detail})body.put(note("收到数据不代表页面或文件已完整加载。",muted,12),top=5)
        if(cursor.y>0)body.addOnLayoutChangeListener(object:View.OnLayoutChangeListener{
            override fun onLayoutChange(v:View,left:Int,top:Int,right:Int,bottom:Int,ol:Int,ot:Int,or:Int,ob:Int){
                body.removeOnLayoutChangeListener(this)
                scroll.post{if(dialog===owner)scroll.scrollTo(0,cursor.y)}
            }
        })
    }
}

// The input must stay attached when the IME appears. If pinning the
// filters and actions would squeeze out the entries, let those two rows
// scroll with the log. Never size the panel from the physical display.
internal class LogViewport(
    a:RainActivity,private val search:View,private val filters:View,
    private val scroll:ScrollView,private val entries:LinearLayout,private val actions:View
):LinearLayout(a) {
    private var pinned=true
    private val gap=a.d(6)
    private val minimumList=a.d(88)
    init {
        orientation=VERTICAL
        put(search)
        put(filters,top=6)
        put(scroll,MATCH,0,1f,top=6)
        put(actions,top=6)
    }
    private fun pin(enabled:Boolean) {
        if(pinned==enabled)return
        val old=if(pinned)this else entries
        old.removeView(filters)
        old.removeView(actions)
        if(enabled) {
            addView(filters,1,LayoutParams(MATCH,WRAP).apply {topMargin=gap})
            put(actions,top=6)
        } else {
            entries.addView(filters,0,LayoutParams(MATCH,WRAP))
            entries.addView(actions,1,LayoutParams(MATCH,WRAP).apply {topMargin=gap;bottomMargin=gap})
        }
        pinned=enabled
    }
    override fun onMeasure(w:Int,h:Int) {
        if(MeasureSpec.getMode(h)==MeasureSpec.AT_MOST) {
            val available=MeasureSpec.getSize(h)
            val free=MeasureSpec.makeMeasureSpec(0,MeasureSpec.UNSPECIFIED)
            search.measure(w,free)
            filters.measure(w,free)
            actions.measure(w,free)
            val rows=search.measuredHeight+filters.measuredHeight+actions.measuredHeight+3*gap
            pin(available>=rows+minimumList)
        }
        super.onMeasure(w,MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(h),MeasureSpec.EXACTLY))
    }
}
