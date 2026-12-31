package local.rain.nativeapp

// Failure to reach Android's own validation site says nothing about a
// selected proxy. Still honour blocks, captive portals and network changes.
internal fun allowsUpdate(link:LinkPolicy,observed:NetworkInfo,tunnel:LinkPolicy?,throughNode:Boolean):Boolean {
    if(link.unusable || observed.blocked || observed.transport.isEmpty() ||
        observed.handle!=link.handle || observed.revision!=link.revision)return false
    if(tunnel!=null && (tunnel.unusable || tunnel.revision!=link.revision))return false
    return throughNode || (link.validated && observed.canMeasure && tunnel?.validated!=false)
}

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
