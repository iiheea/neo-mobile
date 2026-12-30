package local.rain.nativeapp

import android.app.ActivityManager
import android.content.Context
import android.os.Debug
import android.os.SystemClock
import java.io.FileInputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

internal data class MemorySample(val main:Long,val workers:List<Long?>) {
    // Format once on the sampler thread. Round each full KiB total to
    // the nearest tenth. An unavailable worker must not read as zero.
    private val valid=workers.all{it!=null && it>0}
    private val core=if(valid)workers.sumOf{it?:0L} else 0L
    val complete=main>0 && valid
    private fun size(kib:Long):String {
        if(kib<=0)return "暂不可用"
        val tenths=(kib*10+512)/1024
        return "${tenths/10}.${tenths%10} MiB"
    }
    val mainText=size(main)
    val coreText=if(workers.isEmpty())"未运行" else size(core)
    val text=if(complete)size(main+core) else "暂不可用"
    val description="内存占用 $text，软件进程 $mainText，内核进程 $coreText"
}

// Children run outside the Android service process. Use only the PIDs
// reported by Rain's own signed children, never enumerate other apps.
internal object RainMemory {
    private val workers=mutableMapOf<Process,Int>()
    @Synchronized fun started(process:Process){workers[process]=0}
    @Synchronized fun identified(process:Process,pid:Int){
        if(pid>0 && workers[process]==0)workers[process]=pid
    }
    @Synchronized fun stopped(process:Process){workers.remove(process)}
    @Synchronized private fun active():Map<Process,Int> {
        workers.keys.removeAll{!it.isAlive}
        return workers.toMap()
    }
    internal fun parsePss(rows:Sequence<String>):Long? {
        val row=rows.firstOrNull{it.startsWith("Pss:")}?:return null
        return row.substringAfter(':').trim().removeSuffix("kB").trim().toLongOrNull()?.takeIf{it>0}
    }
    private fun read(context:Context,pid:Int):Long? {
        if(pid<=0 || pid==android.os.Process.myPid())return null
        // Pss is one of the first rows. Do not allocate an 8 KiB character
        // decoder per child per second. A partial read must never be counted.
        val rollup=runCatching{FileInputStream("/proc/$pid/smaps_rollup").use{stream->
            val head=ByteArray(512)
            val n=stream.read(head)
            if(n<=0)null else parsePss(String(head,0,n,Charsets.US_ASCII)
                .substringBeforeLast('\n',"").lineSequence())
        }}.getOrNull()
        if(rollup!=null)return rollup
        return runCatching {
            context.getSystemService(ActivityManager::class.java)
                .getProcessMemoryInfo(intArrayOf(pid)).singleOrNull()?.totalPss?.toLong()?.takeIf{it>0}
        }.getOrNull()
    }
    fun read(context:Context):MemorySample {
        // The platform aggregate includes graphics. A raw /proc/self read
        // would omit the window buffers. Avoid classifying every mapping.
        val main=runCatching {Debug.getPss()}.getOrNull()?.takeIf{it>0}
            ?:runCatching {Debug.MemoryInfo().also{Debug.getMemoryInfo(it)}.totalPss.toLong()}.getOrDefault(0)
        val snapshot=active()
        val values=snapshot.map{(process,pid)->if(process.isAlive)read(context,pid) else null}
        return MemorySample(main,if(active()==snapshot)values else listOf(null))
    }
}

// Schedule from the previous start, not from the end of a slow read.
// Skip a missed period instead of firing a backlog of samples.
internal fun nextMemoryDelay(elapsed:Long,clockElapsed:Long?=null):Long {
    if(elapsed !in 0L..999L)return 1000L
    if(clockElapsed==null || clockElapsed<0)return 1000L-elapsed
    // Have a fresh result ready just before the visible connection clock
    // ticks. A slow sample must not trigger another read immediately.
    val until=1000L-((clockElapsed%1000L+120L)%1000L)
    return if(until+elapsed<150L)until+1000L else until
}

// A single outstanding sample, off the main thread. Leaving the home page,
// opening another window or turning off the screen cancels further sampling.
internal class MemoryWatch(
    private val a:RainActivity,
    private val read:(Context)->MemorySample=RainMemory::read,
    private val clockElapsed:()->Long?={null},
    private val display:(MemorySample)->Unit
) {
    private var pool:ExecutorService?=null
    private val next=Runnable{sample()}
    private var reading=false
    private var refreshAfterRead=false
    fun changed(){
        if(pool==null)return
        a.handler.removeCallbacks(next)
        if(reading)refreshAfterRead=true else a.handler.postDelayed(next,150)
    }
    private fun sample(){
        val job=pool?:return
        if(reading)return
        reading=true
        val started=SystemClock.uptimeMillis()
        val app=a.applicationContext
        try {
            job.execute{
                val result=runCatching{read(app)}.getOrElse{MemorySample(0,listOf(null))}
                if(!job.isShutdown)a.handler.post{
                    if(pool!==job || a.isDestroyed)return@post
                    reading=false
                    if(refreshAfterRead){
                        refreshAfterRead=false
                        changed()
                    }else{
                        display(result)
                        a.handler.postDelayed(next,nextMemoryDelay(SystemClock.uptimeMillis()-started,clockElapsed()))
                    }
                }
            }
        }catch(_:RejectedExecutionException){reading=false}
    }
    fun visible(on:Boolean) {
        if(on==(pool!=null))return
        if(on){
            pool=Executors.newSingleThreadExecutor{job->Thread(job,"Rain-memory")}
            sample()
        }else{
            a.handler.removeCallbacks(next)
            pool?.shutdownNow()
            pool=null
            reading=false
            refreshAfterRead=false
        }
    }
}
