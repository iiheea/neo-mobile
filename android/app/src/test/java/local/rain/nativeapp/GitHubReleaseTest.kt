package local.rain.nativeapp

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.URI
import java.net.URL
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection

class GitHubReleaseTest {
    private val feed=URI(GITHUB_FEED)
    private val document=File("src/test/resources/47.rainapp").readText()
    private val app=AppRelease.read(document)
    private val path="https://github.com/iiheea/neo-mobile/releases/download/v0.1.0/"
    private val versioned=URI(path+"Rain-Android.rainapp")
    private val asset=URI(path+app.name)
    private val cdn="https://release-assets.githubusercontent.com/github-production-release-asset/1431926042/22222222-3333-4444-aaaa-777777777777?example=1"

    @Test fun updateWithinOnePublicVersionKeepsTheInstalledFeedAndSigner() {
        var prior=app
        for(code in 48L..49L) {
            val next=AppRelease.read(File("src/test/resources/$code.rainapp").readText())
            assertEquals(code,next.code)
            assertEquals(app.version,next.version)
            assertEquals(app.signer,next.signer)
            assertEquals(asset,releaseAsset(feed,next))
            val installed=CurrentApp(prior.id,prior.code,prior.signer,35,setOf(prior.abi),prior.sha)
            assertEquals(UpdateVerdict.NEW,compareRelease(installed,next,prior.code,prior.sha))
            val updated=installed.copy(code=next.code,sha=next.sha)
            assertEquals(UpdateVerdict.SAME,compareRelease(updated,next,next.code,next.sha))
            assertEquals(UpdateVerdict.OLD,compareRelease(updated,prior))
            assertFalse(next.sameFile(prior))
            prior=next
        }
    }

    @Test fun officialReleaseAndLegacyPrivateChannel(){
        assertEquals("com.xiaosaik.rain",app.id)
        assertEquals("0.1.0",app.version)
        assertEquals(47L,app.code)
        assertEquals("arm64-v8a",app.abi)
        assertEquals(26,app.minSdk)
        assertEquals(File("../Rain.der").readBytes().digestHex(),app.signer)
        assertEquals(versioned,approvedReleaseRedirect(feed,versioned.toString()))
        assertEquals(URI(cdn),approvedReleaseRedirect(versioned,cdn))
        assertEquals(asset,releaseAsset(feed,app))
        assertEquals(URI(cdn),approvedReleaseRedirect(asset,cdn))
        assertEquals(URI("https://example.com/path/"+app.name),releaseAsset(URI("https://example.com/path/a"),app))
        assertTrue(runCatching{releaseAsset(feed,app.copy(name="Other.apk"))}.isFailure)
        assertTrue(runCatching{releaseAsset(feed,app.copy(version="../main"))}.isFailure)
        assertTrue(runCatching{AppRelease.read(document.replace(app.id,"com.xiaosaik.neo"))}.isFailure)
        assertTrue(runCatching{RulePack.decode(document)}.isFailure)
    }
    @Test fun onlyTheVersionedFeedInThisRepository(){
        for (next in listOf(cdn,asset.toString(),GITHUB_FEED,"/v0.1.0/file","")) {
            assertTrue(next,runCatching{approvedReleaseRedirect(feed,next)}.isFailure)
        }
        val link=versioned.toString()
        for((a,b) in listOf("https" to "http","github.com" to "user@github.com","github.com" to "github.com:443",
            "github.com" to "github.com.example.org","iiheea" to "another","neo-mobile" to "neo",
            "v0.1.0" to "v0.1.0/..","v0.1.0" to "latest","Android" to "Other",
            ".rainapp" to ".rainapp#location",".rainapp" to ".rainapp?id=1")){
            assertTrue(b,runCatching{approvedReleaseRedirect(feed,link.replace(a,b))}.isFailure)
        }
    }
    @Test fun onlyTheExpectedReleaseAssetHostAndRepositoryId(){
        for(from in listOf(URI(cdn),URI("https://example.com/update"),feed,URI(path+"Other.apk"),
            URI(path+"Rain-0.1.1-arm64-v8a.apk"),URI(path.replace("neo-mobile","neo")+app.name))){
            assertTrue(runCatching{approvedReleaseRedirect(from,cdn)}.isFailure)
        }
        for(next in listOf(cdn.replace("https","http"),cdn.replace("release-assets","user@release-assets"),
            cdn.replace(".com/",".com.example/"),cdn.replace("1431926042","14319260420"),
            cdn.replace(".com/",".com:8888/"),cdn.replace("22222222","%2E%2E"),cdn+"#a",
            cdn.substringBefore('?'),cdn+"x".repeat(8192),cdn+"\\other",cdn+"\n")){
            assertTrue(runCatching{approvedReleaseRedirect(asset,next)}.isFailure)
        }
    }
    private class Reply(src:URI,val status:Int, val next:String?):HttpsURLConnection(src.toURL()){
        var closed=0
        override fun connect(){}
        override fun disconnect(){closed++}
        override fun usingProxy()=false
        override fun getCipherSuite()="test"
        override fun getLocalCertificates():Array<Certificate>?=null
        override fun getServerCertificates():Array<Certificate> = emptyArray()
        override fun getResponseCode()=status
        override fun getHeaderField(name:String):String?=if(name=="Location")next else null
        override fun getInputStream():java.io.InputStream=error("Redirect bodies are never used")
    }
    @Test fun redirectsCloseBeforeReconnecting(){
        val r=Reply(feed,302,versioned.toString())
        val reply=readChannel(r,1024,redirect={u->assertEquals(1,r.closed);u}){error("No body")}
        assertFalse(r.instanceFollowRedirects)
        assertEquals(1,r.closed)
        assertEquals(versioned,reply)
        for(bad in listOf(Reply(feed,302,null),Reply(feed,302,cdn),Reply(feed,409,versioned.toString()))){
            assertTrue(runCatching{readChannel(bad,1024,redirect={it}){URI("https://invalid.example/")}}.isFailure)
            assertEquals(1,bad.closed)
        }
    }
}
