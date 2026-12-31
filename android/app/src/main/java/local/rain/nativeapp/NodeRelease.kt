package local.rain.nativeapp

import org.json.JSONObject
import java.io.IOException
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

// Redirects from the node and the system transport must pass the same policy.
// No worker can proceed to the next URL until the parent approves it.
internal fun readNodeRelease(
    start:URI, limit:Long, output:OutputStream,
    request:(URI)->Unit, receive:()->String?
):Pair<Long,String> {
    require(limit in 1..MAX_APK)
    val digest=MessageDigest.getInstance("SHA-256")
    val decoder=Base64.getDecoder()
    var bytes=0L
    var current=start
    var hops=0
    request(current)
    while(true) {
        if(Thread.currentThread().isInterrupted)throw InterruptedException()
        val frame=receive()?:throw IOException("Update worker closed")
        when {
            frame.startsWith("redirect ")->{
                require(bytes==0L && ++hops<=2 && frame.length<=11000)
                val location=decoder.decode(frame.substring(9)).toString(Charsets.UTF_8)
                current=approvedReleaseRedirect(current,location)
                request(current)
            }
            frame.startsWith("data ")->{
                require(frame.length<=32773)
                val part=decoder.decode(frame.substring(5))
                bytes+=part.size
                require(part.isNotEmpty() && bytes<=limit)
                output.write(part)
                digest.update(part)
            }
            frame=="complete"->{
                require(bytes>0)
                return bytes to digest.digest().hexString()
            }
            frame=="failed -3"->throw SocketTimeoutException()
            else->throw IOException("Node update failed")
        }
    }
}

internal class UpdateNode(val feed:Feed,val index:Int) {
    val id get()=feed.servers[index].id
}

internal fun CoreWorker.fetchUpdate(
    node:UpdateNode, link:SystemLink, uri:URI, limit:Long, output:OutputStream,
    connected:()->Boolean
):Pair<Long,String> {
    val key=UUID.randomUUID().toString()
    var result:Pair<Long,String>?=null
    val raw=node.feed.outbounds().getString(node.index)
    check(connected())
    run("update",listOf(raw),initial=link) { channel,progress->
        result=readNodeRelease(uri,limit,output,{url->
            check(connected())
            channel.send(JSONObject().put("op","fetch-update").put("key",key)
                .put("updateURL",url.toASCIIString()).put("updateLimit",limit))
        },{
            channel.readLine().also {progress()}
        })
    }
    check(connected())
    return requireNotNull(result)
}
