package local.rain.nativeapp

import java.net.URI

data class Source(val id:Int,var name:String,var enabled:Boolean=true,var feed:Feed?=null) {
    internal var previous:SavedFeed?=null
    internal fun stored()=org.json.JSONArray().put(id).put(name).put(enabled).put(requireNotNull(feed).pack()).also{row->
        previous?.let{row.put(it.pack())}
    }
    companion object {
        fun read(s:org.json.JSONArray):Source {
            val feed=Feed.unpack(s.getJSONArray(if(s.length()>6)6 else 3))
            return Source(s.getInt(0),s.getString(1),s.getBoolean(2),feed).also{
                if(s.length()==5 && s.optJSONObject(4)?.has("priorFeed")==true)it.previous=SavedFeed.read(s.getJSONObject(4))
            }
        }
    }
}
// Results describe a completed request. Only the live session can tell us
// which node is in use. Elapsed time alone is never a failure signal.
internal fun measurementAge(stamp:Long,now:Long=System.currentTimeMillis()):String {
    if(stamp<=0L) return "未测"
    if(stamp>now) return "时间待核实"
    val elapsed=now-stamp
    return when {
        elapsed<60_000 -> "刚刚"
        elapsed<3_600_000 -> "${elapsed/60_000} 分钟前"
        elapsed<86_400_000 -> "${elapsed/3_600_000} 小时前"
        else -> "${elapsed/86_400_000} 天前"
    }
}

data class Node(val id:Int,val source:Source,val flag:String,val name:String,val protocol:String,var ms:Int=Int.MAX_VALUE,
                internal val sourceLabel:String=name,internal val displayFlag:String=flag) {
    var measuredAt=0L
    var lastCode=0
    var differentNetwork=false
    val ageLabel get()=measurementAge(measuredAt)
    fun probeLabel():String {
        val result=if(failure.isEmpty())"上次测速" else "上次检测$failure"
        return result+" · "+if(differentNetwork)"上个网络" else ageLabel
    }
    var failure:String=""
        private set
    fun recordProbe(result:Int,stamp:Long=System.currentTimeMillis()) {
        measuredAt=if(result==0)0 else stamp
        lastCode=result
        differentNetwork=false
        failure=if(result<0) probeError(result) else ""
        ms=when(result) {in 1..65535->result;0->Int.MAX_VALUE;else->Int.MAX_VALUE-1}
    }
}

internal fun probeError(code:Int)=when(code) {
    -2->"配置无效"; -3->"超时"; -4->"解析失败"; -5->"证书错误"
    -6->"拒绝连接"; -7->"连接中断"; -8->"网络不可达"; -9->"响应异常"
    -10->"认证失败"; -11->"握手失败"; -12->"未完成"
    -13->"地址已失效"; -14->"代理要求认证"; -15->"代理拒绝连接"; -16->"代理网关异常"
    else->"检测失败"
}

fun sourceHue(id:Int):Float {
    val order=intArrayOf(7,6,9,1,11,3,8,0,5,10,2,4)
    var row=(id-1)/12
    var step=15f
    var h=order[(id-1)%12]*30f+354f
    while(row>0) {
        if(row%2!=0) h+=step
        step*=.5f;row/=2
    }
    return h%360f
}

fun address(text:String):URI?=runCatching {
    URI(text.trim().substringBefore('#')).takeIf {it.scheme?.lowercase() in listOf("https","http") &&
        !it.host.isNullOrBlank() && it.userInfo==null && it.port in -1..65535}
}.getOrNull()

private val Server.slot get()=Triple(label,protocol,flag)

// The parser appends an occurrence number to duplicate provider labels.
// If the provider reorders two such rows, match their exact outbound data
// before considering label slots. The raw strings never leave the worker.
internal fun matchRefresh(old:List<Server>, incoming:List<Server>,
                          before:(Int)->String, after:(Int)->String):List<Server> {
    val slots=old.indices.groupBy {i->Triple(old[i].protocol,old[i].flag,before(i))}
        .mapValues {java.util.ArrayDeque(it.value)}
    return incoming.mapIndexed {i,server->
        val slot=Triple(server.protocol,server.flag,after(i))
        slots[slot]?.pollFirst()?.let {old[it]}?:server.copy(id=0)
    }
}

internal fun List<Server>.retainedIds()=mapNotNullTo(mutableSetOf()){it.id.takeIf {id->id<0}}

// The visible group matters even if only one source is enabled. Reordering
// a list as results arrive does not change the set of targets.
internal class ProbeScope(private val group:Int, rows:List<Node>) {
    private val ids=rows.mapTo(mutableSetOf()) {it.id}
    fun matches(selected:Int,rows:List<Node>)=group==selected && ids.size==rows.size && rows.all {it.id in ids}
}

class Catalog(val sources:MutableList<Source> = mutableListOf(), savedNumbers:String?=null) {
    val stars=mutableSetOf<Int>()
    private val labels=NodeLabels(sources,savedNumbers)
    internal fun storedNumbers()=labels.pack()
    private val bySource=sources.associate {it.id to labels.nodes(it)}.toMutableMap()
    private var nextId=(sources.maxOfOrNull {it.id}?:0)+1
    private var nextNode=(sources.minOfOrNull{s->
        (s.feed?.servers.orEmpty()+s.previous?.feed?.servers.orEmpty()).minOfOrNull{it.id}?:0
    }?:0).coerceAtMost(0)-1
    var group=0
    var current:Node?=filtered().firstOrNull()
        private set
    var phase=Phase.OFF
    enum class Phase {OFF,WAIT,CONNECTED}

    fun items(s:Source)=bySource.getValue(s.id)
    fun filtered(query:String="",onlyStars:Boolean=false,filter:Int=group):List<Node> {
        val q=query.trim()
        // An ISO code is a region filter, not a fragment of a country name
        // (e.g. AT in States and US in Austria). Keep free text and protocols
        // searchable even if the prefix is also a valid code.
        val code=q.lowercase().takeIf {it.length==2 && Regions.valid(it)}
        return sources.asSequence().filter {it.enabled && (filter==0 || filter==it.id)}
            .flatMap {items(it)}.filter {!onlyStars || it.id in stars}
            .filter {node->
                q.isEmpty() || node.displayFlag==code || node.name.contains(q,true) ||
                    node.source.name.contains(q,true) || node.protocol.contains(q,true) ||
                    if(code!=null)node.sourceLabel.startsWith(q,true)
                    else node.sourceLabel.contains(q,true) || node.displayFlag.contains(q,true) || Regions.search(node.displayFlag).contains(q,true)
            }
            .sortedBy {it.ms}.toList()
    }
    fun enabledNode(id:Int):Node? {
        for(source in sources) if(source.enabled) {
            items(source).firstOrNull {it.id==id}?.let {return it}
        }
        return null
    }
    fun select(node:Node) {
        if(node.source.enabled && bySource[node.source.id]?.contains(node)==true) current=node
    }
    fun duplicate(name:String,except:Source?=null)=name=="全部节点" || sources.any {it!==except && it.name.equals(name,true)}
    fun importFeed(name:String,feed:Feed,enabled:Boolean,existing:Source?=null,
                   retained:Set<Int> = emptySet(),preferred:Int?=current?.id):Source {
        require(feed.servers.isNotEmpty() && name.isNotBlank() && !duplicate(name,existing))
        require(existing==null || sources.any {it===existing})
        val source=existing?:Source(nextId++,name,enabled).also {sources+=it}
        // New quota, timestamps and ciphertext alone do not turn a refresh
        // into a new revision. Keep the last distinct connection settings.
        source.feed?.let{old->
            if(FeedDiff.check(old,feed,retained,0).newRevision(old))source.previous=snapshot(old,preferred)
        }
        val prior=source.feed?.servers.orEmpty()
        val known=prior.associateBy {it.id}
        val pinned=feed.servers.filter {it.id in retained && it==known[it.id]}.mapTo(HashSet()){it.id}
        val previous=prior.filterNot{it.id in pinned}.groupBy {it.slot}.mapValues {java.util.ArrayDeque(it.value)}
        val assigned=feed.servers.map {server->
            if(server==known[server.id] && pinned.remove(server.id))server
            else server.copy(id=previous[server.slot]?.pollFirst()?.id?:nextNode--)
        }
        previous.values.forEach {queue->queue.forEach {stars.remove(it.id)}}
        val selected=current
        source.name=name;source.feed=feed.copy(servers=assigned)
        labels.sync(sources)
        val fresh=labels.nodes(source);bySource[source.id]=fresh
        if(selected?.source===source) current=fresh.find {it.id==selected.id}
        if(current==null) current=filtered(filter=0).firstOrNull()
        return source
    }
    private fun snapshot(feed:Feed,preferred:Int?)=SavedFeed(feed,
        feed.servers.mapNotNull{it.id.takeIf{v->v in stars}}.toSet(),
        preferred?.takeIf{id->feed.servers.any{it.id==id}})
    internal fun restore(s:Source,saved:SavedFeed) {
        require(s.previous===saved && sources.any{it===s})
        val others=sources.filterNot{it===s}
        require(others.none{it.feed?.fingerprint==saved.feed.fingerprint})
        val oldIds=saved.feed.servers.map{it.id}.toSet()
        require(others.none{it.feed?.servers?.any{server->server.id in oldIds}==true})
        val prior=snapshot(requireNotNull(s.feed),current?.id)
        val currentBelongs=current?.source===s
        val retained=items(s).filter{it.id in stars}.map{it.id}.toSet().intersect(oldIds)
        items(s).forEach {stars.remove(it.id)}
        stars+=saved.favorites+retained
        s.feed=saved.feed
        s.previous=prior
        labels.sync(sources)
        bySource[s.id]=labels.nodes(s)
        if(s.enabled && (currentBelongs || current==null))current=items(s).find{it.id==saved.selected}?:items(s).firstOrNull()
    }
    fun change(s:Source,enabled:Boolean,remove:Boolean=false):Boolean {
        val wasActive=phase!=Phase.OFF
        s.enabled=enabled && !remove
        if(!s.enabled && s.id==group) group=0
        if(remove) {
            sources.remove(s);bySource.remove(s.id)?.forEach {stars.remove(it.id)}
            labels.sync(sources)
        }
        if(current?.source?.enabled!=true) {
            phase=Phase.OFF;current=filtered(filter=0).firstOrNull()
        }
        return wasActive && phase==Phase.OFF
    }
}
