package local.rain.nativeapp

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import java.net.URI
import java.net.SocketTimeoutException
import java.io.InputStream
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection

class FeedReviewTest {
    private fun sample(fingerprint:String="source",name:String="Tokyo")=Feed(
        listOf(Server(name,"Trojan","jp",-1),Server("Sweden","Trojan","se",-2)),
        null,null,null,123,"sealed-url",fingerprint,"sealed-data")
    @Test fun authorityIncludesSourceAndActualConfig() {
        val feed=sample()
        val s=Source(1,"source",true,feed)
        val node=Catalog(mutableListOf(s)).current!!
        repeat(10) {
            val ref=BackupRef.create(node,feed,"raw-secret")
            assertTrue(ref.matches(node,feed,"raw-secret"))
            assertFalse(ref.matches(node,feed,"new"))
            assertFalse(ref.matches(node,feed.copy(fingerprint="changed"),"raw-secret"))
            assertFalse(ref.matches(node.copy(flag="at"),feed,"raw-secret"))
            assertFalse(ref.matches(node.copy(source=s.copy(id=2)),feed,"raw-secret"))
            assertFalse(ref.matches(node.copy(source=s.copy(enabled=false)),feed,"raw-secret"))
            val encoded=BackupRef.encode(listOf(ref,ref.copy(node=-2)))
            assertFalse(encoded.contains("raw-secret"))
            assertEquals(listOf(ref,ref.copy(node=-2)),BackupRef.decode(encoded))
            assertTrue(BackupRef.decode("[").isEmpty())
            assertTrue(runCatching{BackupRef.encode(listOf(ref,ref))}.isFailure)
            assertTrue(runCatching{BackupRef.encode(List(3){i->ref.copy(node=i)})}.isFailure)
        }
    }
    private open class Reply(uri:URI,val test:String):HttpsURLConnection(uri.toURL()){
        var closed=false
        override fun connect(){}
        override fun disconnect(){closed=true}
        override fun usingProxy()=false
        override fun getCipherSuite()="test"
        override fun getLocalCertificates():Array<Certificate>?=null
        override fun getServerCertificates():Array<Certificate> = emptyArray()
        override fun getResponseCode()=when(test){"redirect"->302;"timeout"->throw SocketTimeoutException();else->200}
        override fun getHeaderField(k:String?)=if(k=="Location")"https://other.example/" else null
        override fun getInputStream():InputStream=when(test){
            "empty" -> ""
            "truncated" -> "{"
            "partial" -> "trojan://password@example.org:443#Tokyo\ntrojan://no-port"
            "same" -> "trojan://changed@example.org:443#Tokyo"
            else -> error("should not download")
        }.byteInputStream()
    }
    @Test fun rejectBadFeedsAndKeepOldRevision() {
        val uri=URI("https://original.example/sub")
        repeat(5) {
            val feed=sample()
            val s=Source(1,"feed",true,feed)
            val catalog=Catalog(mutableListOf(s))
            catalog.stars.add(-2)
            val old=s.stored().toString()
            for(test in listOf("timeout","redirect","empty","truncated","partial","same","cancel","disable")) {
                val reply=Reply(uri,test)
                when(test) {
                    "disable" -> assertTrue(s.enabled)
                    "cancel" -> {
                        Thread.currentThread().interrupt()
                        try{assertTrue(runCatching{fetchSubscription(uri){reply}}.exceptionOrNull() is InterruptedException)}
                        finally{Thread.interrupted()}
                    }
                    "partial","same" -> {
                        val next=fetchSubscription(uri){reply}
                        val retained=matchRefresh(feed.servers,next.servers,{"before"},{"after"}).retainedIds()
                        assertTrue(retained.isEmpty())
                        val diff=FeedDiff.check(feed,next,retained,0)
                        assertTrue(diff.confirm)
                        if(test=="partial")assertEquals(1,diff.skipped)
                    }
                    else -> assertTrue(runCatching{fetchSubscription(uri){reply}}.isFailure)
                }
                if(test!="cancel" && test!="disable")assertTrue(reply.closed)
                assertEquals(old,s.stored().toString())
                assertEquals(setOf(-2),catalog.stars)
            }
            catalog.importFeed("feed",feed.copy(servers=listOf(feed.servers.first()),updated=234),true,s)
            val stored=Source.read(JSONArray(s.stored().toString()))
            val restored=Catalog(mutableListOf(stored))
            val later=restored.importFeed("other",sample("second"),true)
            assertTrue(restored.items(later).all{it.id < -2})
            restored.restore(stored,stored.previous!!)
            assertEquals(setOf(-2),restored.stars)
            assertEquals(listOf(-1,-2),restored.items(stored).map{it.id})
            assertEquals(123L,stored.feed!!.updated)
            assertEquals(234L,stored.previous!!.feed.updated)
        }
    }
    @Test fun refreshKeepsLastDistinctRevisionAcrossReopen(){
        val original=sample()
        val s=Source(1,"source",true,original)
        val c=Catalog(mutableListOf(s))
        c.stars+=-2
        val unchanged=setOf(-1,-2)
        val first=original.copy(used=300,updated=888,sealedNodes="fresh-ciphertext")
        c.importFeed(s.name,first,true,s,unchanged)
        assertNull(s.previous)
        val changed=first.copy(used=400,updated=990,sealedNodes="different-node")
        c.importFeed(s.name,changed,true,s,setOf(-1))
        repeat(10){i->
            val next=changed.copy(used=500L+i,updated=1000L+i,sealedNodes="encrypted-$i",ignored=1)
            val diff=FeedDiff.check(s.feed,next,unchanged,0)
            assertTrue(diff.confirm)
            assertFalse(diff.newRevision(s.feed))
            assertFalse(diff.message(false).contains("保留上一版"))
            c.importFeed(s.name,next,true,s,unchanged)
            assertEquals(next.updated,s.feed?.updated)
            assertEquals(next.used,s.feed?.used)
            assertEquals(first,s.previous?.feed)
        }
        val data=Source.read(JSONArray(s.stored().toString()))
        val reopened=Catalog(mutableListOf(data))
        reopened.restore(data,requireNotNull(data.previous))
        assertEquals(first,data.feed)
        assertEquals(1009L,data.previous?.feed?.updated)
        assertEquals(setOf(-2),reopened.stars)
        assertEquals(-1,reopened.current?.id)
    }
    @Test fun revisionsIncludeAddedNodesChangedRegionsAndNewSources(){
        val original=sample()
        val plus=original.copy(servers=original.servers+Server("Third","Trojan","jp",-3))
        val kept=setOf(-1,-2)
        assertTrue(FeedDiff.check(original,plus,kept,0).newRevision(original))
        assertTrue(FeedDiff.check(original,original.copy(fingerprint="different"),kept,0).newRevision(original))
        val moved=original.servers.map{it.copy(flag="us")}
        assertTrue(matchRefresh(original.servers,moved,{"same"},{"same"}).retainedIds().isEmpty())
        assertFalse(FeedDiff.check(null,plus,emptySet(),0).newRevision(null))
    }
    @Test fun temporaryChoiceIsNeverSavedInRevision(){
        val first=sample()
        val s=Source(1,"source",true,first)
        val catalog=Catalog(mutableListOf(s))
        catalog.select(catalog.items(s)[1])
        catalog.importFeed(s.name,first.copy(updated=300),true,s,setOf(-2),preferred=-1)
        assertEquals(-1,s.previous?.selected)
        catalog.restore(s,requireNotNull(s.previous))
        assertEquals(-1,catalog.current?.id)
        catalog.importFeed(s.name,first.copy(updated=400),true,s,setOf(-2),preferred=-100)
        assertNull(s.previous?.selected)
    }
    @Test fun cancelledSubscriptionReleasesBlockedReadOnce(){
        val uri=URI("https://original.example/sub")
        val worker=java.util.concurrent.Executors.newSingleThreadExecutor()
        val seconds=java.util.concurrent.TimeUnit.SECONDS
        try {
            repeat(10) {
                val reading=java.util.concurrent.CountDownLatch(1)
                val released=java.util.concurrent.CountDownLatch(1)
                val calls=java.util.concurrent.atomic.AtomicInteger()
                val pending=HttpsRequest()
                val reply=object:Reply(uri,"same"){
                    override fun disconnect(){calls.incrementAndGet();released.countDown()}
                    override fun getInputStream():InputStream {
                        reading.countDown()
                        check(released.await(3,seconds))
                        return super.getInputStream()
                    }
                }
                val finished=worker.submit<Boolean>{
                    runCatching{fetchSubscription(uri,request=pending){reply}}.exceptionOrNull() is InterruptedException
                }
                assertTrue(reading.await(2,seconds))
                pending.cancel();pending.cancel()
                assertTrue(finished.get(3,seconds))
                assertEquals(1,calls.get())
                val next=Reply(uri,"same")
                assertEquals(1,worker.submit<Int>{fetchSubscription(uri){next}.servers.size}.get(2,seconds))
                assertTrue(next.closed)
                val before=HttpsRequest()
                val rejected=Reply(uri,"same")
                assertTrue(runCatching{fetchSubscription(uri,request=before){before.cancel();rejected}}.exceptionOrNull() is InterruptedException)
                assertTrue(rejected.closed)
            }
        } finally {worker.shutdownNow()}
    }
}
