package local.rain.nativeapp

import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Future

internal val siteNames=listOf("Google","YouTube","GitHub","百度","X","Microsoft","Apple","维基百科","Steam","哔哩哔哩","腾讯","京东")
internal fun siteVerdict(code:Int)=when(code) {
    in 200..299 -> "可达"
    in 300..399 -> "跳转"
    429 -> "限流"
    401,403,451 -> "受限"
    in 400..599 -> "$code"
    -3 -> "超时"
    -4 -> "解析失败"
    -5 -> "证书错误"
    -9 -> "响应异常"
    -10 -> "认证失败"
    -11 -> "握手失败"
    -12 -> "未完成"
    -14 -> "代理认证"
    -15 -> "代理拒绝"
    -16 -> "代理网关异常"
    else -> "失败"
}

internal data class SiteReply(val key:String,val index:Int,val code:Int,val first:Int,val extra:Boolean,val path:String="",val elapsed:Long=0,val retried:Boolean=false) {
    companion object {
        fun parse(row:List<String>):SiteReply? {
            if(row.size !in listOf(6,8,9) || row[0]!="site") return null
            val retried=if(row.size==9)row[8].toBooleanStrictOrNull()?:return null else false
            return SiteReply(row[1],row[2].toIntOrNull()?:return null,row[3].toIntOrNull()?:return null,
                row[4].toIntOrNull()?:return null,row[5].toBooleanStrictOrNull()?:return null,row.getOrNull(6).orEmpty(),row.getOrNull(7)?.toLongOrNull()?:0,retried)
        }
    }
}

internal fun siteLines(details:Map<Int,SiteReply>,requested:Collection<Int> = details.keys):List<String> =
    requested.sorted().map{i->
        val r=details[i]
        // An interrupted batch has no proof of a path, error or elapsed time
        // for missing replies. Keep all requested names in the same summary.
        if(r==null || (r.code==-12 && r.path.isEmpty() && r.elapsed==0L))
            return@map "${siteNames[i]} · 未完成（无结果）"
        val extra=if(r.extra)" · 并行建连" else ""
        val retry=if(r.retried || r.code!=r.first)" → 复核 ${r.code}" else ""
        "${siteNames[i]} · ${pathLabel(r.path)} · ${r.first}$retry · ${r.elapsed} ms$extra"
    }

internal class SiteResults {
    val codes=IntArray(siteNames.size)
    private val first=IntArray(siteNames.size)
    private val extra=BooleanArray(siteNames.size)
    private val measuredAt=LongArray(siteNames.size)
    fun age(i:Int,now:Long=System.currentTimeMillis())=measurementAge(measuredAt[i],now)
    fun span(now:Long=System.currentTimeMillis()):String {
        val times=measuredAt.filter{it>0}
        if(times.isEmpty())return ""
        val earliest=measurementAge(times.min(),now)
        val latest=measurementAge(times.max(),now)
        return if(earliest==latest)earliest else "$earliest 至 $latest"
    }
    val pending=mutableSetOf<Int>()
    var key=""
        private set
    val done get()=codes.count {it!=0}
    val unfinished get()=codes.count {it==-12}
    fun verdict():String {
        val completed=done-unfinished
        return when {
            unfinished==0 -> "$ok/$completed 可达"
            completed==0 -> "未完成"
            else -> "部分未完成"
        }
    }
    val ok get()=codes.count {it in 200..299}
    val firstOk get()=first.count {it in 200..299}
    val parallel get()=extra.count {it}
    fun snapshot(previous:SiteResults?=null)=(previous?:SiteResults()).also {copy->
        for(i in codes.indices) if(codes[i]!=0) {
            copy.codes[i]=codes[i];copy.first[i]=first[i];copy.extra[i]=extra[i]
            copy.measuredAt[i]=measuredAt[i]
        }
    }
    fun reset() {stop();codes.fill(0);first.fill(0);extra.fill(false);measuredAt.fill(0)}
    fun stop() {pending.clear();key=""}
    fun begin(indices:List<Int>):String {
        check(pending.isEmpty() && indices.isNotEmpty())
        key=UUID.randomUUID().toString()
        indices.forEach {codes[it]=0;first[it]=0;extra[it]=false;measuredAt[it]=0;pending+=it}
        return key
    }
    fun record(token:String,index:Int,code:Int,initial:Int=code,usedBackup:Boolean=false,now:Long=System.currentTimeMillis()):Boolean {
        if(token!=key || !pending.remove(index)) return false
        codes[index]=if(code==0) -1 else code
        first[index]=initial;extra[index]=usedBackup;measuredAt[index]=now
        return true
    }
}

// Only completed measurements survive an Activity. No Activity, password,
// request token, worker or pending batch can be retained by this cache.
internal class CheckHistory(private val capacity:Int=16) {
    private val entries=LinkedHashMap<String,SiteResults>(capacity,0.75f,true)
    fun remember(path:String,state:SiteResults) {
        if(path.isEmpty() || state.done==0) return
        entries[path]=state.snapshot(entries[path])
        while(entries.size>capacity) entries.remove(entries.keys.first())
    }
    fun restore(path:String)=entries[path]?.snapshot()?:SiteResults()
}

class NetworkChecks(private val a:RainActivity) {
    private val history get()=a.measurements.sites
    private val worker=Executors.newSingleThreadExecutor()
    private val core=CoreWorker(a)
    private var job:Future<*>?=null
    private var state=SiteResults()
    private val details=sortedMapOf<Int,SiteReply>()
    private var since=0L
    private var wall=0L
    private var requested=emptyList<Int>()
    private val batchSize get()=requested.size
    private var batchGeneration=0L
    private var origin=LogScope()
    private fun record(token:String,status:String,open:Boolean=false,cancelled:Boolean=false) {
        if(batchGeneration!=a.journal.generation)return
        val lines=siteLines(details,requested)
        val failed=details.values.count{it.code !in 200..299 && it.code!=-12}
        val incomplete=details.values.count{it.code==-12}+batchSize-details.size
        val suffix=if(incomplete>0 && !open)" · $incomplete 未完成" else ""
        a.journal.basic("sites",status+suffix,token,sid=origin.id,mode=origin.mode,node=origin.node,
            revision=origin.revision,rule=origin.rule,
            data=lines.joinToString("\n"),duration=android.os.SystemClock.elapsedRealtime()-since,
            problem=failed>0 || (incomplete>0 && !open && !cancelled),open=open,at=wall,elapsed=since)
    }
    fun explanation()=when {
        Tunnel.phase!=Catalog.Phase.CONNECTED->""
        Tunnel.flags and 16!=0->"线路不支持 UDP，部分语音或游戏可能受限"
        Tunnel.flags and 6==6 ->"已观察到 UDP 双向数据，通话质量未测"
        Tunnel.flags and 2!=0 ->"仅观察到 UDP 发出，尚未见回包"
        else -> ""
    }
    private var active=false
    private var path=""
    private val receive:(SiteReply)->Unit=::result
    private val timeout=Runnable {failRemaining(state.key,-12)}
    val done get()=state.done
    val ok get()=state.ok
    val running get()=state.pending.isNotEmpty()
    val available get()=a.device.network.canMeasure && Tunnel.bearer?.policy?.validated!=false && Tunnel.networkReady && a.catalog.phase!=Catalog.Phase.WAIT && Tunnel.pending==null
    val viaNode get()=a.mode!=2 && a.catalog.current!=null
    fun label(i:Int)=when {
        i in state.pending -> "…"
        state.codes[i]==0 -> "—"
        else -> siteVerdict(state.codes[i])
    }
    fun summary()=when {
        Tunnel.pending!=null -> "切换中"
        a.catalog.phase==Catalog.Phase.WAIT -> "等待连接"
        a.device.network.transport.isEmpty() -> "无网络"
        !a.device.network.canMeasure || Tunnel.bearer?.policy?.validated==false -> "网络未就绪"
        running -> "检测中 $done/${done+state.pending.size}"
        done==0 -> "未检测"
        else -> "上次 "+state.verdict()
    }
    private fun update() {a.home?.updateChecks();a.showChecks?.invoke()}
    fun refreshAge(){if(done>0)a.showChecks?.invoke()}
    fun timeInfo()=if(!running && done>0)"各站上次检测 · "+state.span()+"\n" else ""
    fun description(i:Int)=siteNames[i]+"，"+label(i)+if(state.codes[i]==0)"" else "，"+state.age(i)

    // An active session must always probe through its own adapter. Never fall
    // back to the app's excluded UID if the service is stopping or unavailable.
    fun sync(details:Boolean=a.showChecks!=null,opening:Boolean=false) {
        val node=a.catalog.current
        val network=a.device.network
        val id="${a.localTasks.version}:${network.handle}:${network.revision}:${network.transport}:${Tunnel.networkVersion}:${Tunnel.networkBusy}:${a.mode}:${node?.id}:${node?.source?.feed?.updated}:${a.catalog.phase}:${Tunnel.rates.origin}"
        if(path!=id) {
            stop();path=id;state=history.restore(id)
        }
        if(!available) stop()
        // Home, resume, and switching a node must leave the line to user traffic.
        // Only opening details starts a batch; a canceled batch stays canceled.
        if(details && opening && !running && a.foreground && available && a.catalog.phase==Catalog.Phase.CONNECTED) {
            val missing=state.codes.indices.filter {state.codes[it]==0}
            if(missing.isNotEmpty()) launch(missing)
        }
        update()
    }
    private fun stop() {
        if(running && active) Tunnel.checkSites?.invoke(state.key,emptyList())
        if(Tunnel.siteResult===receive) Tunnel.siteResult=null
        a.handler.removeCallbacks(timeout)
        if(running) {record(state.key,"已取消检测",cancelled=true);state.stop();state=history.restore(path)}
        job?.cancel(true);job=null;core.stop()
    }
    fun cancel() {stop();update()}
    fun pause() {cancel()}
    fun close() {stop();worker.shutdownNow()}
    fun start(failedOnly:Boolean=false) {
        if(!available || running) return
        val indices=state.codes.indices.filter {!failedOnly || state.codes[it] !in 200..299}
        if(indices.isNotEmpty()) launch(indices)
    }
    private fun launch(indices:List<Int>) {
        val token=state.begin(indices)
        details.clear();requested=indices.toList()
        since=android.os.SystemClock.elapsedRealtime();wall=System.currentTimeMillis()
        batchGeneration=a.journal.generation
        origin=LogScope.capture(if(viaNode)a.catalog.current?.id?:0 else 0,if(viaNode)a.mode else 2)
        record(token,"正在检测 $batchSize 站",open=true)
        active=a.catalog.phase==Catalog.Phase.CONNECTED
        update();a.handler.postDelayed(timeout,29000)
        if(active) {
            Tunnel.siteResult=receive
            val send=Tunnel.checkSites?:return failRemaining(token,-12)
            send(token,indices)
            return
        }
        // Disconnected: explicit test only, no VPN authorization or TUN needed.
        val node=a.catalog.current
        val selected=node?.source?.feed
        val mode=if(viaNode) a.mode else 2
        job=worker.submit {
            try {
                val configs=if(mode==2) emptyList() else {
                    val f=requireNotNull(selected)
                    listOf(f.outbounds().getString(f.servers.indexOfFirst {it.id==node?.id}))
                }
                core.run("sites",configs,mode,key=token,sites=indices) {reader,_->
                    repeat(indices.size) {
                        val row=reader.readLine()?.split(' ')?:return@run
                        val reply=SiteReply.parse(row)?.takeIf {it.key==token}?:return@run
                        a.handler.post {result(reply)}
                    }
                }
            } catch(_:Exception) { /* Only stable status codes may reach the UI. */ }
            finally {a.handler.post {failRemaining(token,-12)}}
        }
    }
    private fun failRemaining(token:String,code:Int) {
        if(token!=state.key || !running) return
        if(active) Tunnel.checkSites?.invoke(token,emptyList())
        state.pending.toList().forEach {result(SiteReply(token,it,code,code,false))}
    }
    private fun result(reply:SiteReply) {
        val (token,i,code,initial,extra)=reply
        if(a.isDestroyed || !state.record(token,i,code,initial,extra)) return
        history.remember(path,state)
        details[i]=reply
        if(running && details.size%4==0)record(token,"正在检测 · ${details.size}/$batchSize 有结果",open=true)
        if(!running) {
            a.handler.removeCallbacks(timeout)
            if(Tunnel.siteResult===receive) Tunnel.siteResult=null
            val passed=details.values.count{it.code in 200..299}
            val complete=details.values.count{it.code!=-12}
            record(token,if(complete==0)"网页检测" else "网页检测 · $passed/$complete 可达")
        }
        update()
    }
}
