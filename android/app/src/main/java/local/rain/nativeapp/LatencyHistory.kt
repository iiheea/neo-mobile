package local.rain.nativeapp

// No Activity, credential, job or network object escapes into this cache.
// A fresh task or process starts empty. Only a configuration change keeps it.
internal class TaskMeasurements {
    val sites=CheckHistory()
    private data class Sample(val result:Int,val time:Long,val network:String)
    private val last=mutableMapOf<String,Sample>()
    private fun key(node:Node)="${node.source.id}:${node.source.feed?.updated}:${node.id}"

    fun restore(nodes:List<Node>,network:String) {
        val keys=mutableSetOf<String>()
        for(node in nodes) {
            val id=key(node)
            keys+=id
            val s=last[id]?:continue
            node.recordProbe(s.result,s.time)
            node.differentNetwork=s.network!=network
        }
        last.keys.retainAll(keys)
    }
    fun add(node:Node,ms:Int,manual:Boolean,network:String,at:Long=System.currentTimeMillis()):Boolean {
        // A connection check can supply the first missing value or establish
        // recovery after failure. It must never overwrite a displayed delay.
        if(ms==0 || ms==-12 || ms>65535 || (!manual && node.ms in 1..65535))return false
        node.recordProbe(ms,at)
        last[key(node)]=Sample(ms,at,network)
        return true
    }
}

internal class LatencyHistory(private val a:RainActivity) {
    var revision=0L
        private set
    private var network=""
    // Refresh relative times only in the foreground. No new network requests.
    private val age=object:Runnable {
        override fun run(){
            if(!a.foreground)return
            if(a.page<=1 || a.dialog!=null){
                revision++
                a.checks.refreshAge()
                a.backups.refreshStatus?.invoke()
                a.home?.updateConnection()
                a.updateNodeList?.invoke()
                a.updateNodeSheet?.invoke()
            }
            a.handler.postDelayed(this,60_000)
        }
    }
    fun visible(on:Boolean) {
        a.handler.removeCallbacks(age)
        if(on)age.run()
    }
    fun bind(info:NetworkInfo,force:Boolean=false) {
        val id=if(info.handle==0L || info.transport.isEmpty())"" else "${info.handle}:${info.transport}:${info.revision}"
        if(id==network && !force)return
        network=id
        revision++
        a.measurements.restore(a.catalog.sources.flatMap {a.catalog.items(it)},network)
        a.home?.updateConnection();a.updateNodeList?.invoke();a.updateNodeSheet?.invoke()
    }
    fun record(node:Node,ms:Int,manual:Boolean) {
        if(a.measurements.add(node,ms,manual,network))revision++
    }
}
