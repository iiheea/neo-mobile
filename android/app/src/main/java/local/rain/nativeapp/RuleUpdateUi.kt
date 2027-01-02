package local.rain.nativeapp

import android.app.Activity
import android.content.Intent
import android.net.Uri
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal fun localTimeStamp(time:Long)=SimpleDateFormat("yyyy-MM-dd HH:mm",Locale.getDefault()).format(Date(time))

internal fun RainActivity.ruleUpdates(state:RuleState) {
    val box=row(true)
    val pack=state.current.pack
    box.put(note("已选择 · ${pack.name}",sky,17))
    val live=Tunnel.activeRules.pack
    if(Tunnel.phase==Catalog.Phase.CONNECTED && live!=pack)box.put(note("当前仍使用 ${live.name}，下次连接生效。",amber))
    if(state.changed>0)box.put(note("上次更改 · ${localTimeStamp(state.changed)}",muted,13))
    box.put(primary("查看自带扩展"){reviewRuleFile(state,null)},MATCH,d(52),top=8)
    box.put(choice("导入规则文件"){pickRules()},top=8)
    if(pack.v>0)box.put(choice("查看已选站点"){listRules(pack)},top=8)
    state.previous?.let{prev->
        if(prev.v>0L)box.put(choice("回退到 ${prev.name}"){confirmPack(state,prev,true)},top=8)
    }
    if(pack.v>0L)box.put(choice("恢复内置规则",amber){confirmPack(state,RulePack.builtin,true)},top=8)
    box.put(choice("返回网站规则"){rulesPage()},top=8)
    sheet("规则更新",box)
    parentSheet{rulesPage()}
}

private fun RainActivity.listRules(pack:RulePack) {
    val box=row(true)
    box.put(note("以下完整域名在规则模式走节点。"))
    box.put(note(pack.hosts.joinToString("\n"),sky))
    box.put(choice("返回规则更新"){currentRules{ruleUpdates(it)}})
    sheet("扩展 ${pack.v}",box)
}

@Suppress("DEPRECATION")
private fun RainActivity.pickRules() {
    val i=Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE)
    runCatching{startActivityForResult(i,RULE_REQUEST)}.onFailure{notice("无法打开文件选择器")}
}

internal fun RainActivity.rulePicked(result:Int,data:Intent?) {
    val uri=data?.data
    if(result!=Activity.RESULT_OK || uri?.scheme!="content"){notice("已取消导入");return}
    currentRules{reviewRuleFile(it,uri)}
}

private fun RainActivity.reviewRuleFile(state:RuleState,uri:Uri?) {
    localTasks.run({
        val stream=if(uri==null)assets.open("local.rainrules") else requireNotNull(contentResolver.openInputStream(uri))
        val pack=RulePack.decode(stream.use{it.limited(262800)}.toString(Charsets.UTF_8))
        check(compatibleNodePack(localTasks.eligible(pack.hosts)))
        pack
    }){result->
        val pack=result.getOrElse{
            journal.basic("rules","规则文件、签名或适配检查失败",problem=true)
            notice("未能验证规则文件或有固定规则冲突，原版已保留")
            return@run
        }
        if(pack==state.current.pack){notice("已在使用这份规则");return@run}
        confirmPack(state,pack,false)
    }
}
private fun RainActivity.confirmPack(state:RuleState,pack:RulePack,back:Boolean) {
    val current=state.current.pack
    if(pack.hosts.any{it in state.current.personal || it in Tunnel.temporary}) {
        val overlap=pack.hosts.filter{it in state.current.personal || it in Tunnel.temporary}
        val box=row(true)
        box.put(note("与站点例外重叠，请先核对。未替换原规则。\n"+overlap.joinToString("\n"),amber))
        box.put(choice("查看站点例外"){personalList(state)})
        sheet("规则冲突",box)
        return
    }
    if(!back && pack.v<=state.highest && !(pack.v==state.highest && pack.hash==state.digest)) {
        notice("版本过旧或同号内容不同，原版已保留")
        journal.basic("rules","已拒绝旧版或同号异包",problem=true)
        return
    }
    val add=pack.hosts-current.hosts.toSet()
    val drop=current.hosts-pack.hosts.toSet()
    val box=row(true)
    box.put(note("${current.name} → ${pack.name}",sky,16))
    box.put(note("新增 ${add.size} 个，移除 ${drop.size} 个。只对规则模式下的完整域名生效，其他站点不变。下一次连接启用。"))
    fun changes(label:String,hosts:List<String>) {
        if(hosts.isEmpty())return
        if(hosts.size<=8){box.put(note(label+"\n"+hosts.joinToString("\n")));return}
        val preview=hosts.take(3).joinToString("、")
        box.put(note("$label · $preview 等"))
        val names=note(hosts.joinToString("\n"),sky,14).apply{visibility=android.view.View.GONE}
        val more="查看全部 ${hosts.size} 个域名"
        lateinit var toggle:android.widget.TextView
        toggle=choice(more){
            val show=names.visibility!=android.view.View.VISIBLE
            names.visibility=if(show)android.view.View.VISIBLE else android.view.View.GONE
            toggle.text=if(show)"收起域名" else more
            toggle.contentDescription=toggle.text
        }
        box.put(toggle,top=6)
        box.put(names)
    }
    changes("改为走节点",add)
    changes("恢复内置判断",drop)
    box.put(primary("确认使用"){
        if(Tunnel.phase==Catalog.Phase.WAIT){notice("正在连接，请稍后重试");return@primary}
        localTasks.run({
            if(pack.hosts.isNotEmpty())check(compatibleNodePack(localTasks.eligible(pack.hosts)))
            val next=state.applyPack(pack,System.currentTimeMillis(),back)
            RuleFiles.open(this).save(state,next)
            next
        },always=true){result->
            if(result.isSuccess) {
                journal.basic("rules","已选择 ${pack.name}，下次连接生效")
                localTasks.invalidate()
                notice("已保存，下次连接生效")
                if(foreground && dialog?.isShowing==true)ruleUpdates(result.getOrThrow())
            } else {
                journal.basic("rules","规则写入失败，保留原设置",problem=true)
                notice("校验或保存失败，原设置已保留")
            }
        }
    },MATCH,d(52),top=10)
    box.put(choice("取消"){ruleUpdates(state)},top=8)
    sheet("确认整组更改",box)
}
