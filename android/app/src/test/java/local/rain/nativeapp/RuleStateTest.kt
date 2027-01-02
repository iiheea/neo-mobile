package local.rain.nativeapp

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

class RuleStateTest {
    @Test fun previewUsesTheEffectiveRouteAndStillAllowsPersonalRules(){
        assertTrue(customizableSite(5))
        assertEquals("网站规则 · 节点",previewRoute(5,false,null,false))
        assertEquals("直连 · 已记住",previewRoute(5,false,"direct",false))
        assertEquals("节点 · 仅本次",previewRoute(5,false,"node",true))
        assertEquals("扩展规则 · 节点",previewRoute(5,true,null,false))
        assertTrue(customizableSite(0))
        assertTrue(previewRoute(0,false,null,false).contains("自动选择"))
        assertEquals("保护规则 · 节点",previewRoute(3,false,"direct",false))
        assertEquals("国内规则 · 直连",previewRoute(2,false,"node",true))
        for(code in listOf(-1,1,2,3,4,6,Int.MAX_VALUE))assertFalse(customizableSite(code))
    }
    @Test fun olderNodePacksMayOverlapBuiltInNodesButNotLocalOrSharedRules(){
        assertTrue(compatibleNodePack(intArrayOf(0,3,5)))
        assertTrue(compatibleNodePack(intArrayOf(3,3)))
        for(code in listOf(-1,1,2,4,6,Int.MAX_VALUE))assertFalse(compatibleNodePack(intArrayOf(5,code,3)))
    }
    @Test fun addressInputRetainsOnlyAValidatedHost(){
        for(input in listOf("www.example.org"," HTTPS://WWW.Example.org:443/abc?a=123#r ",
            "www.example.org/news?x=1","http://www.example.org:80/a","www.example.org.")){
            assertEquals("www.example.org",websiteHost(input))
        }
        assertEquals(siteName("例子.com"),websiteHost("https://例子.com/资料"))
        for(input in listOf("mailto:name@example.org","file:///test.org","https://a@b.org",
            "https://example.org:0","https://example.org:65536","bad domain.com","https://*.sample.org",
            "https://bad%40host.org","https://192.0.2.1/","a.org\\b.org","https://a.org/\nb.org","/test.org")){
            assertNull(input,websiteHost(input))
        }
        assertNull(siteName("https://www.example.org"))
    }
    private fun pack(n:Int)=RulePack.decode(File("src/test/resources/$n.rainrules").readText())
    @Test fun namesHaveOneMeaning(){
        for(h in listOf("EXAMPLE.com."," example.COM ","example。com"))assertEquals("example.com",siteName(h))
        assertEquals("xn--fsqu00a.example",siteName("例子.example."))
        for(h in listOf("",".","a","a..net","*.com","0.0.0.0","255.255.255.256","a..","www.google.com..","[::1]","x.a",
            "user@a.example","a.example:443","x?y.com","a.example/x","https://a.example","-a.example","foo_.bar","a..b","xn--.example",
            "a".repeat(64)+".example","a.a".repeat(86),"faß.de","local","127.1","www.example%00.org"))assertNull(h,siteName(h))
    }
    @Test fun packageBoundaries(){
        val a=pack(1);val b=pack(2)
        assertEquals(15,a.hosts.size)
        assertEquals(20,b.hosts.size)
        assertTrue(b.hosts.containsAll(a.hosts))
        assertTrue(runCatching{SignedData.fields(a.source,"APP")}.isFailure)
        repeat(10){n->
            for(s in listOf(a.source.dropLast(n+1),a.source.replace("airtable.com","a.example.com"),
                "Z".repeat(n+1)+a.source.drop(n+1),a.source+b.source,a.source.replace("Rain-20-exact","Rain-19-exact"),b.source.replace("\n2\n","\n1\n"))){
                assertTrue(runCatching{RulePack.decode(s)}.isFailure)
            }
            assertTrue(runCatching{RouteConfig(b,mapOf(b.hosts[n] to "direct"))}.isFailure)
        }
    }
    @Test fun bundledPackIsOptionalAndReversible(){
        val next=RulePack.decode(File("src/main/assets/local.rainrules").readText())
        val prior=pack(2)
        assertEquals(3L,next.v)
        assertEquals(60,next.hosts.size)
        assertTrue(next.hosts.containsAll(prior.hosts))
        assertEquals(40,(next.hosts-prior.hosts.toSet()).size)
        val before=RuleState().applyPack(prior,100)
        for(h in next.hosts){
            assertEquals(h,siteName(h.uppercase(java.util.Locale.ROOT)+"."))
            assertTrue("scope-check.$h" !in next.hosts && "$h.outside.example" !in next.hosts)
            assertTrue(runCatching{RouteConfig(next,mapOf(h to "direct"))}.isFailure)
        }
        val selected=before.applyPack(next,200)
        assertEquals(selected,RuleState.read(selected.encode()))
        val back=selected.applyPack(prior,300,true)
        assertEquals(before.current,back.current)
        assertEquals(3L,back.highest)
        assertEquals(next,back.applyPack(next,400).current.pack)
        assertTrue(runCatching{selected.applyPack(prior,300)}.isFailure)
        assertTrue(runCatching{RulePack.decode(next.source.replace("miro.com","miro.example"))}.isFailure)
        assertEquals(RulePack.builtin,selected.applyPack(RulePack.builtin,300,true).current.pack)
    }

    @Test fun oldStateSurvivesInterruptedUpdate(){
        val folder=Files.createTempDirectory("rain-rules")
        val path=folder.resolve("rules").toFile()
        val file=RuleStorage(path)
        try{
            val zero=file.read()
            val a=zero.applyPack(pack(1),1)
            val b=a.applyPack(pack(2),2)
            file.save(zero,a)
            repeat(10){
                for(reason in listOf("power","space")){
                    assertTrue(runCatching{file.save(a,b){throw IOException(reason)}}.isFailure)
                    assertEquals(a,file.read());assertEquals(1,folder.toFile().listFiles()!!.size)
                }
                assertTrue(runCatching{b.applyPack(a.current.pack,3)}.isFailure)
                assertTrue(runCatching{b.applyPack(pack(2),3)}.isFailure)
                assertTrue(runCatching{a.copy(highest=2,digest="0".repeat(64)).applyPack(pack(2),3)}.isFailure)
            }
            file.save(a,b)
            assertTrue(runCatching{file.save(a,zero)}.isFailure)
            assertEquals(b,file.read())
            val back=b.applyPack(b.previous!!,3,true)
            file.save(b,back)
            assertEquals(a.current,file.read().current)
            val built=back.applyPack(RulePack.builtin,4,true)
            file.save(back,built)
            assertEquals(0,file.read().current.pack.v)
            assertTrue(runCatching{built.applyPack(pack(1),5)}.isFailure)
            assertEquals(b.current,built.applyPack(pack(2),5).current)
            path.writeText("{")
            assertTrue(runCatching{file.read()}.isFailure)
            assertTrue(runCatching{file.save(zero,b)}.isFailure)
            assertEquals("{",path.readText())
        }finally{path.delete();Files.delete(folder)}
    }
}
