package local.rain.nativeapp

import org.junit.Assert.*
import org.junit.Test
import java.net.URI
import java.util.Base64
import javax.net.ssl.HttpsURLConnection
import java.security.cert.Certificate

class RealDataTest {
    @Test fun numericAndBooleanLookingTlsFieldsKeepTheirSpelling() {
        val configs=mutableListOf<String>()
        parseFeed("""proxies:
            |  - {type: vless, server: node.invalid, port: 443, tls: true, servername: on, reality-opts: {short-id: 00123456}}
        """.trimMargin().toByteArray(),configs=configs)
        val node=org.json.JSONObject(configs.single())
        assertEquals("00123456",node.getJSONObject("reality-opts").getString("short-id"))
        assertEquals("on",node.getString("servername"));assertTrue(node.getBoolean("tls"))
    }
    @Test fun onlyShowMeasuredLatency() {
        val node=Node(1,Source(1,"One"),"","n","VLESS")
        assertEquals("—",node.delay)
        node.recordProbe(180);assertEquals("180 ms",node.delay)
        node.recordProbe(-10);assertEquals("—",node.delay)
        node.recordProbe(201);assertEquals("201 ms",node.delay)
        node.recordProbe(0);assertEquals("—",node.delay)
    }
    @Test fun networkDetailsDistinguishIndicatorsFromRegisteredRadio() {
        assertEquals("5G · NR-SA",radioName(20,5,false))
        assertEquals("4G · LTE",radioName(13,0,false))
        assertTrue(radioName(13,3,false).contains("指示"))
        assertTrue(radioName(13,0,true).contains("LTE + NR"))
        assertEquals("未报告",radioName(0,5,false))
        assertEquals("2.4 GHz",wifiBand(2412));assertEquals("5 GHz",wifiBand(5180))
        assertEquals("6 GHz",wifiBand(5955));assertEquals("",wifiBand(-1))
    }
    @Test fun credentialsAndGlobalConfigAreSeparatedFromTheCatalog() {
        val configs=mutableListOf<String>()
        val input="""external-controller: 0.0.0.0:9000
            |proxies:
            |  - {name: West, type: trojan, server: node.invalid, port: 443, password: secret123, ws-opts: {path: /ws}}
            |rules: [MATCH,DIRECT]
        """.trimMargin()
        val meta=parseFeed(input.toByteArray(),configs=configs)
        assertFalse(meta.pack().toString().contains("secret123"))
        val entry=org.json.JSONObject(configs.single())
        assertEquals("secret123",entry.getString("password"));assertEquals("/ws",entry.getJSONObject("ws-opts").getString("path"))
        assertFalse(entry.has("external-controller"));assertFalse(entry.has("rules"))
        val old=meta.pack().apply {while(length()>7) remove(length()-1)}
        assertEquals("",Feed.unpack(old).sealedNodes)
        assertEquals("sealed",Feed.unpack(meta.copy(sealedNodes="sealed").pack()).sealedNodes)
    }
    @Test fun importsRetainNodeOrderAndTranslateSingBoxFields() {
        val configs=mutableListOf<String>()
        parseFeed(encoded("$one\n$two").toByteArray(),configs=configs)
        assertEquals(listOf(one,two),configs);configs.clear()
        parseFeed("""{"outbounds":[{"type":"shadowsocks","server":"host.invalid","server_port":4455,"method":"aes-128-gcm","password":"test"}]}""".toByteArray(),configs=configs)
        val node=org.json.JSONObject(configs.single())
        assertEquals("ss",node.getString("type"));assertEquals(4455,node.getInt("port"));assertEquals("aes-128-gcm",node.getString("cipher"))
    }
    private fun encoded(s:String)=Base64.getEncoder().encodeToString(s.toByteArray())
    private val one="vless://test@node.example.org:443#%E6%97%A5%E6%9C%AC%2001"
    private val two="trojan://test@server.example.org:443#West"
    private val json="""{"outbounds":[{"tag":"UK","type":"shadowsocks","server":"a.example.org","password":"never-save"},{"type":"direct"}]}"""
    private val yaml="""proxies:
        |  - {name: '香港 1', type: trojan, server: test.example.org, port: 443}
        |  - name: West
        |    type: vless
        |    server: west.example.org
        |    port: 443
    """.trimMargin()

    @Test fun particlesFadeGraduallyAtTheSwitch() {
        val stops=(0..64).map {orbOpacity(it/64f)}
        assertEquals(0f,stops.first());assertEquals(1f,stops.last())
        assertTrue(stops.zipWithNext().all {(a,b)->b-a in 0f..0.072f})
        assertTrue(orbOpacity(.30f)<.01f)
        assertTrue(orbOpacity(.45f) in .45f.. .55f)
        assertEquals(1f,orbOpacity(.63f))
    }
    @Test fun particleFrameRotatesWithoutCoveringTheGlyph() {
        val scene=ParticleField();val size=ParticleField.SIZE
        val first=scene.frame(0f).copyOf()
        for(i in 1..64) {
            val pixels=scene.frame((2*Math.PI*i/64).toFloat())
            for(y in -17..17) for(x in -17..17) {
                assertEquals(0,pixels[(size/2+y)*size+size/2+x] ushr 24)
            }
            assertTrue(pixels.count {it ushr 24>24}>500)
            if(i<64) assertFalse(first.contentEquals(pixels))
        }
    }
    @Test fun onlyReportedSubscriptionTrafficCounts() {
        val data=one.toByteArray()
        assertTrue(Catalog(mutableListOf()).sources.isEmpty())
        for(header in listOf(null,"total=1024","upload=123","download=10","upload=9223372036854775807;download=1")) {
            val feed=parseFeed(data,header)
            assertNull(Feed.unpack(feed.pack()).used)
        }
        assertEquals(0L,parseFeed(data,"upload=0; download=0").used)
        assertEquals("1.00 MiB",bytes(1048576))
    }
    @Test fun sourceUsageAndFormatSurviveUpdateAndMigration() {
        val feed=parseFeed(encoded(one).toByteArray(),"Upload=290; DOWNLOAD=160;total=10000")
        assertEquals("Base64",feed.format);assertEquals(290L,feed.upload);assertEquals(160L,feed.download)
        assertEquals("4.5%",quotaPercent(feed.used!!,feed.total!!))
        assertEquals("<0.1%",quotaPercent(1,10000));assertEquals(">99.9%",quotaPercent(9999,10000))
        assertEquals(feed,Feed.unpack(feed.pack()))
        val old=feed.pack().apply {repeat(3){remove(length()-1)}}
        assertEquals(feed.copy(upload=null,download=null,format=""),Feed.unpack(old))
        assertEquals("Clash YAML",parseFeed(yaml.toByteArray()).format)
        assertEquals("JSON",parseFeed(json.toByteArray()).format)
    }
    @Test fun parseDifferentSources() {
        val vmess="vmess://"+encoded("""{"add":"a.example.org","ps":"North"}""")
        val list="$one\n$two\n$vmess"
        for(text in listOf(list,encoded(list))) {
            val feed=parseFeed(text.toByteArray(),"download=200; upload=1; total=4096; expire=1800000000")
            assertEquals(listOf("日本 01","West","North"),feed.servers.map {it.label})
            assertEquals("jp",feed.servers.first().flag)
            assertEquals(201L,feed.used);assertEquals(4096L,feed.total);assertEquals(1800000000L,feed.expiry)
            assertEquals(feed,Feed.unpack(feed.pack()))
            assertFalse(feed.pack().toString().contains("example.org"))
        }
        val j=parseFeed(json.toByteArray());assertEquals("UK",j.servers.single().label)
        assertFalse(j.pack().toString().contains("never-save"))
        val y=parseFeed(yaml.toByteArray());assertEquals(2,y.servers.size);assertEquals("hk",y.servers.first().flag)
        assertNull(y.used);assertNull(y.total);assertNull(y.expiry)
    }
    @Test fun updateAndReload() {
        val c=Catalog(mutableListOf())
        val src=c.importFeed("a",parseFeed("$one\n$two".toByteArray()),true)
        val original=c.items(src).first();c.select(original);c.stars.add(original.id)
        c.importFeed("b",parseFeed("$two\n$one".toByteArray()),true,src)
        assertEquals(original.id,c.current?.id);assertEquals(original.id,c.filtered(onlyStars=true).single().id)
        val restored=Catalog(mutableListOf(src.copy(feed=Feed.unpack(src.feed!!.pack()))))
        assertEquals(c.filtered().map{it.id},restored.filtered().map{it.id})
        c.importFeed("b",parseFeed(two.toByteArray()),true,src)
        assertTrue(c.stars.isEmpty());assertEquals("节点 01",c.current?.name);assertEquals("West",c.current?.sourceLabel)
        c.change(src,false);assertNull(c.current)
    }
    @Test fun invalidInput() {
        for(value in listOf("","<html>error</html>","direct://bad","{\"proxies\":[]}","vless://missing-port")) {
            assertTrue(runCatching {parseFeed(value.toByteArray())}.isFailure)
        }
        assertTrue(runCatching{readBounded(ByteArray(MAX_FEED+1).inputStream())}.isFailure)
        assertNull(httpsAddress("http://example.org"));assertNull(httpsAddress("https://u:p@example.org"))
        assertNull(parseFeed(one.toByteArray(),"upload=10;download=-1; total=0;expire=0").used)
        val bulk=List(1500){"vless://test@example.org:443#$it"}.joinToString("\n")
        val c=Catalog(mutableListOf());c.importFeed("a",parseFeed(bulk.toByteArray()),true)
        c.importFeed("b",parseFeed(two.toByteArray()),true)
        assertEquals(1501,c.filtered().map{it.id}.toSet().size)
    }
    private inner class Response(uri:URI,val status:Int,val redirect:String?=null):HttpsURLConnection(uri.toURL()) {
        var closed=false
        override fun connect() {}
        override fun disconnect() {closed=true}
        override fun usingProxy()=false
        override fun getCipherSuite()="test"
        override fun getLocalCertificates():Array<Certificate>?=null
        override fun getServerCertificates():Array<Certificate> = emptyArray()
        override fun getResponseCode()=status
        override fun getHeaderField(name:String?)=when(name) {"Location"->redirect;"Subscription-Userinfo"->"upload=3;download=4";else->null}
        override fun getInputStream()=one.byteInputStream()
    }
    @Test fun downloadContractWithLocalResponses() {
        val uri=URI("https://example.org/sub")
        val responses=mutableListOf<Response>()
        val result=fetchSubscription(uri) {url->
            val reply=if(url==uri) Response(url,302,"/new") else Response(url,200)
            responses+=reply;reply
        }
        assertEquals(7L,result.used);assertEquals(2,responses.size)
        assertTrue(responses.all {it.closed && !it.instanceFollowRedirects && !it.useCaches})
        for(next in listOf("http://example.org/","https://other.example.org/","https://example.org:8443/","/loop")) {
            assertTrue(runCatching{fetchSubscription(uri){Response(it,302,next)}}.isFailure)
        }
        assertTrue(runCatching{fetchSubscription(uri){Response(it,403)}}.isFailure)
    }
}
