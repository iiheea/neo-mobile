package local.rain.nativeapp

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.math.BigInteger
import java.security.KeyStore
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.Future
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

// Some older Android images contain a CA with a negative serial number.
// Go's strict X.509 reader rejects it. Exclude it at the system boundary so
// it cannot prevent loading independent valid roots. Keep TLS checks intact.
internal fun eligibleSystemIssuer(constraints:Int,serial:BigInteger):Boolean =
    constraints>=0 && serial.signum()>=0

// Read trust anchors from Android's app-scoped system policy, not a subscription
// or an independent CA bundle. Only public certificates enter the worker pipe.
private fun androidRoots():JSONArray {
    val factory=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
    factory.init(null as KeyStore?)
    val manager=factory.trustManagers.filterIsInstance<X509TrustManager>().first()
    val roots=JSONArray()
    for(cert in manager.acceptedIssuers) if(eligibleSystemIssuer(cert.basicConstraints,cert.serialNumber)) {
        roots.put(Base64.getEncoder().encodeToString(cert.encoded))
    }
    if(roots.length()==0) throw ImportFailure("无法读取系统信任证书")
    return roots
}

// No credentials in argv, shared files, logs, broadcasts or Intent extras.
// The signed worker is extracted by PackageManager in nativeLibraryDir.
internal class CoreWorker(context:Context) {
    private val app=context.applicationContext
    private val main=Handler(Looper.getMainLooper())
    private class Worker(val process:Process,val link:SystemLink,val socket:String) {
        val reader=WorkerChannel(process,link)
    }
    private var current:Worker?=null
    private var idle:Worker?=null
    private val expire=Runnable {releaseIdle()}
    @Synchronized fun releaseIdle() {
        main.removeCallbacks(expire)
        idle?.reader?.stop();idle=null
    }
    @Synchronized fun stop() {releaseIdle();current?.reader?.stop()}
    @Synchronized private fun acquire(link:SystemLink):Worker? {
        val old=idle?:return null
        if(old.link!=link || !old.process.isAlive) {releaseIdle();return null}
        main.removeCallbacks(expire);idle=null;current=old;return old
    }

    private fun launch(op:String,link:SystemLink,socket:String):Worker {
        val root=File(if(op=="start") app.noBackupFilesDir else app.cacheDir,if(op=="start") "session" else op).apply {mkdirs()}
        val exe=File(app.applicationInfo.nativeLibraryDir,"libraincore.so")
        val process=ProcessBuilder(exe.absolutePath).directory(root).apply {
            environment()["RAIN_REPORT_WORKER"]="1"
            environment()["RAIN_APK"]=app.applicationInfo.sourceDir
            environment()["HOME"]=root.absolutePath;environment()["GOMAXPROCS"]="2"
            redirectError(ProcessBuilder.Redirect.to(File("/dev/null")))
        }.start()
        RainMemory.started(process)
        return Worker(process,link,socket).also {synchronized(this){current=it}}
    }

    // The service serializes commands on a writer thread. Never hold the worker
    // lock across pipe I/O: stop() must be able to interrupt a blocked write.
    fun send(socket:String,op:String,key:String,sites:List<Int>,raw:String?,mode:Int?,link:SystemLink?=null,version:Long=0,details:Long?=null,personal:Map<String,String>?=null,backup:String="") {
        val target=synchronized(this){current?.takeIf {it.socket==socket && socket.isNotEmpty()}}?:error("stale session")
        val args=JSONObject().put("op",op).put("key",key).put("sites",JSONArray(sites))
        if(backup.isNotBlank())args.put("backup",backup)
        if(personal!=null)args.put("personal",JSONObject(personal))
        if(details!=null)args.put("details",details)
        if(raw!=null) args.put("nodes",JSONArray().put(raw))
        if(mode!=null) args.put("mode",mode)
        if(link!=null) {
            link.policy.writeTo(args,version)
            target.reader.bind(link,version)
        }
        target.reader.send(args)
    }

    fun run(op:String,configs:List<String>,mode:Int=0,socket:String="",key:String="",sites:List<Int> = emptyList(),initial:SystemLink?=null,config:RouteConfig?=null,parallel:Int=4,read:(WorkerChannel,()->Unit)->Unit) {
        val args=JSONObject().put("op",op).put("nodes",JSONArray(configs)).put("mode",mode).put("socket",socket)
        if(op=="probe")args.put("parallel",parallel)
        if(op=="start" || op=="sites")(config?:RuleFiles.config(app)).writeTo(args)
        if(op=="start")args.put("key",key).put("details",LogBook.get(app).details)
        if(op=="sites") args.put("key",key).put("sites",JSONArray(sites))
        if(Thread.currentThread().isInterrupted) throw InterruptedException()
        val offline=op=="inspect" || op=="eligibility"
        val link=if(offline) SystemLink.missing else initial?:Tunnel.bearer?:SystemLink.current(app)
        if(!offline && (link.policy.unusable || op in listOf("probe","sites") && !link.policy.validated))
            throw ImportFailure(link.policy.status?:"网络不可用")
        val warm=if(op=="probe") acquire(link) else null
        if(warm==null && !offline) link.policy.writeTo(args,1).put("roots",androidRoots())
        val worker=warm?:launch(op,link,socket)
        val process=worker.process
        val watchdog=WorkerWatch({job,ms->main.postDelayed(job,ms)},main::removeCallbacks,worker.reader::stop)
        var keep=false
        watchdog.arm(if(op=="sites") 28000L else 20000L)
        try {
            if(Thread.currentThread().isInterrupted) throw InterruptedException()
            worker.reader.send(args)
            read(worker.reader){
                watchdog.clear()
                watchdog.requireReply(op)
                if(op=="probe" || op=="update")watchdog.arm(20000)
            }
            watchdog.clear()
            watchdog.requireReply(op)
            keep=op=="probe" && link.net!=null && configs.size<=12 && process.isAlive
        } catch(error:Exception) {
            watchdog.clear()
            watchdog.requireReply(op)
            throw error
        } finally {
            watchdog.clear()
            synchronized(this) {
                current=null
                if(keep && !Thread.currentThread().isInterrupted) {
                    idle=worker;main.postDelayed(expire,12000)
                } else worker.reader.stop()
            }
        }
    }
    fun eligibility(hosts:List<String>)=checkBatch("eligibility",hosts)
    fun inspect(configs:List<String>)=checkBatch("inspect",configs)
    private fun checkBatch(op:String,configs:List<String>):IntArray {
        var result=IntArray(0)
        run(op,configs) {reader,_->
            val text=reader.readLine()?:throw ImportFailure("sing-box 未能完成节点检查")
            val rows=JSONArray(text);require(rows.length()==configs.size)
            result=IntArray(rows.length()){rows.getInt(it)}
        }
        return result
    }
}

internal class NodeProbes(private val a:RainActivity) {
    private val worker=Executors.newSingleThreadExecutor()
    private val core=CoreWorker(a)
    private var job:Future<*>?=null
    private var generation=0
    private val measuring=mutableSetOf<Int>()
    private val prefs=a.getSharedPreferences("rain-measurements",Context.MODE_PRIVATE)
    var parallel=prefs.getInt("parallel",4).takeIf{it in listOf(1,2,4)}?:4
        private set
    fun changeParallel(n:Int){
        require(n in listOf(1,2,4))
        if(parallel==n)return
        cancel()
        parallel=n
        prefs.edit().putInt("parallel",n).apply()
    }
    private var batch=""
    private var start=0L
    private var wall=0L
    private var batchGeneration=0L
    private var origin=LogScope()
    private var total=0
    private var completed=0
    private var failed=0
    private val rows=mutableListOf<String>()
    private fun audit(status:String,open:Boolean=false){
        if(batch.isBlank() || batchGeneration!=a.journal.generation)return
        val duration=android.os.SystemClock.elapsedRealtime()-start
        val summary="$status · $completed/$total"+if(failed>0)" · $failed 失败" else ""
        val body="并发 $parallel\n"+rows.joinToString("\n")+if(completed>rows.size)"\n其余 ${completed-rows.size} 项仅计入汇总" else ""
        a.journal.basic("probe",summary,batch,sid=origin.id,node=0,mode=-1,revision=origin.revision,rule=0,
            problem=failed>0 || status=="测速中断",open=open,
            at=wall,elapsed=start,duration=duration,data=body)
        if(!open)batch=""
    }
    private var scope:ProbeScope?=null
    fun pending(n:Node)=n.id in measuring
    fun onRowsChanged(rows:List<Node>) {
        if(scope?.matches(a.catalog.group,rows)==false) reset()
    }
    val running get()=job!=null
    private val redraw=Runnable {
        if(a.page==1) a.updateNodeList?.invoke()
        a.updateNodeSheet?.invoke()
    }
    private fun stop() {
        if(job!=null)audit("已取消测速")
        generation++;job?.cancel(true);job=null;measuring.clear();core.stop()
    }
    fun cancel() {
        if(!running) {core.releaseIdle();return}
        stop();redraw.run()
    }
    // Called while rebuilding the list. Do not recursively redraw the old group.
    fun reset() {stop();scope=null}
    fun close() {reset();worker.shutdownNow()}
    fun toggle(listed:List<Node>)=with(a) {
        if(running) {cancel();return@with}
        if(listed.isEmpty()) return@with
        if(!device.network.canMeasure || !Tunnel.networkReady || Tunnel.bearer?.policy?.validated==false) {
            android.widget.Toast.makeText(a,Tunnel.networkMessage?:device.network.label,android.widget.Toast.LENGTH_SHORT).show();return@with
        }
        start(listed)
    }
    private fun start(nodes:List<Node>) {
        batch=java.util.UUID.randomUUID().toString()
        start=android.os.SystemClock.elapsedRealtime();wall=System.currentTimeMillis()
        total=nodes.size;completed=0;failed=0;rows.clear()
        batchGeneration=a.journal.generation
        origin=LogScope.capture()
        audit("测速中",true)
        val token=++generation
        val slots=parallel
        val groups=nodes.groupBy {it.source.id}.values.map {it.first().source.feed!! to it}
        var redrawPending=false
        scope=ProbeScope(a.catalog.group,nodes)
        // Keep the previous sample for unfinished nodes if the user switches groups.
        nodes.mapTo(measuring) {it.id}
        job=worker.submit {
            val result=runCatching {
                // Let the same four slots work across subscriptions. Limit the
                // size of each message before JSON quoting expands the data.
                val group=mutableListOf<Node>();val configs=mutableListOf<String>()
                var chars=0
                fun flush() {
                    if(group.isEmpty()) return
                    core.run("probe",configs,parallel=slots) {reader,heartbeat->
                        repeat(group.size) {
                            val row=reader.readLine()?.split(' ')?:error("probe stopped")
                            if(row.first()=="trust-failed") throw ImportFailure("无法加载系统信任证书")
                            val node=group[row[0].toInt()];val ms=row[1].toInt()
                            heartbeat()
                            a.handler.post {
                                if(generation==token) {
                                    measuring.remove(node.id)
                                    if(ms!=-12) {
                                        completed++
                                        if(ms<0)failed++
                                        a.delays.record(node,ms,manual=true)
                                        if(rows.size<64) {
                                            val result=if(ms>0)"$ms ms" else probeError(ms)+" ($ms)"
                                            val build=if(row.getOrNull(2)=="1")"复用" else "新建"
                                            val first=row.getOrNull(4)?.toIntOrNull()?:0
                                            val backup=row.getOrNull(5)?.toIntOrNull()?:0
                                            val elapsed=row.getOrNull(6)?.toLongOrNull()?:0L
                                            val winner=when(row.getOrNull(3)){"1"->"主站";"2"->"备站";else->"未确认"}
                                            fun score(n:Int)=when(n){0->"未启动";-12->"未完成 (-12)";else->n.toString()}
                                            rows+="编号 ${node.id} · $result · $build · 共 $elapsed ms · 主 ${score(first)} · 备 ${score(backup)} · $winner"
                                        }
                                    }
                                    if(!redrawPending) {
                                        redrawPending=true
                                        a.handler.postDelayed({redrawPending=false;if(generation==token && running) redraw.run()},130)
                                    }
                                }
                            }
                        }
                    }
                    group.clear();configs.clear();chars=0
                }
                for((feed,selected) in groups) {
                    val data=feed.outbounds()
                    val indices=feed.servers.mapIndexed {index,s->s.id to index}.toMap()
                    for(node in selected) {
                        if(Thread.currentThread().isInterrupted) throw InterruptedException()
                        val raw=data.getString(indices.getValue(node.id))
                        if(group.size>=3000 || chars+raw.length>MAX_FEED) flush()
                        group+=node;configs+=raw;chars+=raw.length
                    }
                }
                flush()
            }
            a.handler.post {
                if(generation!=token || a.isDestroyed) return@post
                job=null;measuring.clear()
                val error=result.exceptionOrNull()
                audit(if(error!=null)"测速中断" else "测速完成")
                if(error!=null) a.notice((error as? ImportFailure)?.reason?:"测速中断，请重试")
                redraw.run()
            }
        }
        redraw.run()
    }
}
