package local.rain.nativeapp

import android.app.Activity
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.system.OsConstants
import android.widget.TextView
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID

// Debug-only test on an isolated datagram pair. Does not start VpnService,
// change routes, request permissions, or connect to any Internet endpoints.
class DescriptorCheck:Activity() {
    private lateinit var status:TextView
    override fun onCreate(state:Bundle?) {
        super.onCreate(state)
        status=TextView(this).apply {textSize=19f;gravity=android.view.Gravity.CENTER}
        setContentView(status)
        Thread {
            var step="Keystore"
            val result=runCatching {
                val sealed=LinkStore.seal("[\"test\"]","nodes-v1:local")
                check(LinkStore.open(sealed,"nodes-v1:local")=="[\"test\"]")
                check(runCatching {LinkStore.open(sealed,"nodes-v1:other")}.isFailure)
                step="start"
                val name="rain-fd-"+UUID.randomUUID()
                val process=ProcessBuilder(File(applicationInfo.nativeLibraryDir,"libraincheck.so").absolutePath,name).directory(cacheDir).start()
                val timeout=Runnable {process.destroyForcibly()};status.postDelayed(timeout,10000)
                try {
                    val reader=process.inputStream.bufferedReader()
                    step="ready";check(reader.readLine()=="ready 0")
                    val ends=Array(2){java.io.FileDescriptor()}
                    android.system.Os.socketpair(OsConstants.AF_UNIX,OsConstants.SOCK_DGRAM,0,ends[0],ends[1])
                    val pair=ends.map {ParcelFileDescriptor.dup(it).also {_->android.system.Os.close(it)}}
                    pair[1].use {client->
                        step="descriptor"
                        pair[0].use {fd->LocalSocket().use {
                            it.connect(LocalSocketAddress(name,LocalSocketAddress.Namespace.ABSTRACT));deliverDescriptor(it,fd)
                        }}
                        step="stack";val connected=reader.readLine()?:process.errorStream.bufferedReader().readLine()
                        step="stack: $connected";check(connected=="connected")
                        step="packet"
                        val bytes=packet()
                        val poll=android.system.StructPollfd().apply {fd=client.fileDescriptor;events=OsConstants.POLLIN.toShort()}
                        android.system.Os.write(client.fileDescriptor,bytes,0,bytes.size)
                        check(android.system.Os.poll(arrayOf(poll),3000)==1)
                        val data=ByteArray(1500);val n=android.system.Os.read(client.fileDescriptor,data,0,data.size)
                        step="response ($n bytes)"
                        check(n>=bytes.size+16 && data[9]==17.toByte() && data[28]==0x12.toByte() && data[29]==0x34.toByte())
                        check((data[30].toInt() and 128)!=0 && (data[31].toInt() and 15)==0)
                        // Only the current 198.19/16 pool can be looked up. 198.18/16
                        // is reserved for rejecting addresses cached from older versions.
                        check(data[n-4].toInt() and 255==198 && data[n-3].toInt() and 255==19)
                    }
                    "PASS · Keystore, FD, gVisor, DNS"
                } finally {status.removeCallbacks(timeout);process.destroyForcibly()}
            }.getOrElse {"FAIL · $step · ${it.javaClass.simpleName}"}
            runOnUiThread {status.text=result}
        }.start()
    }
    private fun packet():ByteArray {
        val b=ByteBuffer.allocate(55)
        b.putShort(0x4500).putShort(55).putInt(0).putShort(0x4011).putShort(0)
        b.putInt(0xac130001.toInt()).putInt(0xac130002.toInt())
        var sum=0
        for(i in 0..18 step 2) sum+=b.getShort(i).toInt() and 65535
        while(sum>65535) sum=(sum and 65535)+(sum ushr 16)
        b.putShort(10,sum.inv().toShort())
        b.putShort(12345).putShort(53).putShort(35).putShort(0)
        b.putShort(0x1234).putShort(0x0100).putShort(1).putShort(0).putInt(0)
        b.put("\u0004rain\u0004test\u0000".toByteArray()).putShort(1).putShort(1)
        return b.array()
    }
}
