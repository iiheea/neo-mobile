package local.rain.nativeapp

import android.content.Context
import android.net.*
import android.os.Build
import android.os.CancellationSignal
import android.os.Handler
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.net.Inet4Address
import java.net.Inet6Address
import java.util.Base64
import java.util.concurrent.*

internal data class LinkPolicy(
    val handle:Long=0, val dns:List<String> = emptyList(), val privateName:String?=null,
    val encrypted:Boolean=false, val v4:Boolean=false, val v6:Boolean=false,
    val nat64:String?=null, val transport:String="", val validated:Boolean=false,
    val portal:Boolean=false, val blocked:Boolean=false, val metered:Boolean=true,
    val addresses:List<String> = emptyList()
) {
    val privateDns get()=encrypted || !privateName.isNullOrBlank()
    val unusable get()=handle==0L || blocked || portal || (!privateName.isNullOrBlank() && !encrypted) || (!v4 && !v6)
    val status:String? get()=when {
        handle==0L -> "等待系统网络"
        blocked -> "网络访问受限"
        portal -> "请先登录当前网络"
        !privateName.isNullOrBlank() && !encrypted -> "私人 DNS 暂不可用"
        !v4 && !v6 -> "网络尚未就绪"
        !validated -> "系统尚未验证网络"
        else -> null
    }
    // Invalidate measurements even on the same Wi-Fi if DNS or routing changed.
    val revision get()=copy(validated=false,metered=false).hashCode()
    fun writeTo(obj:JSONObject,generation:Long):JSONObject = obj.put("androidDNS",true)
        .put("generation",generation).put("private",privateDns).put("offline",unusable)
        .put("IPv4",v4).put("IPv6",v6).put("NAT64",nat64.orEmpty())
}
internal data class SystemLink(val net:Network?,val policy:LinkPolicy) {
    companion object {
        val missing=SystemLink(null,LinkPolicy())
        fun current(context:Context):SystemLink {
            val cm=context.getSystemService(ConnectivityManager::class.java)
            val net=cm.activeNetwork
            val caps=cm.getNetworkCapabilities(net)
            if(net!=null && caps!=null && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN))
                return from(net,caps,cm.getLinkProperties(net),false)
            // Some firmware reports our own VPN as the default even for this
            // excluded UID. Only use the known bearer during an owned session.
            if(Tunnel.phase!=Catalog.Phase.CONNECTED) return missing
            val prior=Tunnel.bearer?.net
            @Suppress("DEPRECATION")
            val links=cm.allNetworks.mapNotNull { candidate->
                val c=cm.getNetworkCapabilities(candidate)?:return@mapNotNull null
                if(!c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                   !c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) return@mapNotNull null
                from(candidate,c,cm.getLinkProperties(candidate),false).takeIf {it.net!=null}
            }
            return links.firstOrNull{it.net==prior} ?: links.singleOrNull() ?:
                links.singleOrNull {it.policy.validated} ?: missing
        }
        fun from(net:Network?,caps:NetworkCapabilities?,props:LinkProperties?,blocked:Boolean,allowVpn:Boolean=false):SystemLink {
            if(net==null || props==null || caps==null || (!allowVpn && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN))) return missing
            val transport=when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)->"VPN"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)->"Wi-Fi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)->"移动网络"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)->"以太网"
                else->"其他网络"
            }
            val routes=props.routes.filter {it.isDefaultRoute}
            return SystemLink(net,LinkPolicy(net.networkHandle,props.dnsServers.mapNotNull{it.hostAddress},
                if(Build.VERSION.SDK_INT>=28) props.privateDnsServerName else null,
                Build.VERSION.SDK_INT>=28 && props.isPrivateDnsActive,
                routes.any {it.destination.address is Inet4Address},routes.any {it.destination.address is Inet6Address},
                if(Build.VERSION.SDK_INT>=30) props.nat64Prefix?.toString() else null,
                transport,caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL),blocked,
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
                props.linkAddresses.map {it.toString()}.sorted()))
        }
    }
}

// Only the default network for this excluded UID matters. Use the ordered callback
// arguments. Never synchronously re-query ConnectivityManager from a callback.
internal class NetworkWatch(context:Context,private val handler:Handler,private val change:(SystemLink)->Unit) {
    private val cm=context.getSystemService(ConnectivityManager::class.java)
    private val app=context.applicationContext
    private val request=NetworkRequest.Builder()
        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
    private var active=false
    private val legacyBlocked=mutableSetOf<Network>()
    private val refresh=Runnable {
        if(active) {
            val current=SystemLink.current(app)
            val next=if(current.net in legacyBlocked)current.copy(policy=current.policy.copy(blocked=true)) else current
            if(last!=next) {last=next;change(next)}
        }
    }
    private fun scheduleRead() {
        if(!active)return
        handler.removeCallbacks(refresh);handler.postDelayed(refresh,100)
    }
    private val legacy=object:ConnectivityManager.NetworkCallback(){
        override fun onAvailable(network:Network)=scheduleRead()
        override fun onLost(network:Network) {
            if(!active)return
            legacyBlocked.remove(network)
            scheduleRead()
        }
        override fun onBlockedStatusChanged(n:Network,b:Boolean) {
            if(!active)return
            if(b)legacyBlocked.add(n) else legacyBlocked.remove(n)
            scheduleRead()
        }
        override fun onLinkPropertiesChanged(n:Network,p:LinkProperties)=scheduleRead()
        override fun onCapabilitiesChanged(n:Network,c:NetworkCapabilities)=scheduleRead()
    }
    private var selected:Network?=null
    private var link:LinkProperties?=null
    private var caps:NetworkCapabilities?=null
    private var blocked=false
    private var last:SystemLink?=null
    private fun publish() {
        if(!active || (selected!=null && (link==null || caps==null))) return
        val now=SystemLink.from(selected,caps,link,blocked)
        if(last!=now) {last=now;change(now)}
    }
    private val callback=object:ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network:Network) {
            if(!active || network==selected) return
            selected=network;link=null;caps=null;blocked=false
        }
        override fun onCapabilitiesChanged(n:Network,c:NetworkCapabilities) {
            if(n==selected) {caps=c;publish()}
        }
        override fun onLinkPropertiesChanged(n:Network,p:LinkProperties) {
            if(n==selected) {link=p;publish()}
        }
        override fun onBlockedStatusChanged(n:Network,b:Boolean) {
            if(n==selected) {blocked=b;publish()}
        }
        override fun onLost(network:Network) {
            if(network!=selected) return
            selected=null;caps=null;link=null;publish()
        }
    }
    fun start():Boolean {
        if(active)return true
        active=runCatching{
            if(Build.VERSION.SDK_INT>=31) cm.registerBestMatchingNetworkCallback(request,callback,handler)
            else cm.registerNetworkCallback(request,legacy,handler)
        }.isSuccess
        return active
    }
    fun close() {
        if(active) runCatching{cm.unregisterNetworkCallback(if(Build.VERSION.SDK_INT>=31)callback else legacy)}
        handler.removeCallbacks(refresh)
        legacyBlocked.clear()
        active=false;last=null;selected=null;caps=null;link=null
    }
}

// No external socket or DNS fallback. The child may only ask the parent about
// the exact network snapshot it was issued. The queue and pending work are bounded.
internal class WorkerChannel(private val process:Process,initial:SystemLink) {
    private val input:BufferedReader=process.inputStream.bufferedReader()
    data class Binding(val link:SystemLink,val version:Long)
    @Volatile var binding=Binding(initial,1)
        private set
    // Android's resolver installs its own listener on CancellationSignal.
    // Wake the bounded pool ourselves, even if the platform calls neither
    // onAnswer nor onError after a network transition.
    private class Lookup(val target:Binding) {
        val signal=CancellationSignal()
        val result=CompletableFuture<ByteArray?>()
        fun cancel(){
            result.cancel(false)
            signal.cancel()
        }
    }
    private val queries=ConcurrentHashMap.newKeySet<Lookup>()
    @Volatile private var closed=false
    private val lock=Any()
    fun bind(link:SystemLink,version:Long) {
        val current=binding
        if(current.version==version && current.link.policy.revision==link.policy.revision)return
        require(version>current.version)
        val replacement=Binding(link,version)
        binding=replacement
        queries.forEach{if(it.target!==replacement)it.cancel()}
    }
    @Synchronized fun stop() {
        if(closed)return
        closed=true
        process.destroyForcibly()
        RainMemory.stopped(process)
        queries.forEach{it.cancel()}
    }
    fun send(args:JSONObject) {
        val line=(args.toString()+"\n").toByteArray()
        synchronized(lock) {
            check(!closed)
            process.outputStream.apply {write(line);flush()}
        }
    }
    fun readLine():String? {
        while(true) {
            val line=input.readLine()?:return null
            if(line.startsWith("rain-worker ")) {
                line.substringAfter(' ').toIntOrNull()?.takeIf {it>0}?.let {RainMemory.identified(process,it)}
                continue
            }
            if(!line.startsWith("lookup ")) return line
            val parts=line.split(' ',limit=6)
            if(parts.size!=6) continue
            val id=parts[1].toLongOrNull()?:continue
            val version=parts[2].toLongOrNull()?:continue
            val snapshot=binding
            val start=SystemClock.elapsedRealtime()
            val reply=JSONObject().put("op","dns-reply").put("lookupID",id).put("generation",version)
            val job=Runnable {
                val call=Lookup(snapshot)
                queries.add(call)
                try {
                    val link=snapshot.link
                    val network=link.net
                    if(closed || network==null || snapshot!==binding || snapshot.version!=version || link.policy.unusable) return@Runnable
                    val allowance=4600L-(SystemClock.elapsedRealtime()-start)
                    if(allowance<=0) return@Runnable
                    if(Build.VERSION.SDK_INT>=29) {
                        val raw=Base64.getDecoder().decode(parts[5])
                        val answer=rawQuery(network,raw,call,allowance)
                        if(answer!=null) reply.put("answer",Base64.getEncoder().encodeToString(answer))
                    } else {
                        val host=String(Base64.getDecoder().decode(parts[4]),Charsets.US_ASCII)
                        val addresses=if(parts[3]=="1" || parts[3]=="28") network.getAllByName(host).mapNotNull{it.hostAddress} else emptyList()
                        reply.put("addresses",JSONArray(addresses))
                    }
                } catch(_:Exception) {
                    // An empty reply means resolver failure. Never echo exception text.
                } finally {
                    queries.remove(call)
                    call.cancel()
                    if(!closed && snapshot===binding) runCatching{send(reply)}
                }
            }
            try { dnsPool.execute(job) } catch(_:RejectedExecutionException) {
                if(!closed) runCatching{send(reply)}
            }
        }
    }
    // SDK 35 QueryFlag omits IntDef(flag=true). Android documents rawQuery
    // as taking a combination. Keep both flags explicit on older resolvers.
    // https://developer.android.com/reference/android/net/DnsResolver#rawQuery(android.net.Network,byte[],int,java.util.concurrent.Executor,android.os.CancellationSignal,android.net.DnsResolver.Callback)
    @android.annotation.SuppressLint("WrongConstant")
    @android.annotation.TargetApi(29)
    private fun rawQuery(network:Network,raw:ByteArray,call:Lookup,timeout:Long):ByteArray? {
        val done=call.result
        val cancel=call.signal
        if(cancel.isCanceled || done.isCancelled)return null
        DnsResolver.getInstance().rawQuery(network,raw,DnsResolver.FLAG_NO_CACHE_LOOKUP or DnsResolver.FLAG_NO_CACHE_STORE,
            Executor{it.run()},cancel,object:DnsResolver.Callback<ByteArray>{
                override fun onAnswer(answer:ByteArray,rcode:Int){done.complete(answer)}
                override fun onError(error:DnsResolver.DnsException){done.complete(null)}
            })
        return done.get(timeout,TimeUnit.MILLISECONDS)
    }
    private companion object {
        val dnsPool=ThreadPoolExecutor(8,8,3L,TimeUnit.SECONDS,ArrayBlockingQueue(56),ThreadFactory{r->Thread(r,"Rain DNS")}).apply{allowCoreThreadTimeOut(true)}
    }
}
