package local.rain.nativeapp

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.URL
import java.security.cert.Certificate
import java.io.ByteArrayOutputStream
import javax.net.ssl.HttpsURLConnection

class AppReleaseTest {
    private val text=File("src/test/resources/47.rainapp").readText()
    private val next=AppRelease.read(text)
    private val here=CurrentApp(next.id,next.code-1,next.signer,35,setOf("arm64-v8a"),"old")
    private class Reply(val code:Int,val body:ByteArray):HttpsURLConnection(URL("https://test.example/update.rainapp")) {
        var closed=false
        var reads=0
        override fun connect(){}
        override fun disconnect(){closed=true}
        override fun usingProxy()=false
        override fun getCipherSuite()="test"
        override fun getLocalCertificates():Array<Certificate>?=null
        override fun getServerCertificates():Array<Certificate> = emptyArray()
        override fun getResponseCode()=code
        override fun getContentLengthLong()=body.size.toLong()
        override fun getInputStream()=body.inputStream().also{reads++}
    }
    @Test fun metadataAndReleaseIdentity(){
        repeat(10){i->
            assertEquals(UpdateVerdict.NEW,compareRelease(here,next))
            assertEquals(UpdateVerdict.SAME,compareRelease(here.copy(code=next.code,sha=next.sha),next))
            assertEquals(UpdateVerdict.COLLISION,compareRelease(here.copy(code=next.code),next))
            assertEquals(UpdateVerdict.COLLISION,compareRelease(here,next,next.code,"another"))
            assertEquals(UpdateVerdict.STALE,compareRelease(here,next,next.code+1))
            assertEquals(UpdateVerdict.OLD,compareRelease(here.copy(code=next.code+1),next))
            assertEquals(UpdateVerdict.ABI,compareRelease(here,next.copy(abi="x86_64")))
            assertEquals(UpdateVerdict.SDK,compareRelease(here,next.copy(minSdk=40)))
            assertEquals(UpdateVerdict.WRONG_SIGNER,compareRelease(here,next.copy(signer="other")))
            assertEquals(UpdateVerdict.WRONG_PACKAGE,compareRelease(here,next.copy(id="local.neo")))
            assertFalse(next.sameFile(next.copy(sha="corrupt")))
            assertFalse(next.sameFile(next.copy(code=next.code+10)))
            for(s in listOf(text.dropLast(1+i),text+"a\n",text.replace("arm64","arm32"),text.replace(next.version,"0.0.8"))){
                assertTrue(runCatching{AppRelease.read(s)}.isFailure)
            }
        }
    }
    @Test fun trustedChannelIsExplicitAndBounded(){
        val good="https://test.example/updates/approved.rainapp"
        assertNotNull(releaseUrl(good))
        for(s in listOf("",good+"?token=test",good+"#frag","https://a@host/update.txt","http://test.example/file","https://test.example/a/../b","file:///update")){
            assertNull(releaseUrl(s))
        }
        repeat(5){
            for(code in listOf(200,301,302,307,403,404,503)){
                val reply=Reply(code,text.toByteArray())
                val res=runCatching{readChannel(reply,262800){AppRelease.read(it.limited(262800).toString(Charsets.UTF_8))}}
                assertEquals(code==200,res.isSuccess)
                assertEquals(if(code==200)1 else 0,reply.reads)
                assertFalse(reply.instanceFollowRedirects);assertTrue(reply.closed)
            }
            val oversized=Reply(200,ByteArray(262801))
            assertTrue(runCatching{readChannel(oversized,262800){it.read()}}.isFailure)
            assertEquals(0,oversized.reads)
            val out=ByteArrayOutputStream()
            val bytes=ByteArray(120000){it.toByte()}
            assertEquals(120000L to bytes.digestHex(),streamPackage(bytes.inputStream(),out))
            assertArrayEquals(bytes,out.toByteArray())
            assertTrue(runCatching{streamPackage(bytes.inputStream(),null,1900)}.isFailure)
            assertTrue(runCatching{streamPackage(bytes.inputStream(),null){false}}.exceptionOrNull() is InterruptedException)
        }
    }
    @Test fun buildsOfTheSameVersionAreDistinguishableAndNeverShowZeroBytes(){
        assertEquals("0.0.2 (45)",appVersion("0.0.2",45))
        assertNotEquals(appVersion("0.0.2",45),appVersion("0.0.2",46))
        assertEquals("1 KiB",packageSize(1))
        assertEquals("1.0 MiB",packageSize(1048576))
        assertEquals("96.0 MiB",packageSize(MAX_APK))
        for(n in listOf(0L,-1L,MAX_APK+1L))assertTrue(runCatching{packageSize(n)}.isFailure)
    }
}
