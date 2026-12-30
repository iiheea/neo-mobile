package local.rain.nativeapp

/** A callback is a proposal until the worker acknowledges that exact version. */
internal class NetworkEpoch(initial:LinkPolicy) {
    var target=initial
        private set
    var issued=1L
        private set
    var applied=1L
        private set
    var retries=0
        private set
    val pending get()=issued!=applied
    fun offer(new:LinkPolicy):Boolean {
        val changed=target.copy(validated=new.validated,metered=new.metered)!=new
        target=new
        if(changed){issued++;retries=0}
        return changed
    }
    fun ack(version:Long):Boolean {
        if(version!=issued || !pending) return false
        applied=version
        return true
    }
    fun retry(version:Long):Boolean {
        if(version!=issued || !pending || retries>=2) return false
        retries++
        return true
    }
}
