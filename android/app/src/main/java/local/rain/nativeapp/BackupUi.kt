package local.rain.nativeapp

import android.graphics.Color
import android.view.Gravity

internal fun RainActivity.backupPage(){
    val box=row(true)
    val active=catalog.current
    val b=backups
    val label=when{
        mode==2->"当前为直连模式"
        active==null->"请先添加订阅"
        Tunnel.session?.restoreNode!=null -> "本次备用 · ${active.name}"
        Tunnel.phase==Catalog.Phase.CONNECTED -> "正在使用 · ${active.name}"
        else->"已选择 · ${active.name}"
    }
    box.put(note(label,Color.WHITE,17))
    fun detail()=when{
        b.running -> b.status
        mode==2 -> "直连时不用节点，切回规则或全局后可检查"
        Tunnel.networkMessage!=null -> Tunnel.networkMessage.orEmpty()
        b.status.isNotEmpty() -> b.status
        Tunnel.flags and 8!=0 -> "多个网站连接失败，建议检查当前节点"
        active==null || active.measuredAt==0L -> "尚无测速结果"
        active.differentNetwork -> active.probeLabel()+" · "+active.ageLabel
        active.lastCode<0 -> "上次网页检测 · ${active.failure} · ${active.ageLabel}"
        else -> "上次测速 ${active.ms} ms · ${active.ageLabel}"
    }
    val summary=note(detail(),if(Tunnel.flags and 8!=0)amber else sky)
    box.put(summary)
    val hint=if(Tunnel.phase==Catalog.Phase.CONNECTED && mode!=2)note(checks.explanation(),muted,13) else null
    var expanded=false
    var detailControl:android.widget.TextView?=null
    fun updateHint() {
        if(hint==null)return
        hint.text=checks.explanation()
        val hasDetail=hint.text.isNotBlank()
        detailControl?.visibility=if(hasDetail)android.view.View.VISIBLE else android.view.View.GONE
        hint.visibility=if(hasDetail && (expanded || Tunnel.flags and 16!=0))android.view.View.VISIBLE else android.view.View.GONE
    }
    if(hint!=null){box.put(hint);updateHint()}
    val ready=b.ready
    val session=Tunnel.session
    val busy=b.running
    val refs=b.choices
    if(!b.running) {
        refs.forEachIndexed{i,ref->
            val line=row()
            val n=b.resolve(ref)
            line.put(note("${i+1}  ${n?.name?:"已失效"}"+if(n?.id==active?.id)" · 当前" else "",Color.WHITE),0,WRAP,1f)
            line.put(choice("移除",amber){b.save(refs-ref);backupPage()}.apply{contentDescription="移除第 ${i+1} 条备用"},WRAP,left=8)
            box.put(line,top=5)
        }
        if(active==null){
            box.put(choice("管理订阅"){dialog?.dismiss();go(2)},top=8)
        } else if(refs.size<2)box.put(choice("指定备用节点"){backupPicker()},top=8)
        if(refs.size==2)box.put(choice("交换顺序"){b.save(refs.reversed());backupPage()},top=7)
        if(b.ready) {
            val canTry=refs.any{it.node!=active?.id && b.resolve(it)!=null}
            if(canTry) box.put(primary("检查并尝试备用"){
                val names=refs.filter{it.node!=active?.id}.mapNotNull{b.resolve(it)?.name}
                confirmAction("尝试备用节点","先检查当前节点，必要时依次尝试 ${names.joinToString("、")}。新连接可能换地区，登录或支付时请稍后再试。断开后恢复原选择。","开始检查",back={backupPage()}){
                    if(refs==b.choices && catalog.current===active)b.begin(true) else notice("选择已变化，请重新确认")
                    backupPage()
                }
            },MATCH,d(52),top=8)
            box.put(choice(if(canTry)"只检查当前节点" else "检查当前节点"){b.begin(false);backupPage()},top=7)
        }
        if(hint==null)box.put(choice("测速设置"){probeSettings()},top=7)
        else {
            val line=row()
            val info=choice("连接详情"){}
            info.action{
                expanded=!expanded
                info.text=if(expanded)"收起详情" else "连接详情"
                updateHint()
            }
            detailControl=info;updateHint()
            line.put(info,0,WRAP,1f)
            line.put(choice("测速设置"){probeSettings()},0,WRAP,1f,left=8)
            box.put(line,top=7)
        }
    } else {
        box.put(choice("停止检查",danger){b.cancel()},top=12)
    }
    sheet("备用节点",box)
    val owner=dialog
    b.redraw={if(dialog===owner && owner?.isShowing==true && foreground)backupPage()}
    // Refresh text in place while the sheet is open. Only changes to the
    // active node or available actions justify rebuilding the controls.
    b.refreshStatus={
        if(dialog===owner && owner?.isShowing==true && foreground) {
            if(session!==Tunnel.session || busy!=b.running || ready!=b.ready || active!==catalog.current)backupPage()
            else {
                val text=detail()
                if(summary.text.toString()!=text)summary.text=text
                summary.setTextColor(if(Tunnel.flags and 8!=0)amber else sky)
                updateHint()
            }
        }
    }
}

private fun RainActivity.backupPicker(filter:String="",offset:Int=0) {
    val box=row(true)
    val old=backups.choices
    val all=catalog.filtered(filter,filter=0).filter{n->n.id!=catalog.current?.id && old.none{it.node==n.id}}
    val line=row()
    val search=lineInput(filter,"搜索节点或地区",80)
    line.put(search,0,WRAP,1f)
    line.put(choice("查找"){backupPicker(search.text.toString().trim())},WRAP,left=6)
    box.put(line)
    if(all.isEmpty())box.put(note("没有可添加的其他已启用节点。"))
    all.drop(offset).take(20).forEach{n->
        box.put(choice("${n.name}\n${n.source.name} · ${n.protocol}"){
            confirmAction("指定备用","${n.name}\n${n.source.name} · ${n.protocol}\n只记录选择顺序。订阅、地区标记或实际节点配置变化后需重新指定。","确认指定",back={backupPicker(filter,offset)}){
                if(n.id==catalog.current?.id || old!=backups.choices){notice("当前选择已改变");backupPage()}
                else backups.add(n){backupPage()}
            }
        }.apply{gravity=Gravity.START or Gravity.CENTER_VERTICAL},top=6)
    }
    if(offset+20<all.size)box.put(choice("下一页"){backupPicker(filter,offset+20)},top=8)
    if(offset>0)box.put(choice("上一页"){backupPicker(filter,(offset-20).coerceAtLeast(0))},top=8)
    box.put(choice("返回备用节点"){backupPage()},top=8)
    sheet("指定备用节点",box)
    parentSheet{backupPage()}
}

private fun RainActivity.probeSettings(){
    val box=row(true)
    box.put(note("同时测速的节点数",sky,16))
    val opts=listOf(1,2,4).map{n->
        ("$n 个"+if(n==probes.parallel)" ✓" else "") to {probes.changeParallel(n);probeSettings()}
    }
    tools(box,*opts.toTypedArray())
    box.put(choice("返回备用节点"){backupPage()},top=7)
    sheet("测速设置",box)
    parentSheet{backupPage()}
}
