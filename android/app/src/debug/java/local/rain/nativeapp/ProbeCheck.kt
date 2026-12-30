package local.rain.nativeapp

import java.net.InetAddress
import java.net.ServerSocket
import org.json.JSONArray

// Debug only: select an in-memory HTTP proxy on the app's own loopback socket.
// Hold CONNECT for 2 s then reject it. No destination connection is attempted.
class ProbeCheck:RainActivity() {
    private var local:ServerSocket?=null
    override fun onCreate(state:android.os.Bundle?) {
        super.onCreate(state)
        check(Tunnel.phase==Catalog.Phase.OFF)
        catalog=Catalog();go(1,true)
        Thread {
            val socket=ServerSocket(0,1,InetAddress.getByName("127.0.0.1"));local=socket
            socket.soTimeout=90000
            val config="""{"type":"http","server":"127.0.0.1","port":${socket.localPort}}"""
            val sealed=LinkStore.seal(JSONArray(listOf(config)).toString(),"nodes-v1:loopback")
            runOnUiThread {
                if(!isDestroyed) {
                    catalog.importFeed("Local",Feed(listOf(Server("Loopback","HTTP","")),null,null,null,0,
                        fingerprint="loopback",sealedNodes=sealed),true)
                    refresh()
                }
            }
            socket.use {
                runCatching {
                    repeat(3) {
                        socket.accept().use {peer->
                            peer.soTimeout=4000
                            val line=peer.getInputStream().bufferedReader().readLine()
                            check(line.startsWith("CONNECT www.gstatic.com:443 "))
                            runOnUiThread {title="CONNECT received"}
                            Thread.sleep(2000)
                            runCatching {peer.getOutputStream().write("HTTP/1.1 503 Offline\r\nConnection: close\r\n\r\n".toByteArray())}
                        }
                    }
                }
            }
        }.start()
    }
    override fun onDestroy() {local?.close();super.onDestroy()}
}
