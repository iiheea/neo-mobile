package local.rain.nativeapp

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.view.inputmethod.EditorInfo
import android.view.Gravity
import java.util.concurrent.Executors
import java.util.concurrent.Future

internal const val RULE_REQUEST=65
internal class LocalTasks(private val a:RainActivity) {
    private val worker=Executors.newSingleThreadExecutor()
    private val checker=CoreWorker(a)
    private var job:Future<*>?=null
    var version=0L
        private set
    fun invalidate(){version++;a.checks.sync()}
    fun eligible(hosts:List<String>)=checker.eligibility(hosts)
    fun <T> run(action:()->T,always:Boolean=false,onBusy:()->Unit={a.notice("正在处理，请稍候")},callback:(Result<T>)->Unit){
        if(job!=null){onBusy();return}
        val owner=a.dialog?.takeIf{it.isShowing}
        job=worker.submit {
            val result=runCatching(action)
            a.handler.post {
                job=null
                if(!a.isDestroyed && !a.isFinishing && (always || a.dialog?.takeIf{it.isShowing}===owner))callback(result)
            }
        }
    }
    fun close(){job?.cancel(true);checker.stop();worker.shutdownNow()}
}

internal fun RainActivity.currentRules(load:(RuleState)->Unit) {
    localTasks.run({RuleFiles.open(this).read()}) {result->
        result.fold(load){
            val box=row(true)
            box.put(note("无法读取本机规则。已保留原文件，不会自动覆盖。",amber))
            box.put(choice("重试"){rulesPage()})
            sheet("网站规则",box)
        }
    }
}
internal fun RainActivity.rulesPage(value:String="")=currentRules {state->
    val box=row(true)
    val active=if(Tunnel.phase==Catalog.Phase.CONNECTED)Tunnel.activeRules else state.current
    if(mode!=0)box.put(note("当前为${routes[mode]}模式，网站规则未生效",amber))
    if(active.pack!=state.current.pack)box.put(note("下次连接使用 ${state.current.pack.name}",amber))
    val line=row()
    val edit=lineInput(value,"输入网址或域名",2048)
    val check={
        val host=websiteHost(edit.text.toString())
        if(host==null)notice("请检查网址，例如 www.example.org") else previewHost(state,host)
    }
    edit.setOnEditorActionListener{_,action,_->if(action==EditorInfo.IME_ACTION_DONE){check();true}else false}
    line.put(edit,0,WRAP,1f);line.put(choice("预览",sky,check),WRAP,left=6)
    box.put(line,top=10)
    val count=(state.current.personal+Tunnel.temporary).size
    if(count>0)box.put(choice("已设置的网站 · $count"){personalList(state)},top=8)
    tools(box,"常用出行网站" to {localServices(state)},"规则更新" to {ruleUpdates(state)})
    sheet("网站规则",box)
}

internal fun RainActivity.personalList(state:RuleState) {
    val box=row(true)
    val map=state.current.personal+Tunnel.temporary
    if(map.isEmpty())box.put(note("还没有单独设置的网站。"))
    for((host,path) in map.toSortedMap()){
        val scope=if(host in Tunnel.temporary)"本次连接" else "已记住"
        box.put(choice("$host\n${pathLabel(path)} · $scope"){previewHost(state,host)},top=6)
    }
    box.put(choice("返回网站规则"){rulesPage()},top=8)
    sheet("已设置的网站",box)
    parentSheet{rulesPage()}
}

private fun RainActivity.localServices(state:RuleState) {
    val box=row(true)
    val names=listOf("日本铁路" to "www.jreast.co.jp","日本列车延误" to "traininfo.jreast.co.jp","东京地铁" to "www.tokyometro.jp",
        "东京换乘" to "transfer.tokyometro.jp","香港港铁" to "www.mtr.com.hk","香港高铁" to "www.highspeed.mtr.com.hk",
        "德国铁路" to "www.bahn.de","新加坡樟宜机场" to "www.changiairport.com","美国邮政查询" to "tools.usps.com",
        "伦敦交通" to "tfl.gov.uk","奥地利铁路" to "www.oebb.at","日本邮政" to "www.post.japanpost.jp")
    for((label,h) in names)box.put(choice("$label · $h"){previewHost(state,h)},top=6)
    box.put(choice("返回网站规则"){rulesPage()},top=8)
    sheet("常用出行网站",box)
    parentSheet{rulesPage()}
}

private fun RainActivity.previewHost(state:RuleState,h:String) {
    localTasks.run({localTasks.eligible(listOf(h)).single()}) {result->
        val code=result.getOrElse{notice("无法核对规则，请重试");return@run}
        val box=row(true)
        val connected=Tunnel.phase==Catalog.Phase.CONNECTED
        val active=if(connected)Tunnel.activeRules else state.current
        val exception=Tunnel.temporary[h]?:active.personal[h]
        val fixed=code!=0 || h in active.pack.hosts || h in state.current.pack.hosts
        val why=when {
            code==1 -> "局域网 · 直连"
            code==2 -> "国内规则 · 直连"
            code==3 -> "保护规则 · 节点"
            code==4 -> "共享服务或规则冲突，保持原有判断"
            code!=0 -> "无法设置此域名"
            h in active.pack.hosts -> "扩展规则 · 节点"
            exception!=null -> pathLabel(exception)+if(h in Tunnel.temporary)" · 仅本次" else " · 已记住"
            else -> "Rain 会根据网站地址自动选择，无法判断时走节点"
        }
        box.put(note(h,sky,17))
        box.put(note("规则模式下，$why"))
        if(mode!=0)box.put(note("当前是${routes[mode]}模式，切回规则后生效。",amber))
        if(active.pack!=state.current.pack)box.put(note("下次连接的扩展版本已变更。更改前请重新连接。",amber))
        if(!fixed && active.pack==state.current.pack) {
            box.put(note("只更改上面这个域名的新连接。直连时，网站会看到你当前网络的 IP。",muted,13))
            fun use(path:String,temporary:Boolean) {
                val label=(if(temporary)"仅本次" else "记住")+" · "+pathLabel(path)
                confirmAction("确认站点例外","$h\n$label\n${if(temporary)"断开后恢复之前的选择。" else "保存在本机，以后仍会生效。"}","确认设置",back={previewHost(state,h)}){
                    savePersonal(state,h,path,temporary)
                }
            }
            if(connected && mode==0)tools(box,"本次直连" to {use("direct",true)},"本次走节点" to {use("node",true)})
            tools(box,"记住直连" to {use("direct",false)},"记住走节点" to {use("node",false)})
        }
        if(h in Tunnel.temporary)box.put(choice("撤销本次设置",danger){savePersonal(state,h,null,true)},top=8)
        if(h in state.current.personal)box.put(choice("移除已记住的例外",danger){savePersonal(state,h,null,false)},top=8)
        box.put(choice("返回网站规则"){rulesPage()},top=8)
        sheet("站点预览",box)
        parentSheet{rulesPage(h)}
    }
}

private fun RainActivity.savePersonal(state:RuleState,h:String,path:String?,temporary:Boolean) {
    val session=Tunnel.id
    if(Tunnel.phase==Catalog.Phase.WAIT || Tunnel.pending!=null || temporary && Tunnel.phase!=Catalog.Phase.CONNECTED){notice("连接正在变化，请重试");return}
    fun set(old:Map<String,String>)=if(path==null)old-h else old+(h to path)
    val saved=if(temporary)state.current.personal else set(state.current.personal)
    val temp=if(temporary)set(Tunnel.temporary) else Tunnel.temporary-h
    if((saved+temp).size>128){notice("最多设置 128 个站点");return}
    val next=state.copy(current=state.current.copy(personal=saved))
    fun complete(ok:Boolean) {
        journal.basic("rules",if(ok) "已更新站点例外" else "当前连接未确认站点设置",problem=!ok)
        if(isDestroyed || isFinishing)return
        if(ok)localTasks.invalidate()
        notice(if(ok)"已设置" else if(temporary)"未能应用，请重试" else "已保存，请重新连接后核对")
        if(foreground)rulesPage()
    }
    fun apply(){
        val send=Tunnel.applyPersonal
        if(session!=Tunnel.id || Tunnel.phase==Catalog.Phase.WAIT){complete(false);return}
        if(send==null){complete(!temporary && Tunnel.phase==Catalog.Phase.OFF);return}
        send(next.current,temp,::complete)
    }
    if(temporary){apply();return}
    localTasks.run({RuleFiles.open(this).save(state,next)},always=true) {
        if(it.isFailure)notice("保存失败，原设置已保留") else apply()
    }
}
