package local.rain.nativeapp

import javax.net.ssl.HttpsURLConnection

// A thread interrupt alone cannot reliably stop an Android HTTPS read.
// A cancelled request must never take ownership of the next operation.
internal class HttpsRequest {
    private var cancelled=false
    private var active:HttpsURLConnection?=null
    fun attach(connection:HttpsURLConnection) {
        synchronized(this){
            if(!cancelled){check(active==null);active=connection;return}
        }
        connection.disconnect()
        throw InterruptedException()
    }
    @Synchronized fun ensureActive(){
        if(cancelled || Thread.currentThread().isInterrupted)throw InterruptedException()
    }
    fun release(connection:HttpsURLConnection){
        synchronized(this){if(active!==connection)return;active=null}
        connection.disconnect()
    }
    fun cancel(){
        val current=synchronized(this){
            cancelled=true
            active.also{active=null}
        }?:return
        Thread({runCatching{current.disconnect()}},"rain-cancel-https").apply{isDaemon=true;start()}
    }
}
