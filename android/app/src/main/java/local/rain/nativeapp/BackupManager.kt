package local.rain.nativeapp

import android.content.Context
import android.os.SystemClock
import org.json.JSONArray
import java.util.UUID

internal data class BackupRef(val source:Int,val node:Int,val identity:String) {
    fun matches(n:Node,feed:Feed,raw:String):Boolean=n.source.enabled && n.source.id==source &&
        n.id==node && this==create(n,feed,raw)
    companion object {
        fun create(n:Node,feed:Feed,raw:String):BackupRef{
            require(n.source.enabled && feed.fingerprint.isNotEmpty() && raw.isNotEmpty())
            val value=JSONArray(listOf(n.source.id,n.id,feed.fingerprint,n.flag,n.protocol,n.sourceLabel,raw))
            return BackupRef(n.source.id,n.id,value.toString().toByteArray().digestHex())
        }
        fun encode(refs:List<BackupRef>):String {
            require(refs.size<=2 && refs.distinctBy{it.node}.size==refs.size)
            return JSONArray(refs.map{JSONArray(listOf(it.source,it.node,it.identity))}).toString()
        }
        fun decode(s:String):List<BackupRef> = runCatching{
            val rows=JSONArray(s)
            require(rows.length()<=2)
            List(rows.length()){i->
                val row=rows.getJSONArray(i)
                val hash=row.getString(2)
                require(hash.matches(Regex("[a-f0-9]{64}")))
                BackupRef(row.getInt(0),row.getInt(1),hash)
            }.also {require(it.distinctBy{r->r.node}.size==it.size)}
        }.getOrDefault(emptyList())
    }
}

internal class BackupManager(private val a:RainActivity) {
    private val prefs=a.getSharedPreferences("rain-backup",Context.MODE_PRIVATE)
    var choices=BackupRef.decode(prefs.getString("choices","[]")?:"[]")
        private set
    var status=""
        private set
    private var job:String=""
    private var node:Session?=null
    private var start:Session?=null
    private var network=0L
    private var lastSession:Session?=null
    private var lastNetwork=0L
    private var since=0L
    private var at=0L
    private var logGeneration=0L
    private var origin=LogScope()
    private var authorize=false
    private var queue=emptyList<BackupRef>()
    private var step=0
    private val lines=mutableListOf<String>()
    val running get()=job.isNotEmpty()
    private val receive:(String,Int,List<Int>)->Unit=::receive
    private val timeout=Runnable{if(running)cancel("未收到确认，请核对当前线路")}
    var redraw:(()->Unit)?=null
    var refreshStatus:(()->Unit)?=null
    private var lastFault=false
    val ready get()=Tunnel.phase==Catalog.Phase.CONNECTED && Tunnel.session?.mode!=2 &&
        Tunnel.bearer?.policy?.validated==true && Tunnel.networkReady && Tunnel.pending==null

    fun resolve(entity:BackupRef)=a.catalog.enabledNode(entity.node)?.takeIf{it.source.id==entity.source}
    fun save(refs:List<BackupRef>){
        val encoded=BackupRef.encode(refs)
        cancel()
        choices=refs.toList()
        prefs.edit().putString("choices",encoded).apply()
        status=""
    }
    fun invalidate(s:Source){
        if(running)cancel("订阅已变化，请重新复核")
        val keep=choices.filterNot{it.source==s.id}
        if(keep.size<choices.size){
            save(keep)
            a.journal.basic("backup","订阅或配置变化，已移除对应备用")
        }
    }
    fun add(n:Node,done:()->Unit){
        val feed=n.source.feed?:return
        val selected=choices
        val i=feed.servers.indexOfFirst{it.id==n.id}
        if(i<0 || selected.size>=2 || selected.any{it.node==n.id}){a.notice("请检查备用顺序");return}
        a.localTasks.run({BackupRef.create(n,feed,feed.outbounds().getString(i))}){result->
            if(n.source.feed!==feed || a.catalog.enabledNode(n.id)!==n || selected!=choices || result.isFailure) {
                a.notice("配置无法确认，请重选")
            } else {
                save(selected+result.getOrThrow())
                done()
            }
        }
    }
    private fun current()=running && a.foreground && start===Tunnel.session && Tunnel.networkVersion==network &&
        Tunnel.phase==Catalog.Phase.CONNECTED && Tunnel.networkReady && Tunnel.bearer?.policy?.validated==true
    private fun record(open:Boolean,bad:Boolean) {
        if(a.journal.generation!=logGeneration)return
        a.journal.basic("backup",status,job,sid=origin.id,node=origin.node,mode=origin.mode,
            revision=origin.revision,rule=origin.rule,open=open,problem=bad,
            duration=SystemClock.elapsedRealtime()-since,elapsed=since,at=at,data=lines.joinToString("\n"))
    }
    fun begin(tryBackup:Boolean) {
        if(!ready || running || !a.foreground || Tunnel.review==null){a.notice("请等待原线路和系统网络就绪");return}
        val eligible=choices.filter{it.node!=Tunnel.session?.nodeId}
        if(tryBackup && eligible.isEmpty()){a.notice("请先指定另一条备用线路");return}
        a.probes.cancel()
        a.checks.cancel()
        start=Tunnel.session
        network=Tunnel.networkVersion
        authorize=tryBackup
        queue=eligible
        step=0;lines.clear()
        job=UUID.randomUUID().toString()
        logGeneration=a.journal.generation
        origin=LogScope.capture(start?.nodeId?:0,start?.mode?:-1)
        at=System.currentTimeMillis();since=SystemClock.elapsedRealtime()
        status="正在复核原线路…"
        record(true,false)
        Tunnel.reviewReply=receive
        Tunnel.review?.invoke(job,false)
        a.handler.postDelayed(timeout,50_000)
    }
    fun observe(){
        if(!running){
            val fault=Tunnel.flags and 8!=0
            if(lastSession!==Tunnel.session || lastNetwork!=Tunnel.networkVersion || lastFault!=fault ||
                !Tunnel.networkReady || Tunnel.networkMessage!=null)status=""
            lastFault=fault
            lastSession=Tunnel.session
            lastNetwork=Tunnel.networkVersion
            if(a.foreground)refreshStatus?.invoke()
            return
        }
        if(node!=null && Tunnel.session===node)return
        if(!current() || Tunnel.pending!=null && Tunnel.pending!==node)cancel("连接条件改变，复核已停止")
    }
    private fun receive(key:String,verdict:Int,data:List<Int>){
        if(key!=job || !current() || node!=null)return
        if(Tunnel.reviewReply===receive)Tunnel.reviewReply=null
        data.chunked(3).forEachIndexed{i,r->
            if(r.size==3 && (r[0]!=0 || r[1]!=0))
                lines+="第 ${i+1} 轮 · 主站 ${r[0]} · 备站 ${if(r[1]==0)"未请求" else r[1]} · ${r[2]} ms"
        }
        when(verdict) {
            0 -> finish("原线路网页可达，继续使用",false)
            -17 -> if(authorize)attempt() else finish("原线路多站异常，可试指定备用",true)
            -12 -> finish("业务恢复或条件改变，未换线",false)
            else -> finish("复核未通过或证据不足，已保留原线",true)
        }
    }
    private fun attempt(){
        if(!current()){cancel();return}
        if(step>=queue.size){finish("备用均未通过，已保留原线",true);return}
        val ref=queue[step++]
        val n=resolve(ref)
        val feed=n?.source?.feed
        if(n==null || feed==null || ref !in choices){finish("备用已变，请重新选择",true);return}
        val index=feed.servers.indexOfFirst{it.id==n.id}
        val token=job
        status="正在验证第 $step 条备用…"
        redraw?.invoke()
        a.localTasks.run({index>=0 && ref.matches(n,feed,feed.outbounds().getString(index))},always=true,
            onBusy={if(token==job)finish("正在处理其他任务，已保留原线，请稍后再试",true)}){validated->
            if(token!=job)return@run
            if(!current() || !ready || validated.getOrDefault(false)!=true || feed!==n.source.feed || ref !in choices){
                finish("备用或当前网络已变，未切换",true);return@run
            }
            val target=Session(feed,index,requireNotNull(start).mode)
            target.permission=token
            target.allowed={current() && token==job && ref in choices && resolve(ref)===n && n.source.feed===feed}
            target.result={ok,code->
                if(token==job) {
                    lines+="备用 $step · 网页预检 $code"
                    node=null
                    if(ok)finish("备用已接管新连接",false)
                    else if(code==-12 || !current())finish("原线恢复或条件改变，未换线",false)
                    else attempt()
                }
            }
            node=target
            Tunnel.switchTo(target)
        }
    }
    private fun finish(reason:String,bad:Boolean) {
        if(!running)return
        a.handler.removeCallbacks(timeout)
        if(Tunnel.reviewReply===receive)Tunnel.reviewReply=null
        Tunnel.review?.invoke(job,true)
        status=reason
        record(false,bad)
        start=null;job="";node=null;queue=emptyList()
        lastSession=Tunnel.session;lastNetwork=Tunnel.networkVersion
        lastFault=Tunnel.flags and 8!=0
        if(a.foreground)redraw?.invoke()
    }
    fun cancel(reason:String="已停止复核") {
        if(!running)return
        val pending=node
        val withdrawn=pending?.gate?.withdraw()?:true
        pending?.let{it.result=null;it.allowed=null}
        finish(if(withdrawn)reason else "备用已提交，以切换确认结果为准",false)
        if(pending!=null && pending===Tunnel.pending && withdrawn) {
            Tunnel.cancelCandidate?.invoke(pending.key)
            Tunnel.rejected(pending,"已停止验证备用")
        }
    }
    fun close(){redraw=null;refreshStatus=null;cancel()}
}
