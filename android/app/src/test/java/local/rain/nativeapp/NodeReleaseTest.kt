package local.rain.nativeapp

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.net.SocketTimeoutException
import java.util.Base64

class NodeReleaseTest {
    private val feed=URI(GITHUB_FEED)
    private val manifest=File("src/test/resources/48.rainapp").readBytes()
    private val next=AppRelease.read(manifest.toString(Charsets.UTF_8))
    private val versioned="https://github.com/iiheea/neo-mobile/releases/download/v0.1.0/Rain-Android.rainapp"
    private val asset="https://release-assets.githubusercontent.com/github-production-release-asset/1431926042/22222222-3333-4444-aaaa-777777777777?example=1"
    private fun data(bytes:ByteArray)="data "+Base64.getEncoder().encodeToString(bytes)
    private fun redirect(url:String)="redirect "+Base64.getEncoder().encodeToString(url.toByteArray())

    @Test fun coldStateLivesForOneProcessAndOnlyVerifiedUpdatesCanSetTheDot() {
        val session=StartupUpdate()
        assertTrue(session.pending)
        for(v in UpdateVerdict.entries.filter{it!=UpdateVerdict.NEW && it!=UpdateVerdict.SAME}) {
            assertTrue(runCatching { session.accept(v,next) }.isFailure)
            assertNull(session.available)
        }
        session.accept(UpdateVerdict.NEW,next)
        session.finished()
        assertFalse(session.pending)
        assertEquals(next,session.available)
        session.accept(UpdateVerdict.SAME,next)
        assertNull(session.available)
        assertTrue(StartupUpdate().pending)
        assertFalse(StartupUpdate().apply {finished()}.pending)
    }
    @Test fun signedManifestThroughBothApprovedRedirects() {
        val chunks=listOf(redirect(versioned),redirect(asset),data(manifest.copyOfRange(0,56)),
            data(manifest.copyOfRange(56,manifest.size)),"complete").iterator()
        val requests=mutableListOf<URI>()
        val sink=ByteArrayOutputStream()
        val info=readNodeRelease(feed,262800,sink,{requests+=it},{chunks.next()})
        assertEquals(listOf(feed,URI(versioned),URI(asset)),requests)
        assertEquals(manifest.size.toLong() to manifest.digestHex(),info)
        assertEquals(next,AppRelease.read(sink.toString("UTF-8")))
    }
    @Test fun apkBytesStayBoundedAndHashIsForRawBytes() {
        val apk=releaseAsset(feed,next)
        val bytes=ByteArray(24*1024){it.toByte()}
        val empty=ByteArrayOutputStream()
        val frames=listOf(redirect(asset),data(bytes),data(bytes),"complete").iterator()
        val written=readNodeRelease(apk,2L*bytes.size,empty,{}, {frames.next()})
        assertEquals(2L*bytes.size to (bytes+bytes).digestHex(),written)
        assertArrayEquals(bytes+bytes,empty.toByteArray())
    }
    @Test fun progressUsesBytesWrittenAndCannotReportOversizeOrFailedWrites() {
        val sink=ByteArrayOutputStream()
        val seen=mutableListOf<Int>()
        val out=UpdateOutput(sink,4096,seen::add)
        repeat(2048){out.write(3)}
        assertEquals((1..50).toList(),seen)
        assertThrows(IllegalArgumentException::class.java){out.write(ByteArray(2049))}
        assertEquals(2048,sink.size())
        out.write(ByteArray(2050),1,2048)
        assertEquals(4096,sink.size())
        assertEquals(100,seen.last())
        assertEquals(51,seen.size)
        val broken=object:java.io.OutputStream(){
            override fun write(b:Int){throw java.io.IOException()}
        }
        val failed=UpdateOutput(broken,1){fail("failed write advanced progress")}
        assertThrows(java.io.IOException::class.java){failed.write(1)}
    }
    @Test fun rejectInterruptedOversizeAndUnexpectedResponses() {
        val chunk=data(byteArrayOf(1,2,3))
        for(bad in listOf(listOf("complete"),listOf(chunk),listOf("data ","complete"),
            listOf(chunk,chunk,"complete"),listOf("data ###","complete"),
            listOf(redirect(asset),chunk,"complete"),listOf(redirect(versioned),redirect(versioned)),
            listOf(chunk,redirect(versioned)),listOf("failed -6"),listOf("failed -3"),
            listOf(redirect(versioned),redirect(asset),redirect(asset)),listOf("data "+"a".repeat(32769)))) {
            val sink=ByteArrayOutputStream()
            val frames=bad.iterator()
            val error=runCatching {
                readNodeRelease(feed,5,sink,{}, {if(frames.hasNext())frames.next() else null})
            }.exceptionOrNull()
            assertNotNull(error)
            if(bad.first()=="failed -3")assertTrue(error is SocketTimeoutException)
            assertTrue(sink.size()<=5)
        }
    }
}
