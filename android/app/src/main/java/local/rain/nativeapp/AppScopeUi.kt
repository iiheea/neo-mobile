package local.rain.nativeapp

import local.rain.nativeapp.Catalog.Phase

// A previous preview could restrict the VPN to a list of apps. A normal
// installation has no such file and never needs a per-app settings screen.
internal fun RainActivity.appScopePage() {
    if(!AppScopes.hasSaved(this))return
    localTasks.run({
        val old=AppScopes.read(this)
        old to old.invalid(::appIdentity).map{it.id}.toSet()
    }) {result->
        if(page==3 && foreground && AppScopes.hasSaved(this))
            showAppScope(result.getOrNull()?.first,result.getOrNull()?.second.orEmpty())
    }
}

internal fun RainActivity.showAppScope(old:AppScope?,missing:Set<String>) {
    if(old?.limited==false)return
    val box=row(true)
    when(old?.mode) {
        AppMode.ONLY -> box.put(note("仅以下应用使用 Rain",sky,16))
        AppMode.EXCEPT -> box.put(note("以下应用不使用 Rain",sky,16))
        else -> box.put(note("无法读取已选应用",amber))
    }
    if(Tunnel.phase==Phase.OFF){
        box.put(choice("恢复默认",amber){
            confirmAction("恢复默认","下次连接时，所有应用都将使用 Rain，Rain 自身除外。","确认恢复",true,back={appScopePage()}){
                if(Tunnel.phase!=Phase.OFF){notice("请先断开连接");return@confirmAction}
                val owner=dialog
                localTasks.run({AppScopes.reset(this,old)},always=true){result->
                    journal.basic("rules",if(result.isSuccess)"已恢复默认" else "恢复默认失败",problem=result.isFailure)
                    if(result.isSuccess) {
                        if(dialog===owner)dialog?.dismiss()
                        scopeSaved()
                        refresh()
                    } else if(dialog===owner && foreground) {
                        notice("恢复失败，请重试")
                        appScopePage()
                    }
                }
            }
        },top=8)
    }else box.put(note("断开连接后可恢复默认",amber))
    if(old==null)box.put(choice("重试"){appScopePage()},top=8)
    old?.entries?.forEach{
        val lost=it.id in missing
        box.put(note(it.id+if(lost)" · 已失效" else "",if(lost)amber else muted,13))
    }
    sheet("已选应用",box)
}
