package local.rain.nativeapp

import org.json.JSONArray
import org.json.JSONObject

internal data class SavedFeed(val feed:Feed,val favorites:Set<Int>,val selected:Int?){
    fun pack()=JSONObject().put("priorFeed",feed.pack()).put("favorites",JSONArray(favorites.toList())).apply{
        if(selected!=null)put("selected",selected)
    }
    companion object{
        fun read(json:JSONObject):SavedFeed {
            val feed=Feed.unpack(json.getJSONArray("priorFeed"))
            val ids=feed.servers.map{it.id}.toSet()
            val stars=json.getJSONArray("favorites")
            val favorites=List(stars.length()){stars.getInt(it)}.toSet()
            val selected=if(json.has("selected"))json.getInt("selected")else null
            require(ids.isNotEmpty() && ids.size==feed.servers.size && favorites.all{it in ids} && (selected==null || selected in ids))
            return SavedFeed(feed,favorites,selected)
        }
    }
}
internal data class FeedDiff(val removed:Int,val newCount:Int,val skipped:Int,val changedSource:Boolean) {
    val changed get()=removed!=0 || changedSource
    val confirm get()=changed || skipped>0
    fun newRevision(old:Feed?)=old!=null && (changed || old.servers.size!=newCount)
    fun message(withOld:Boolean)=buildList {
        add("可用 $newCount 个节点")
        if(skipped>0)add("$skipped 项未能识别或验证，更新后不会导入。")
        if(removed>0)add("旧节点中 $removed 个已移除或配置有变化。")
        if(changedSource)add("订阅来源发生变化。")
        if(changed)add("这份订阅的指定备用需要重新确认。")
        if(withOld)add("保留上一版，之后可在编辑订阅中恢复。")
    }.joinToString("\n")
    companion object {
        fun check(old:Feed?,feed:Feed,retained:Set<Int>,dropped:Int):FeedDiff{
            require(feed.servers.isNotEmpty() && dropped>=0)
            val lost=old?.servers?.count{it.id !in retained}?:0
            return FeedDiff(lost,feed.servers.size,feed.ignored+dropped,old!=null && old.fingerprint!=feed.fingerprint)
        }
    }
}
internal fun RainActivity.restoreFeed(s:Source) {
    val saved=s.previous?:return
    if(inUse(s)){notice("请先断开正在使用的订阅");return}
    confirmAction("恢复上一版订阅","${s.name} · ${localTimeStamp(saved.feed.updated)}\n${saved.feed.servers.size} 个节点。将恢复原节点和收藏，并取消这份订阅的备用授权。","确认恢复",back={form(s)}){
        localTasks.run({
            saved.feed.outbounds()
            if(saved.feed.sealedLink.isNotBlank())LinkStore.open(saved.feed.sealedLink)
        },always=true){result->
            if(result.isFailure || storageIssue || inUse(s) || s.previous!==saved || catalog.sources.none{it===s}){
                notice("订阅正在使用、已变化或无法读取，保留当前版本")
            } else if(runCatching{catalog.restore(s,saved)}.isSuccess){
                probes.reset();backups.invalidate(s);save(true);refresh()
                journal.basic("feed","已恢复上一版订阅")
                notice("上一版已恢复")
            } else notice("与现有订阅冲突，保留当前版本")
        }
    }
}
