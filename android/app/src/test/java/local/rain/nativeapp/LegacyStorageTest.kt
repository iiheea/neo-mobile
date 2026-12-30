package local.rain.nativeapp

import org.json.JSONArray
import org.junit.Test
import org.junit.Assert.*

// Exercise only the two serialized shapes accepted by build 20. No production
// preference, credential, or AndroidKeyStore entry is used by these fixtures.
class LegacyStorageTest {
    private fun row(extended:Boolean,count:Int):JSONArray {
        val nodes=JSONArray()
        repeat(count) {i->
            nodes.put(JSONArray().put("Tokyo $i").put("Trojan").put("jp").put(-1-i))
        }
        val data=JSONArray().put(nodes).put(5L).put(100L).put(-1L).put(1000L)
            .put("opaque-link").put("local-test").put("opaque-nodes").put(1L).put(4L).put("Clash YAML")
        val s=JSONArray().put(6).put("测试订阅").put(true)
        if(extended)repeat(3){s.put("legacy")}
        return s.put(data)
    }
    @Test fun readOldSourceLayoutsWithoutReassigningIds() {
        for(extended in listOf(true,false))repeat(10) {run->
            val count=if(run==9)3000 else 3
            val original=row(extended,count).toString()
            val src=Source.read(JSONArray(original))
            val catalog=Catalog(mutableListOf(src))
            catalog.stars+=setOf(-1,-count)
            catalog.select(requireNotNull(catalog.enabledNode(-count)))
            assertEquals(-count,catalog.current?.id)
            assertEquals(6,src.id)
            assertTrue(src.enabled)
            assertNull(src.previous)
            val packed=src.stored()
            assertEquals(4,packed.length())
            assertEquals(src,Source.read(packed))
            val f=requireNotNull(src.feed)
            assertEquals(count,f.servers.size)
            assertEquals("opaque-nodes",f.sealedNodes)
            assertEquals("opaque-link",f.sealedLink)
            assertEquals("local-test",f.fingerprint)
            assertEquals(setOf(-1,-count),catalog.stars)
            val new=Source.read(JSONArray(original))
            assertEquals(src,new)
            assertEquals(100L,new.feed?.total)
        }
    }
    @Test fun incompleteRowsAreRejectedBeforeReplacement(){
        for(extended in listOf(true,false))repeat(5) {i->
            val source=row(extended,3).toString()
            val cut=source.length*(i+1)/6
            assertTrue(runCatching{Source.read(JSONArray(source.take(cut)))}.isFailure)
            assertEquals(3,Source.read(JSONArray(source)).feed?.servers?.size)
        }
    }
}
