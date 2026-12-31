package local.rain.nativeapp

import org.junit.Assert.*
import org.junit.Test

class NetworkEpochTest {
    private val wifi=LinkPolicy(1,listOf("192.0.2.1"),v4=true,transport="Wi-Fi",validated=true)
    @Test fun nodeUpdateDoesNotDependOnAndroidValidationSite() {
        val link=wifi.copy(validated=false)
        val weak=NetworkInfo("Wi-Fi",false,false,link.handle,link.revision)
        assertTrue(allowsUpdate(link,weak,null,true))
        assertTrue(allowsUpdate(link,weak,link,true))
        assertFalse(allowsUpdate(link,weak,null,false))
        assertFalse(allowsUpdate(link,weak.copy(blocked=true),null,true))
        assertFalse(allowsUpdate(link,weak.copy(handle=2),null,true))
        assertFalse(allowsUpdate(link,weak.copy(revision=link.revision+1),null,true))
        assertFalse(allowsUpdate(link,weak,wifi.copy(handle=2),true))
        for(bad in listOf(link.copy(blocked=true),link.copy(portal=true),link.copy(v4=false),link.copy(privateName="dns.invalid"))) {
            assertFalse(allowsUpdate(bad,weak.copy(revision=bad.revision),null,true))
        }
    }
    @Test fun networkAndResolverChangesAreVersioned(){
        repeat(20) {
            val e=NetworkEpoch(wifi)
            assertFalse(e.offer(wifi))
            assertFalse(e.offer(wifi.copy(metered=false)))
            assertTrue(e.offer(wifi.copy(dns=listOf("192.0.2.2"))))
            assertTrue(e.retry(2))
            assertTrue(e.offer(wifi.copy(handle=2)))
            assertFalse(e.ack(2));assertFalse(e.retry(2));assertEquals(1L,e.applied)
            assertTrue(e.ack(3));assertFalse(e.ack(3))
            assertTrue(e.offer(LinkPolicy()))
            assertTrue(e.target.unusable)
            assertTrue(e.offer(wifi))
            assertFalse(e.ack(4));assertTrue(e.ack(5))
            assertTrue(e.offer(wifi.copy(privateName="dns.example")))
            assertTrue(e.target.unusable);assertTrue(e.target.privateDns)
            assertTrue(e.offer(wifi.copy(privateName="dns.example",encrypted=true)))
            assertFalse(e.target.unusable);assertTrue(e.target.privateDns)
            assertTrue(e.retry(7));assertTrue(e.retry(7));assertFalse(e.retry(7))
        }
    }
    @Test fun diagnosticsNeedValidatedPhysicalNetwork() {
        repeat(20) {
            val live=NetworkInfo("Wi-Fi",true,false,17)
            assertTrue(live.canMeasure)
            for(issue in listOf(live.copy(validated=false),live.copy(handle=0),live.copy(transport=""),live.copy(blocked=true)))
                assertFalse(issue.canMeasure)
        }
    }
    @Test fun localProblemsAreNotNodeFailures(){
        repeat(20) {
            for(p in listOf(wifi.copy(portal=true),wifi.copy(blocked=true),wifi.copy(v4=false),LinkPolicy())){
                assertTrue(p.unusable);assertNotNull(p.status)
            }
            assertFalse(wifi.copy(validated=false).unusable)
            assertNotNull(wifi.copy(validated=false).status)
        }
    }
}
