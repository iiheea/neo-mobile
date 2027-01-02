package local.rain.nativeapp

import org.junit.Assert.*
import org.junit.Test

class SessionRefreshTest {
    @Test fun threeIdenticalLabelsKeepTheRightConfigurationWhenReorderedOrInserted() {
        fun parsed(vararg hosts:String):Pair<Feed,List<String>> {
            val raw=mutableListOf<String>()
            val links=hosts.joinToString("\n"){"trojan://example@$it.invalid:443#🇯🇵%20neo"}
            return parseFeed(links.toByteArray(),configs=raw) to raw
        }
        val (base,configs)=parsed("aa","bb","cc")
        val catalog=Catalog()
        val src=catalog.importFeed("A",base,true)
        val original=catalog.items(src)
        val chosen=original[1]
        catalog.stars.add(chosen.id)
        catalog.select(chosen)
        val (next,raw)=parsed("dd","cc","aa","bb")
        val fresh=matchRefresh(src.feed!!.servers,next.servers,configs::get,raw::get)
        assertEquals(listOf(0,-3,-1,-2),fresh.map{it.id})
        catalog.importFeed("A",next.copy(servers=fresh),true,src,fresh.retainedIds())
        assertEquals(listOf("日本 04","日本 03","日本 01","日本 02"),catalog.items(src).map {it.name})
        val selected=src.feed!!.servers.indexOfFirst {it.id==catalog.current!!.id}
        assertEquals(configs[1],raw[selected])
        assertEquals(chosen.id,catalog.filtered(onlyStars=true).single().id)
        val (again,reordered)=parsed("bb","dd","aa","cc")
        val repeated=matchRefresh(src.feed!!.servers,again.servers,raw::get,reordered::get)
        catalog.importFeed("A",again.copy(servers=repeated),true,src,repeated.retainedIds())
        assertEquals(listOf(-2,-4,-1,-3),catalog.items(src).map{it.id})
        assertEquals("日本 02",catalog.current?.name)
        assertEquals(listOf(chosen.id),catalog.filtered(onlyStars=true).map {it.id})
        assertTrue(catalog.items(src).all{it.sourceLabel.startsWith("neo")})
    }

    @Test fun credentialsAndDuplicateLabelsMatter() {
        val old=listOf(Server("A","VLESS","US",-1),Server("B","VLESS","US",-2),Server("A","VLESS","US",-3))
        val new=listOf(old[1],old[0],old[2])
        val before=listOf("first","second","third")
        val after=listOf("second","changed","third")
        assertEquals(setOf(-2,-3),matchRefresh(old,new,before::get,after::get).retainedIds())
        assertEquals(setOf(-2),matchRefresh(old,new.take(1),before::get,after::get).retainedIds())
        assertTrue(matchRefresh(old,listOf(old.first().copy(protocol="VMess")),before::get,before::get).retainedIds().isEmpty())
    }
}
