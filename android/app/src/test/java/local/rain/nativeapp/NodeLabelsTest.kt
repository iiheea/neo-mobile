package local.rain.nativeapp

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class NodeLabelsTest {
    private val links="""trojan://example@a.invalid:443#🇺🇸%20neo
        |trojan://example@b.invalid:443#🇯🇵%20neo
        |trojan://example@c.invalid:443#🇦🇹%20奥地利""".trimMargin()
    private val expected=listOf("美国 01","日本 01","奥地利 01")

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
            assertEquals("日本 01",catalog.filtered("日本").single().name)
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
        val rows=matchRefresh(old.servers,next.servers,{it.toString()},{(1-it).toString()})
        val kept=rows.retainedIds()
        assertEquals(setOf(-8,-7),kept)
        catalog.importFeed("Test",next.copy(servers=rows),true,source,kept)
        assertEquals(-8,catalog.current?.id)
        assertEquals("日本 01",catalog.current?.name)
        assertEquals("jp",catalog.filtered(onlyStars=true).single().flag)
        assertTrue(ref.matches(catalog.current!!,source.feed!!,"jp-configuration"))
        assertFalse(ref.matches(catalog.current!!,source.feed!!,"another-configuration"))
        assertEquals(setOf(-7),matchRefresh(old.servers,next.servers,{it.toString()},{"0"}).retainedIds())
        catalog.importFeed("Test",next.copy(servers=next.servers.drop(1)),true,source,setOf(-7))
        assertTrue(catalog.stars.isEmpty())
        assertEquals("us",catalog.current?.flag)
    }
    private fun feed(vararg names:String)=Feed(names.map {name->
        Server(Regions.title(name),"Trojan",Regions.match(name))
    },null,null,null,100)

    @Test fun allTitlesAreShortEvenWhenRegionWasAlreadyInTheLabel() {
        val c=Catalog()
        val names=listOf("Tokyo","日本 01","JP-02","大阪","🇯🇵","香港中转 → 东京 [原生]",
            "🇺🇸 neo","♛ VIP | 洛杉矶 LAX [2x]","ＳＧ-０２ | Premium","🇭🇰 HK 02 | 高速",
            "★ neo-vip ★","剩余流量 99 GB","120 ms","No.1","SS + WS","CF | AI","CN2-US 3x")
        val s=c.importFeed("Test",feed(*names.toTypedArray()),true)
        val titles=c.items(s).map {it.name}
        assertEquals(listOf("日本 01","日本 02","日本 03","日本 04","日本 05","日本 06",
            "美国 01","美国 02","新加坡 01","香港 01",
            "节点 01","节点 02","节点 03","节点 04","节点 05","节点 06","美国 03"),titles)
        assertEquals(listOf("美国 01","节点 01"),c.filtered("nEo").map{it.name})
        assertEquals("日本 04",c.filtered("大阪").single().name)
        assertEquals("美国 02",c.filtered("美国 02").single().name)
        assertTrue(c.filtered("gb").isEmpty())
        assertEquals("hk",c.filtered("HK").single().flag)
    }

    @Test fun all252FlagsHaveUniqueLocalNames() {
        val codes=regionData.lines().filter {it.isNotBlank()}.map {it.take(2)}
        val names=codes.map {Regions.displayLabel(it,1)}
        assertEquals(252,names.distinct().size)
        assertTrue(names.none{it=="节点 01"})
        for((i,code) in codes.withIndex()) {
            assertTrue(names[i].endsWith(" 01"))
            assertEquals(code,Regions.displayFlag("neo",code))
        }
    }

    @Test fun numbersAreUniqueAcrossFeedsAndSurviveReorderFilteringAndRollback() {
        val c=Catalog()
        val a=c.importFeed("A",feed("日本 a","日本 b","日本 c"),true)
        val b=c.importFeed("B",feed("日本 d","日本 e").copy(fingerprint="second"),false)
        val first=c.items(a).associate{it.id to it.name}
        val original=requireNotNull(a.feed)
        val selected=c.items(a)[1]
        c.select(selected);c.stars.add(selected.id)
        c.items(a).last().recordProbe(2)
        assertEquals("日本 03",c.filtered().first().name)
        assertEquals("日本 04",c.items(b).first().name)
        c.change(b,true)
        assertEquals("日本 02",c.filtered(onlyStars=true).single().name)
        val reorder=feed("日本 c","日本 a","日本 b")
        c.importFeed("A",reorder,true,a,first.keys)
        assertEquals(first,c.items(a).associate{it.id to it.name})
        assertEquals("日本 02",c.current?.name)
        assertNull(a.previous)
        c.importFeed("A",feed("日本 b","日本 f"),true,a,setOf(selected.id))
        assertEquals(listOf("日本 02","日本 06"),c.items(a).map{it.name})
        val copy=Catalog(c.sources.map{Source.read(it.stored())}.toMutableList(),c.storedNumbers())
        assertEquals(c.filtered().map{it.name},copy.filtered().map{it.name})
        val restored=copy.sources.first()
        copy.restore(restored,requireNotNull(restored.previous))
        assertEquals(first,copy.items(restored).associate{it.id to it.name})
        assertEquals(selected.id,copy.current?.id)
        assertEquals(first[selected.id],copy.filtered(onlyStars=true).single().name)
        assertEquals(original.servers.map{it.id}.toSet(),copy.items(restored).map{it.id}.toSet())
        copy.change(restored,false,true)
        assertEquals(listOf("日本 04","日本 05"),copy.filtered().map{it.name})
        val d=copy.importFeed("D",feed("日本 g"),true)
        assertEquals("日本 01",copy.items(d).single().name)
    }

    @Test fun legacyOrInvalidOrdinalCacheNeverHidesSubscriptions() {
        val old=feed("neo","neo","neo").copy(servers=listOf(
            Server("neo","Trojan","us",-7),Server("NEO","VLESS","us",-8),Server("neo","Trojan","us",-9)))
        val stored=Source(1,"A",true,old).stored().toString()
        for(bad in listOf(null,"{","[1]","[-7,1,-8,1,-9,0]","[-7,1,-8,1,-9,-1]")) {
            val a=Source.read(JSONArray(stored))
            val c=Catalog(mutableListOf(a),bad)
            assertEquals(listOf("美国 01","美国 02","美国 03"),c.items(a).map{it.name})
            assertEquals(stored,a.stored().toString())
        }
    }

    @Test fun numberingWorksThroughTheNodeLimitAndReopening() {
        val c=Catalog()
        val s=c.importFeed("A",feed(*Array(3000){"JP-线路 $it"}),true)
        val rows=c.items(s)
        assertEquals("日本 01",rows.first().name)
        assertEquals("日本 100",rows[99].name)
        assertEquals("日本 3000",rows.last().name)
        assertEquals(3000,rows.map{it.name}.distinct().size)
        val copy=Catalog(mutableListOf(Source.read(s.stored())),c.storedNumbers())
        assertEquals(rows.map{it.name},copy.filtered().map{it.name})
    }

    @Test fun differentDisplayFlagNeverChangesConnectionIdentity() {
        val server=Server("剩余流量 50 GB","VLESS","gb",-1)
        val s=Source(7,"X",true,Feed(listOf(server),null,null,null,1,fingerprint="example"))
        val ref=BackupRef.create(Node(-1,s,"gb",server.label,server.protocol),s.feed!!,"config")
        val current=Catalog(mutableListOf(s)).current!!
        assertEquals("节点 01",current.name)
        assertEquals("",current.displayFlag)
        assertEquals("gb",current.flag)
        assertTrue(ref.matches(current,s.feed!!,"config"))
        assertEquals("gb",s.feed!!.servers.single().flag)
    }
}
