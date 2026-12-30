package local.rain.nativeapp

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class NodeLabelsTest {
    private val links="""trojan://example@a.invalid:443#🇺🇸%20neo
        |trojan://example@b.invalid:443#🇯🇵%20neo
        |trojan://example@c.invalid:443#🇦🇹%20奥地利""".trimMargin()
    private val expected=listOf("美国 · neo","日本 · neo","奥地利")

    @Test fun emojiOnlyDistinctionSurvivesImportAndReopening() {
        val yaml="""proxies:
            |  - {type: trojan, server: a.invalid, port: 443, name: '🇺🇸 neo'}
            |  - {type: trojan, server: b.invalid, port: 443, name: '🇯🇵 neo'}
            |  - {type: trojan, server: c.invalid, port: 443, name: '🇦🇹 奥地利'}""".trimMargin()
        val json="""[{"type":"trojan","tag":"🇺🇸 neo","server":"a.invalid"},
            {"type":"trojan","tag":"🇯🇵 neo","server":"b.invalid"},
            {"type":"trojan","tag":"🇦🇹 奥地利","server":"c.invalid"}]"""
        for(data in listOf(links,yaml,json,Base64.getEncoder().encodeToString(links.toByteArray()))) {
            val catalog=Catalog()
            val source=catalog.importFeed("Test",parseFeed(data.toByteArray()),true)
            val original=source.stored().toString()
            assertEquals(expected,catalog.items(source).map{it.name})
            assertEquals(listOf("us","jp","at"),catalog.filtered().map{it.flag})
            assertEquals(2,catalog.filtered("neo").size)
            assertEquals("日本 · neo",catalog.filtered("日本").single().name)
            val reopened=Source.read(JSONArray(original))
            assertEquals(expected,Catalog(mutableListOf(reopened)).items(reopened).map{it.name})
            assertEquals(original,reopened.stored().toString())
        }
    }
    @Test fun build47SelectionStarsAndBackupStayWithCountryOnReorder() {
        val source=Source(1,"Test",true,Feed(listOf(Server("neo","Trojan","us",-7),
            Server("neo","Trojan","jp",-8)),null,null,null,1,fingerprint="fixture"))
        val old=requireNotNull(source.feed)
        val before=Node(-8,source,"jp","neo","Trojan")
        val ref=BackupRef.create(before,old,"jp-configuration")
        val catalog=Catalog(mutableListOf(source))
        catalog.select(catalog.items(source).last())
        catalog.stars.add(-8)
        val next=old.copy(servers=old.servers.reversed().map{it.copy(id=0)})
        val kept=retainedNodeIds(old.servers,next.servers){i,j->i!=j}
        assertEquals(setOf(-8,-7),kept)
        catalog.importFeed("Test",next,true,source,kept)
        assertEquals(-8,catalog.current?.id)
        assertEquals("日本 · neo",catalog.current?.name)
        assertEquals("jp",catalog.filtered(onlyStars=true).single().flag)
        assertTrue(ref.matches(catalog.current!!,source.feed!!,"jp-configuration"))
        assertFalse(ref.matches(catalog.current!!,source.feed!!,"another-configuration"))
        assertEquals(setOf(-7),retainedNodeIds(old.servers,next.servers){_,j->j==1})
        catalog.importFeed("Test",next.copy(servers=next.servers.drop(1)),true,source,setOf(-7))
        assertTrue(catalog.stars.isEmpty())
        assertEquals("us",catalog.current?.flag)
    }
    @Test fun preserveDescriptiveNamesAndHandleRemainingCollisionsLocally() {
        for(label in listOf("Tokyo","日本 01","JP-02","大阪"))assertEquals(label,Regions.displayLabel(label,"jp"))
        assertEquals("日本",Regions.displayLabel("🇯🇵","jp"))
        assertEquals("neo",Regions.displayLabel("neo",""))
        val feed=Feed(listOf(Server("neo","Trojan","us"),Server("NEO","VLESS","us"),
            Server("美国 · neo","VMess","us"),Server("neo","Trojan","")),null,null,null,1)
        val c=Catalog()
        val titles=c.items(c.importFeed("test",feed,true)).map{it.name.lowercase()}
        assertEquals(4,titles.distinct().size)
        assertEquals("neo",titles.last())
    }
}
