package local.rain.nativeapp

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import java.io.BufferedWriter
import java.io.OutputStreamWriter
import java.util.ArrayDeque
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal class EventBuffer(private val capacity:Int=2048) {
    // Each in-flight connection may report open, first bytes and close.
    // Supersede only its own unsaved open slot, never a completed event.
    private class Slot(var row:LogRecord,val key:String)
    private val pending=ArrayDeque<Slot>()
    private val open=HashMap<String,Slot>()
    @Volatile var lost=0L
        private set
    private var regular=0
    init {require(capacity>0)}
    @Synchronized fun offer(r:LogRecord) {
        val key=if(r.kind=="flow" && r.flow>0)r.id else ""
        if(key.isNotEmpty())open[key]?.let{old->
            if(!old.row.problem)regular--
            old.row=r
            if(!r.problem)regular++
            if(!r.open)open.remove(key)
            return
        }
        if(pending.size>=capacity) {
            lost++
            if(!r.problem || regular==0)return
            val it=pending.iterator()
            while(it.hasNext()) {
                val slot=it.next()
                if(!slot.row.problem){it.remove();forget(slot);break}
            }
        }
        if(!r.problem)regular++
        val slot=Slot(r,key)
        if(key.isNotEmpty() && r.open)open[key]=slot
        pending.addLast(slot)
    }
    private fun forget(slot:Slot) {
        if(!slot.row.problem)regular--
        if(slot.row.open && slot.key.isNotEmpty())open.remove(slot.key)
    }
    @Synchronized fun take(max:Int):Pair<List<LogRecord>,Long>{
        val batch=List(minOf(max,pending.size)){pending.removeFirst().also(::forget).row}
        val n=lost;lost=0
        return batch to n
    }
    @Synchronized fun gap(n:Long) {lost+=n.coerceAtLeast(0)}
    @Synchronized fun size()=pending.size
    @Synchronized fun clear(){pending.clear();open.clear();lost=0;regular=0}
}
// The last callback may arrive after the UI has moved to a different route.
// Audit asynchronous work against the session where it began.
internal data class LogScope(val id:String="",val revision:Long=0,val rule:Long=0,val node:Int=0,val mode:Int=-1) {
    companion object {
        fun capture(node:Int=0,mode:Int=-1)=LogScope(Tunnel.id,Tunnel.networkVersion,Tunnel.rules,node,mode)
    }
}
internal data class ExportPlan(val filter:LogFilter,val raw:Boolean,val json:Boolean,val generation:Long)
internal class LogBook private constructor(context:Context) {
    private val app=context.applicationContext as android.app.Application
    private val prefs=app.getSharedPreferences("rain-log-settings",Context.MODE_PRIVATE)
    private val boot=Settings.Global.getInt(app.contentResolver,Settings.Global.BOOT_COUNT,-1)
    private val db=LogDatabase(app)
    // Save requested deletion boundaries with the settings. Only retire
    // them after SQLite confirms the cleanup, even after a restart.
    private var trim=LogTrim(prefs.getLong("trimBasic",0),prefs.getLong("trimSites",0),
        prefs.getInt("trimSize",128).takeIf{it==16 || it==64 || it==128} ?: 128)
    private val inbox=EventBuffer()
    private val writer=ScheduledThreadPoolExecutor(1){r->Thread(r,"Rain 日志")}.apply {
        removeOnCancelPolicy=true
        setKeepAliveTime(4,TimeUnit.SECONDS)
        allowCoreThreadTimeOut(true)
    }
    private val main=Handler(Looper.getMainLooper())
    private var scheduled:java.util.concurrent.ScheduledFuture<*>?=null
    private var ticket=0L
    private val serial=AtomicLong(1)
    val generation get()=serial.get()
    // Only the database writer advances this after a queued clear has run.
    private var writeGeneration=1L
    private val exporting=AtomicBoolean()
    private val cancelled=AtomicBoolean()
    private val token=AtomicLong(System.currentTimeMillis().coerceAtLeast(1))
    @Volatile private var epoch=0L
    @Volatile private var session=false
    @Volatile var config=load()
        private set
    @Volatile var storageError=false
        private set
    @Volatile private var uncertain=prefs.getBoolean("uncertain",false) || prefs.getBoolean("active",false)
    // Sequence numbers only increase inside one core session. They let a
    // delayed writer seal the old capture without touching a new one.
    private var accepting=""
    private var lastObserved=0L
    private var lastClean=0L
    private var pendingLoss=0L
    val recording get()=epoch!=0L && config.enabled(SystemClock.elapsedRealtime(),boot,session)
    val details get()=if(recording)epoch else 0L
    val isExporting get()=exporting.get()
    private val timeout=Runnable {
        if(config.capture==Capture.BRIEF && !recording) configure(config.copy(capture=Capture.OFF))
    }
    private fun load():LogConfig=runCatching{
        val mode=Capture.valueOf(prefs.getString("capture","OFF")?:"OFF")
        LogConfig(prefs.getBoolean("basic",true),prefs.getInt("days",7),prefs.getInt("siteDays",1),prefs.getInt("mib",64),
            if(mode==Capture.SESSION)Capture.OFF else mode,prefs.getLong("until",0),prefs.getInt("boot",-1))
    }.getOrDefault(LogConfig())
    init {
        val interrupted=prefs.getBoolean("active",false)
        val oldId=prefs.getString("activeId","").orEmpty()
        val previous=if(config.basic && uncertain) recoveryNotice(interrupted,oldId,
            System.currentTimeMillis(),SystemClock.elapsedRealtime()) else null
        if(interrupted)prefs.edit().putBoolean("uncertain",true).remove("active").remove("activeId").apply()
        if(config.capture==Capture.BRIEF && !config.enabled(SystemClock.elapsedRealtime(),boot,false))config=config.copy(capture=Capture.OFF)
        resetEpoch()
        writer.execute{
            maintain()
            if(!storageError)try {
                db.sealPrevious()
                if(previous!=null){
                    db.append(compactBatch(listOf(previous),true),config)
                    prefs.edit().remove("uncertain").apply()
                    uncertain=false
                }
            }catch(_:Exception){failure()}
        }
    }
    private fun resetEpoch(keep:Boolean=false) {
        main.removeCallbacks(timeout)
        val now=SystemClock.elapsedRealtime()
        val before=epoch
        epoch=when {
            !config.enabled(now,boot,session) -> 0L
            keep && before!=0L -> before
            else -> token.incrementAndGet()
        }
        if(config.capture==Capture.BRIEF && epoch!=0L)main.postDelayed(timeout,(config.until-now).coerceAtLeast(1))
        if(before!=epoch)Tunnel.capture?.invoke(details)
    }
    @Synchronized fun capture(mode:Capture) {
        if(mode==Capture.SESSION && !session)return
        configure(config.copy(capture=mode,until=if(mode==Capture.BRIEF)SystemClock.elapsedRealtime()+900_000 else 0,boot=boot))
    }
    @Synchronized fun configure(next:LogConfig) {
        val old=config
        val previous=epoch
        val keep=recording && next.enabled(SystemClock.elapsedRealtime(),boot,session)
        trim=trim.include(old,next,System.currentTimeMillis())
        config=next
        prefs.edit().putLong("trimBasic",trim.basic).putLong("trimSites",trim.sites).putInt("trimSize",trim.size)
            .putBoolean("basic",next.basic).putInt("days",next.days).putInt("siteDays",next.siteDays)
            .putInt("mib",next.mib).putString("capture",next.capture.name).putLong("until",next.until).putInt("boot",next.boot).apply()
        if(old.capture!=next.capture || old.until!=next.until || old.boot!=next.boot)resetEpoch(keep)
        if(old.days>next.days || old.siteDays>next.siteDays || old.mib>next.mib)cancelExport()
        val closing=if(previous!=0L && epoch!=previous)accepting else ""
        val through=lastObserved
        writer.execute{
            flushNow()
            // Stop tracking mutable slots when the user ends site capture.
            // Leave newly re-enabled recording alone.
            if(closing.isNotEmpty() && through>0)runCatching{db.sealSession(closing,through)}.onFailure{failure()}
            maintain()
        }
    }
    // A worker can already have accepted a flow while the main thread is
    // still processing the connected notification. Keep its session bound.
    @Synchronized fun starting(sid:String) {
        if(accepting!=sid) {
            lastObserved=0L
            accepting=sid
        }
    }
    @Synchronized fun session(on:Boolean) {
        session=on
        val sid=Tunnel.id
        if(on) {
            starting(sid)
            prefs.edit().putBoolean("active",true).putString("activeId",sid).apply()
            if(config.capture==Capture.BRIEF && !recording)capture(Capture.OFF)
        } else {
            accepting=""
            if(config.capture==Capture.SESSION)capture(Capture.OFF)
            writer.execute {
                flushNow()
                if(sid.isNotEmpty())runCatching{db.sealSession(sid)}.onFailure{failure()}
                synchronized(this){
                    if(!session && prefs.getString("activeId","")==sid)
                        prefs.edit().remove("active").remove("activeId").apply()
                }
            }
        }
    }
    private fun failure() {
        storageError=true;uncertain=true
        prefs.edit().putBoolean("uncertain",true).apply()
    }
    private fun maintain() {
        try {
            val now=System.currentTimeMillis()
            val (settings,request)=synchronized(this){config to trim}
            db.enforce(settings,now,request)
            if(request!=LogTrim())synchronized(this){
                if(request==trim) {
                    trim=LogTrim()
                    prefs.edit().remove("trimBasic").remove("trimSites").remove("trimSize").apply()
                }
            }
            lastClean=now
            storageError=false
        } catch(_:Exception){failure()}
    }
    @Synchronized fun basic(kind:String,title:String,op:String="",sid:String=Tunnel.id,node:Int=Tunnel.session?.nodeId?:0,
              mode:Int=Tunnel.session?.mode?:-1,code:Int=0,problem:Boolean=false,data:String="",duration:Long=0,
              open:Boolean=false,at:Long=System.currentTimeMillis(),elapsed:Long=SystemClock.elapsedRealtime(),revision:Long=Tunnel.networkVersion,
              path:String="",rule:Long=Tunnel.rules,first:Long=0) {
        if(!config.basic || kind !in logKinds)return
        // Call sites pass fixed descriptions, IDs and counters, never labels or URLs.
        if(listOf(title,data).any {it.contains("://") || it.contains('?') || it.contains('@') || it.contains("cookie",true)})return
        enqueue(LogRecord(at,elapsed,kind,title.take(120),op,sid,revision,node,mode,rule,code=code,problem=problem,data=data.take(7500),
            duration=duration,open=open,end=at+duration,first=first,path=path))
    }
    @Synchronized fun flow(row:List<String>,sid:String,node:Int) {
        val e=details
        if(sid.isEmpty() || sid!=accepting || e==0L || row.getOrNull(1)?.toLongOrNull()!=e)return
        val r=LogRecord.parseFlow(row,e,sid,SystemClock.elapsedRealtime(),node)
        if(r==null){gap(e,1,sid);return}
        lastObserved=maxOf(lastObserved,r.flow)
        enqueue(r)
    }
    @Synchronized fun gap(from:Long,n:Long,sid:String=Tunnel.id){
        if(sid.isEmpty() || sid!=accepting || from==0L || from!=details || n<=0L)return
        inbox.gap(n)
        schedule(100)
    }
    private fun enqueue(r:LogRecord) {
        inbox.offer(r)
        // Coalesce bursts of site failures; a single outage used to wake the
        // database on every failed socket. Keep control milestones immediate.
        schedule(when {
            !r.detail && (r.problem || r.open) -> 0
            inbox.size()>=128 -> 0
            r.problem -> 80
            else -> 350
        })
    }
    @Synchronized private fun schedule(wait:Long) {
        scheduled?.let{ if(it.getDelay(TimeUnit.MILLISECONDS)<=wait)return
            it.cancel(false)
        }
        val task=++ticket
        scheduled=writer.schedule(drain@{
            synchronized(this) {
                if(task!=ticket)return@drain
                scheduled=null
            }
            flushNow(3)
            if(inbox.size()>0)schedule(15)
        },wait,TimeUnit.MILLISECONDS)
    }
    private fun flushNow(rounds:Int=32) {
        if(inbox.size()==0 && inbox.lost==0L && pendingLoss==0L)return
        val now=System.currentTimeMillis()
        val requested=synchronized(this){trim}
        if(now-lastClean !in 0..900_000L)maintain()
        for(i in 0 until rounds) {
            // A flush scheduled before clear() may run after new events
            // arrive. Leave those events for the new generation.
            val (rows,lost)=synchronized(this){
                if(writeGeneration!=generation)return
                inbox.take(128)
            }
            pendingLoss+=lost
            if(rows.isEmpty() && pendingLoss==0L)break
            try {
                db.append(compactBatch(rows,config.capture==Capture.BRIEF),config,pendingLoss,trim=requested)
                pendingLoss=0
                storageError=false
            } catch(_:Exception) {
                pendingLoss+=rows.size
                failure();return
            }
        }
    }
    fun page(q:LogFilter,before:Long,callback:(LogPage?)->Unit) {
        val g=generation
        writer.execute {
            flushNow()
            maintain()
            val page=if(storageError)null else runCatching{db.page(q,before,pendingLoss,uncertain,inbox.size())}.getOrElse{failure();null}
            main.post{if(g==generation)callback(page)}
        }
    }
    @Synchronized fun clear(result:(Boolean)->Unit) {
        val next=serial.incrementAndGet()
        cancelExport()
        inbox.clear()
        lastObserved=0L
        resetEpoch()
        writer.execute {
            val ok=runCatching {
                db.clear()
                pendingLoss=0
                prefs.edit().remove("uncertain").apply()
                uncertain=false;storageError=false
            }.isSuccess
            if(!ok)failure()
            writeGeneration=next
            if(inbox.size()>0)schedule(0)
            main.post{result(ok)}
        }
    }
    @Synchronized fun cancelExport(){cancelled.set(true)}
    fun export(uri:Uri,plan:ExportPlan,result:(String)->Unit) {
        if(!exporting.compareAndSet(false,true)){result("已有导出任务");return}
        cancelled.set(false)
        val file=CreatedDocument.from(app,uri)
        val task=Executors.newSingleThreadExecutor()
        task.execute {
            val resolver=app.contentResolver
            var count=0
            fun checkCurrent() {
                if(cancelled.get() || plan.generation!=generation)throw CancellationException()
            }
            val message=try {
                checkCurrent()
                val snapshot=writer.submit<LogDatabase.Snapshot>{
                    checkCurrent()
                    flushNow()
                    maintain()
                    check(!storageError){"Retention cleanup failed"}
                    db.snapshot(plan.filter)
                }.get()
                val high=snapshot.high
                val format=LogEncoder(plan.raw,plan.json)
                var cursor=Long.MAX_VALUE
                val out=resolver.openOutputStream(uri,"wt")?:error("no output")
                BufferedWriter(OutputStreamWriter(out,Charsets.UTF_8),32768).use{stream->
                    stream.write(format.header())
                    while(true) {
                        checkCurrent()
                        val rows=writer.submit<List<LogItem>>{
                            checkCurrent()
                            db.readPage(snapshot,cursor)
                        }.get()
                        if(rows.isEmpty())break
                        for(item in rows) {
                            checkCurrent()
                            stream.write(format.line(item.seq,item.record))
                            count++
                        }
                        cursor=rows.last().seq
                        if(rows.size<256)break
                    }
                }
                checkCurrent()
                check(db.removed.get()==snapshot.revision)
                if(count==0)"所选范围没有记录" else {
                    synchronized(this) {
                        checkCurrent()
                        check(file.publish())
                    }
                    "已导出 $count 条，截止序号 $high"
                }
            } catch(_:Exception){
                if(cancelled.get() || plan.generation!=generation)"已取消导出" else "导出中断，请检查空间或重试"
            }
            val cleaned=file.discard()
            exporting.set(false)
            main.post{result(message+if(cleaned)"" else "，请删除未完成的文件")}
        }
        task.shutdown()
    }
    companion object {
        @Volatile private var instance:LogBook?=null
        fun get(c:Context)=instance?:synchronized(this){instance?:LogBook(c).also{instance=it}}
    }
}
