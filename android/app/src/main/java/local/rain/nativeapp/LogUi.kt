package local.rain.nativeapp

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.SystemClock
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

internal fun RainActivity.notice(s:String)=Toast.makeText(this,s,Toast.LENGTH_SHORT).show()
internal fun RainActivity.note(s:String,color:Int=muted,sp:Int=14)=txt(s,sp,color).apply{
    isSingleLine=false;ellipsize=null;setLineSpacing(d(2).toFloat(),1f);pad(4,6)
}
internal fun RainActivity.choice(label:String,color:Int=sky,click:()->Unit)=note(label,color,15).apply{
    gravity=Gravity.CENTER;minimumHeight=d(48);pad(9,10);background=pill(17,0x423b6082);action(label,click)
}
internal fun RainActivity.tools(parent:LinearLayout,vararg items:Pair<String,()->Unit>) {
    val width=minOf(560,resources.configuration.screenWidthDp-18)-34
    val maxWidth=d(width-(items.size-1)*7)/items.size
    val buttons=items.map{choice(it.first,sky,it.second)}
    val wrap=buttons.any{it.paint.measureText(it.text.toString())+it.paddingLeft+it.paddingRight>maxWidth}
    if(!wrap){
        val line=row()
        buttons.forEachIndexed{i,v->line.put(v,0,WRAP,1f,left=if(i==0)0 else 7)}
        parent.put(line,top=8)
    } else {
        // Keep the primary action prominent without splitting a button into
        // several one-character lines at the largest font setting.
        val cols=if(buttons.size==3 && buttons.drop(1).all{
            it.paint.measureText(it.text.toString())+it.paddingLeft+it.paddingRight<=d(width-7)/2
        })2 else 1
        if(cols==2) {
            parent.put(buttons.first(),top=8)
            val line=row()
            line.put(buttons[1],0,WRAP,1f)
            line.put(buttons[2],0,WRAP,1f,left=7)
            parent.put(line,top=7)
        }else buttons.forEach{parent.put(it,top=7)}
    }
}
internal fun RainActivity.lineInput(value:String,hintText:String,limit:Int=253,numeric:Boolean=false)=EditText(this).apply{
    setSingleLine();textSize=15f;hint=hintText;setHintTextColor(muted);setTextColor(Color.WHITE)
    inputType=if(numeric) InputType.TYPE_CLASS_NUMBER else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
    imeOptions=EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_ACTION_DONE
    background=pill(16,0x347faeda);minimumHeight=d(48);pad(12,8)
    importantForAutofill=View.IMPORTANT_FOR_AUTOFILL_NO;isSaveEnabled=false
    filters=arrayOf(InputFilter.LengthFilter(limit));setText(value)
}
internal fun RainActivity.confirmAction(title:String,reason:String,yes:String,destructive:Boolean=false,back:(()->Unit)?=null,apply:()->Unit) {
    val body=row(true)
    body.put(note(reason))
    body.put(primary(yes,destructive){dialog?.dismiss();apply()},MATCH,d(52),top=12)
    body.put(choice("取消"){dialog?.dismiss();back?.invoke()},top=7)
    sheet(title,body)
}
internal fun RainActivity.captureLabel():String {
    val c=journal.config
    return when {
        !journal.recording->"站点记录已关"
        c.capture==Capture.BRIEF->"逐条记录中 · 剩 ${((c.until-SystemClock.elapsedRealtime()+59999)/60000).coerceAtLeast(1)} 分钟"
        c.capture==Capture.SESSION->"记录到本次断开"
        else->"持续记录站点"
    }
}
internal fun RainActivity.logEntry(item:LogItem,q:LogFilter,cursor:LogCursor) {
    val r=item.record
    val box=row(true)
    if(r.site.isNotEmpty())box.put(note(r.site,Color.WHITE,17).apply{minimumHeight=d(48);setTextIsSelectable(true)})
    box.put(note(r.title,if(r.problem)amber else if(r.detail)sky else Color.WHITE,if(r.site.isEmpty())17 else 15))
    val detail=buildList {
        add("${r.displayTime()} · ${r.zone}")
        if(r.open)add("未收到结束记录")
        if(r.protocol.isNotEmpty()){
            add(listOfNotNull(r.protocol.uppercase(),if(r.family>0)(if(r.kind=="flow")"应用侧 IPv${r.family}" else "IPv${r.family}") else null,"端口 ${r.port}").joinToString(" · "))
            if(r.kind=="dns")add("域名查询可能来自预取，不代表已经访问")
        }
        if(r.path.isNotEmpty())add(listOfNotNull(pathLabel(r.path),if(r.reason.isNotEmpty())routeReason(r.reason) else null).joinToString(" · "))
        if(r.mode in routes.indices)add("${routes[r.mode]}模式 · "+if(r.rule==0L)"内置规则" else "规则 ${r.rule}")
        if(r.node!=0 && r.mode!=2 && r.path!="direct" && r.kind!="dns")add("节点编号 ${r.node}")
        if(r.code!=0)add("原始代码 ${r.code}")
        if(r.kind=="flow"){
            add("上行 ${r.up} B · 下行 ${r.down} B")
            if(r.reason=="tundns")add("此请求已在手机内停止，未发往局域网或节点，不计入线路故障。")
            if(r.reason in listOf("retry4","retry6"))add("先前的 UDP 连接未见回包。这是应用新建的连接，Rain 没有重发原数据。")
            if(r.path=="node" && r.protocol=="udp")add(if(r.up>0 && r.down>0)"此流有双向数据" else "没有观察到双向数据")
        }
        if(r.first>0)add("首批数据 ${r.first} ms")
        if(r.duration>0)add((if(r.times>1)"最长耗时" else "耗时")+" ${r.duration} ms")
        if(r.times>1)add("合并 ${r.times} 次，耗时取最大值")
        if(r.data.isNotBlank())add(r.data)
    }
    box.put(note(detail.joinToString("\n")))
    val ids=note(buildList{
        add("序号 ${item.seq} · 网络版本 ${r.revision}")
        if(r.op.isNotEmpty())add("操作 ${r.op}")
        if(r.session.isNotEmpty())add("会话 ${r.session}")
        if(r.flow>0)add("连接 ${r.flow}")
    }.joinToString("\n"),muted,12).apply{minimumHeight=d(48);visibility=View.GONE;setTextIsSelectable(true)}
    val more=note("查看技术信息",sky,14).apply{minimumHeight=d(48)}
    more.action {
        val show=ids.visibility==View.GONE
        ids.visibility=if(show)View.VISIBLE else View.GONE
        more.text=if(show)"收起技术信息" else "查看技术信息"
    }
    box.put(more);box.put(ids)
    if(r.detail && siteName(r.site)!=null)box.put(choice("预览此站点的分流"){rulesPage(r.site)},top=8)
    if(r.session.isNotEmpty())box.put(choice("查看同次会话"){history(LogFilter(session=r.session))},top=8)
    box.put(choice("返回日志"){history(q,cursor)},top=8)
    sheet("事件详情",box)
    returnToLog(q,cursor)
}
internal fun RainActivity.askCapture(mode:Capture,q:LogFilter) {
    val label=when(mode){Capture.BRIEF->"记录 15 分钟";Capture.SESSION->"记录到本次断开";else->"持续记录"}
    confirmAction("记录站点详情","将保留可见的域名或 IP、连接方向、时长、流量和错误。不会读取网页内容、路径或登录凭证。只保存在本机，可随时关闭和清空。",label,back={history(q)}){
        if(mode==Capture.SESSION && Tunnel.phase!=Catalog.Phase.CONNECTED){notice("连接已结束");history(q)}
        else {journal.capture(mode);history(q)}
    }
}
internal fun RainActivity.logSettings(q:LogFilter,cursor:LogCursor) {
    val box=row(true)
    val old=journal.config
    val basic=rainSwitch().apply{isChecked=old.basic;contentDescription="基础日志"}
    val toggle=row();toggle.put(note("记录连接和切换等事件"),0,WRAP,1f);toggle.put(basic,WRAP,d(48));box.put(toggle)
    fun days(label:String,n:Int):EditText {
        val line=row()
        val input=lineInput(n.toString(),"天数",3,true).apply{gravity=Gravity.CENTER;contentDescription=label}
        line.put(note(label),0,WRAP,1f);line.put(input,d(84));line.put(note("天"),WRAP,left=6)
        box.put(line,top=7)
        return input
    }
    val main=days("基础日志",old.days)
    val sites=days("站点详情",old.siteDays)
    box.put(note("可保留 1 到 30 天，空间用满后自动删除最早的记录。",muted,13))
    var mib=old.mib
    val bar=row(stackLabels)
    val buttons=mutableListOf<TextView>()
    fun chooseSize(n:Int) {
        mib=n
        buttons.forEachIndexed{i,b->
            b.isSelected=n==listOf(16,64,128)[i]
            b.background=pill(14,if(b.isSelected)0x924293b9.toInt() else 0x44354e67)
            b.text=listOf(16,64,128)[i].toString()+" MiB"+if(b.isSelected)" ✓" else ""
        }
    }
    for(n in listOf(16,64,128)){
        val v=choice("$n MiB"){chooseSize(n)}
        buttons+=v;if(stackLabels)bar.put(v,top=6) else bar.put(v,0,WRAP,1f,left=if(n==16)0 else 7)
    }
    chooseSize(mib);box.put(bar)
    val space=note("读取占用…",muted,13);box.put(space)
    val error=note("",amber).apply{visibility=View.GONE};box.put(error)
    box.put(primary("保存设置"){
        val d=LogConfig.parseDays(main.text.toString());val s=LogConfig.parseDays(sites.text.toString())
        if(d==null || s==null){error.visibility=View.VISIBLE;error.text="请输入 1 到 30 的整数";return@primary}
        val save={
            journal.configure(journal.config.copy(basic=basic.isChecked,days=d,siteDays=s,mib=mib))
            history(q)
        }
        if(d<old.days || s<old.siteDays || mib<old.mib)confirmAction("缩短保留范围","基础日志保留 $d 天，站点详情保留 $s 天，上限 $mib MiB。超出范围的记录将清除，正在进行的导出会停止。","保存并清理",true,{logSettings(q,cursor)},save)
        else save()
    },MATCH,d(52),top=10)
    box.put(choice("清空日志",danger){
        confirmAction("清空日志","将删除应用内的日志并取消导出。已另存的文件需单独处理，订阅和设置会保留。","确认清空",true,{logSettings(q,cursor)}){
            journal.clear{ok->if(!isDestroyed){notice(if(ok)"已清空" else "清空失败，请检查存储");history()}}
        }
    },top=8)
    sheet("日志管理",box)
    returnToLog(q,cursor)
    val owner=dialog
    journal.page(LogFilter(),Long.MAX_VALUE){p->if(dialog===owner && p!=null) {
        val size=String.format(Locale.ROOT,"%.2f MiB",p.bytes/1048576.0)
        space.text=buildList {
            add("${p.count} 条日志 · $size")
            if(p.expired>0)add("已到期 ${p.expired} 条")
            if(p.oldest>0)add("最早可查 "+java.text.SimpleDateFormat("MM-dd HH:mm",Locale.ROOT).format(java.util.Date(p.oldest)))
        }.joinToString("\n")
    }}
}
internal const val EXPORT_REQUEST=63
@Suppress("DEPRECATION")
internal fun RainActivity.exportOptions(q:LogFilter,cursor:LogCursor) {
    val box=row(true)
    if(journal.isExporting){
        box.put(note("正在分批导出，完成后会提示。"))
        box.put(choice("停止导出",danger){journal.cancelExport();history(q)})
        sheet("导出日志",box)
        returnToLog(q,cursor)
        return
    }
    box.put(note("导出范围",muted,13))
    box.put(note(q.scope(),Color.WHITE,16))
    val original=rainSwitch().apply{contentDescription="保留域名与 IP"}
    val row=row()
    row.put(note("保留域名与 IP，仅供自用"),0,WRAP,1f)
    row.put(original,WRAP,d(48));box.put(row)
    fun export(json:Boolean){
        val ext=if(json)"jsonl" else "csv"
        val stamp=LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
        exportPlan=ExportPlan(q,original.isChecked,json,journal.generation)
        val action=Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType(if(json)"application/x-ndjson" else "text/csv").putExtra(Intent.EXTRA_TITLE,"Rain-$stamp.$ext")
        runCatching {startActivityForResult(action,EXPORT_REQUEST)}.onFailure {exportPlan=null;notice("无法打开文件选择器")}
    }
    tools(box,"CSV 表格" to {export(false)},"JSONL" to {export(true)})
    sheet("导出日志",box)
    returnToLog(q,cursor)
}
internal fun RainActivity.exportResult(resultCode:Int,intent:Intent?) {
    val plan=exportPlan;exportPlan=null
    val uri=intent?.data
    if(resultCode!=Activity.RESULT_OK || uri?.scheme!="content"){notice("已取消导出");return}
    if(plan==null || journal.isExporting){
        discardNewDocument(uri,"请重新选择导出范围");return
    }
    val owner=dialog
    notice("正在导出日志")
    journal.export(uri,plan){message->if(!isDestroyed){
        notice(message)
        if(foreground && owner===dialog && owner?.isShowing==true)history(plan.filter)
    }}
}
