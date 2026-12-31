package local.rain.nativeapp

data class NetworkInfo(val transport:String, val validated:Boolean,val vpn:Boolean,val handle:Long=0,val revision:Int=0,val blocked:Boolean=false) {
    val canMeasure get()=validated && !blocked && handle!=0L && transport.isNotEmpty()
    val label get()=if(transport.isEmpty()) "当前无网络" else "$transport · "+when {
        blocked -> "请检查系统网络"
        validated -> "互联网可用"
        else -> "互联网未验证"
    }
}

class DeviceData(private val a:RainActivity) {
    @Volatile var network=NetworkInfo("",false,false)
        private set
    private var watch:NetworkWatch?=null
    private fun update(link:SystemLink) {
        val p=link.policy
        val next=NetworkInfo(p.transport,p.validated,false,p.handle,p.revision,p.unusable)
        if(network==next) return
        if(network.revision!=next.revision || !next.canMeasure) a.probes.cancel()
        network=next;a.delays.bind(next);a.checks.sync()
        a.updateRouteChanged()
    }
    fun running(on:Boolean) {
        if(!on) { watch?.close();watch=null;return }
        if(watch!=null) return
        update(SystemLink.current(a))
        watch=NetworkWatch(a,a.handler,::update).also{it.start()}
    }
}
