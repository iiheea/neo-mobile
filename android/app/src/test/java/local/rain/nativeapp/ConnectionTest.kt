package local.rain.nativeapp

import org.junit.Assert.*
import org.junit.Test
import java.util.Locale

class ConnectionTest {
    @Test fun memoryTicksIncludeReadTimeAndSkipMissedPeriods() {
        for(cost in listOf(0L,3L,40L,250L,999L))assertEquals(1000L,cost+nextMemoryDelay(cost))
        for(cost in listOf(1000L,4000L,90000L,-1L))assertEquals(1000L,nextMemoryDelay(cost))
    }
    @Test fun memorySamplingAlignsWithTheSessionClock() {
        for(ms in 0L..3999L) {
            val delay=nextMemoryDelay(50L,ms)
            assertEquals(880L,(ms+delay)%1000L)
            assertTrue(delay+50L>=150L)
            assertTrue(delay<1100L)
        }
        assertEquals(1000L,nextMemoryDelay(1760L,1950L))
        assertEquals(975L,nextMemoryDelay(25L,-5L))
    }
    @Test fun memoryPresentationUsesRawSumAndIncludesEveryLiveCore() {
        assertEquals("内存占用 100.0 MiB，软件进程 100.0 MiB，内核进程 未运行",MemorySample(102400,emptyList()).description)
        val value=MemorySample(102445,listOf(10241L,30758L))
        assertEquals("100.0 MiB",value.mainText)
        assertEquals("40.0 MiB",value.coreText)
        assertEquals("140.1 MiB",value.text)
        assertEquals("0.3 MiB",MemorySample(256,emptyList()).text)
        assertEquals("暂不可用",MemorySample(100,listOf(0)).text)
        assertEquals("暂不可用",MemorySample(100,listOf(-1)).coreText)
        assertEquals("暂不可用",MemorySample(100,listOf(1024,null)).coreText)
    }
    @Test fun interruptedWebChecksDoNotInventAPathOrElapsedTime() {
        val answers=mapOf(5 to SiteReply("batch",5,-12,-12,false),
            1 to SiteReply("batch",1,403,403,false,"DIRECT",209))
        assertEquals(listOf("YouTube · 直连 · 403 · 209 ms",
            "百度 · 未完成（无结果）","Microsoft · 未完成（无结果）"),siteLines(answers,listOf(5,3,1)))
        assertEquals(12,siteLines(emptyMap(),siteNames.indices.toList()).size)
    }
    @Test fun twoEqualFailuresAreStillTwoAttempts(){
        repeat(20) {
            val state=SiteResults()
            val key=state.begin(siteNames.indices.toList())
            val items=sortedMapOf<Int,SiteReply>()
            for(i in siteNames.indices.reversed()){
                val row="site $key $i -3 -3 false RainNode 23500 true".split(' ')
                val r=requireNotNull(SiteReply.parse(row))
                assertTrue(state.record(r.key,r.index,r.code,r.first,r.extra))
                assertFalse(state.record(r.key,r.index,r.code,r.first,r.extra))
                assertNull(SiteReply.parse(row.dropLast(1)+"other"))
                items[i]=r
            }
            assertEquals(12,state.done)
            assertEquals(0,state.ok)
            val lines=siteLines(items)
            assertEquals(12,lines.size)
            assertTrue(lines.all{it.contains("-3 → 复核 -3") && it.contains("23500 ms")})
        }
    }

    @Test fun changingModeKeepsTheChosenFeedAndNodeWithoutReusingACommand() {
        val feed=Feed(listOf(Server("A","VLESS","",-8),Server("B","VLESS","",-7)),null,null,null,1)
        val original=Session(feed,1,0).apply {latency=192}
        val global=original.withMode(1)
        val direct=global.withMode(2)
        val rule=direct.withMode(0)
        val commands=listOf(original,global,direct,rule)
        assertEquals(listOf(0,1,2,0),commands.map {it.mode})
        assertEquals(4,commands.map {it.key}.distinct().size)
        assertTrue(commands.all {it.feed===feed && it.nodeId == -7})
        assertEquals(192,original.latency)
        assertTrue(commands.drop(1).all {it.latency==0})
    }

    @Test fun allFlagsHaveARegionAndEmoji() {
        val codes=regionData.lines().filter {it.isNotBlank()}.map {it.take(2)}.toSet()
        assertEquals(252,codes.size)
        assertTrue(Locale.getISOCountries().all {it.lowercase(Locale.ROOT) in codes})
        for(code in codes) {
            val pair=code.map {String(Character.toChars(0x1f1e6+it.code-'a'.code))}.joinToString("")
            assertEquals(code,Regions.match("$pair London 01"))
            assertEquals("London 01",Regions.title("$pair London 01"))
        }
    }
    @Test fun labelsUseRegionNamesCodesAndFinalDestination() {
        for((label,expected) in mapOf(
            "维也纳 01" to "at", "Vienna 02" to "at", "奥地利" to "at", "Vienna AT" to "at",
            "香港中转→维也纳" to "at", "中国香港 01" to "hk", "🇸🇬 → 🇯🇵" to "jp", "🇦🇹 香港中转" to "at",
            "[HK03]" to "hk", "sg-02" to "sg", "英国伦敦" to "gb", "UK-1" to "gb", "首爾" to "kr",
            "ＴＷ-０２" to "tw", "Los Angeles" to "us", "FRA-09" to "de", "Sydney" to "au",
            "South Africa" to "za", "白俄罗斯" to "by", "荷蘭" to "nl", "东京" to "jp", "Helsinki" to "fi",
            "Dubai" to "ae", "Toronto 2" to "ca", "Jakarta" to "id", "Seattle" to "us", "Russia" to "ru",
            "Premium Plus" to "", "VLESS + WS" to "", "SHADOWSOCKS" to "", "剩余流量 100GB" to "",
            "business" to "", "auto select" to "", "in progress" to "", "未知线路 04" to ""
        )) assertEquals(label,expected,Regions.match(label))
    }
    @Test fun existingFeedsGetFlagsWithoutChangingSelectionOrIds() {
        val old=Feed(listOf(Server("维也纳 01","VLESS","",-8),Server("🇵🇱 Warsaw","VLESS","",-7)),null,null,null,1)
        val loaded=Feed.unpack(old.pack())
        assertEquals(listOf("at","pl"),loaded.servers.map {it.flag})
        val source=Source(1,"One",feed=loaded)
        val data=Catalog(mutableListOf(source));data.stars.add(-7);data.select(data.items(source)[1])
        val fresh=parseFeed("trojan://test@a.invalid:443#One".toByteArray()).copy(servers=loaded.servers)
        data.importFeed("One",fresh,true,source)
        assertEquals(-7,data.current?.id);assertEquals(setOf(-7),data.stars)
        assertEquals(-8,data.filtered(query="Austria").single().id)
    }
    @Test fun staleResultsAndDuplicatesNeverOverwriteCurrentNode() {
        val state=SiteResults()
        val old=state.begin(listOf(0,1))
        assertTrue(state.record(old,1,204));assertFalse(state.record(old,1,403))
        state.reset();val current=state.begin(listOf(0,1,2,3))
        assertFalse(state.record(old,0,204));assertFalse(state.record(current,7,204))
        listOf(200,204,403,429).forEachIndexed {i,v->assertTrue(state.record(current,i,v))}
        assertEquals(4,state.done);assertEquals(2,state.ok)
        val retry=state.begin(listOf(2,3));assertEquals(2,state.ok)
        assertTrue(state.record(retry,2,200));state.stop()
        assertFalse(state.record(retry,3,200));assertEquals(3,state.ok)
    }
    @Test fun incompleteChecksAreNotCountedAsFailedWebsites(){
        val r=SiteResults()
        val first=r.begin(listOf(0,1))
        r.record(first,0,-12);r.record(first,1,-12)
        assertEquals("未完成",r.verdict())
        val next=r.begin(listOf(1))
        r.record(next,1,204)
        assertEquals("部分未完成",r.verdict())
        val last=r.begin(listOf(0))
        r.record(last,0,403)
        assertEquals("1/2 可达",r.verdict())
        assertEquals("代理拒绝",siteVerdict(-15))
        assertNotEquals(siteVerdict(403),siteVerdict(-15))
    }
    @Test fun restrictionsRedirectsAndErrorsAreDistinct() {
        assertEquals("未完成",siteVerdict(-12))
        assertEquals("可达",siteVerdict(204));assertEquals("受限",siteVerdict(403))
        assertEquals("跳转",siteVerdict(302));assertEquals("限流",siteVerdict(429))
        assertEquals("证书错误",siteVerdict(-5));assertEquals("超时",siteVerdict(-3))
        assertEquals("503",siteVerdict(503));assertEquals("响应异常",siteVerdict(-9))
    }
    @Test fun sheetColumnsRespectAvailableWidthAndFontScale() {
        assertFalse(checkColumns(320,1f));assertTrue(checkColumns(360,1f))
        assertTrue(checkColumns(406,1f));assertFalse(checkColumns(406,1.4f))
        assertTrue(checkColumns(768,1.4f));assertFalse(checkColumns(1280,2.1f))
    }
    @Test fun historySurvivesRecreationAndIsolatesNetworkModeNodeAndSession() {
        val history=CheckHistory(2)
        val s=SiteResults()
        val key=s.begin(listOf(0,1,2))
        s.record(key,0,204,204)
        s.record(key,1,204,-7)
        s.record(key,2,-3,-3)
        assertEquals(1,s.firstOk);assertEquals(2,s.ok)
        history.remember("path",s);s.reset()
        val copy=history.restore("path")
        assertEquals(3,copy.done);assertEquals(2,copy.ok);assertEquals(1,copy.firstOk)
        assertEquals(0,history.restore("different").done)
        val id=copy.begin(listOf(0,1,2));copy.record(id,2,200)
        history.remember("path",copy)
        val after=history.restore("path")
        assertEquals(3,after.ok);assertTrue(after.pending.isEmpty());assertFalse(after.record(id,1,500))
        history.remember("second",after);history.remember("third",after)
        assertEquals(0,history.restore("path").done)
    }
    @Test fun onlyFreshConfirmedResultsCanReplaceLastNodeStatus(){
        val feed=Feed(listOf(Server("A","VLESS","",-8),Server("B","VLESS","",-7)),null,null,null,1)
        val source=Source(1,"sample",true,feed)
        val node=Node(-8,source,"","A","VLESS")
        val link=LinkPolicy(handle=8,v4=true,transport="Wi-Fi",validated=true)
        val info=NetworkInfo("Wi-Fi",true,false,link.handle,link.revision)
        val s=Session(feed,0,0).apply{checkedOn=link;wall=200}
        repeat(20){
            node.recordProbe(150,100)
            for(failure in listOf(-1,-3,-4,-6,-7,-11,-14,-15,-16)){
                s.latency=failure
                assertEquals(failure,s.measurement(node,info,true))
                assertNull(s.measurement(node,info,false))
                assertNull(s.measurement(node,info.copy(handle=29),true))
                assertNull(s.measurement(node,info.copy(revision=700),true))
                assertNull(s.measurement(node,info.copy(validated=false),true))
                assertNull(s.measurement(node.copy(id=-7),info,true))
            }
            s.latency=0;assertNull(s.measurement(node,info,false))
            s.latency=-12;assertNull(s.measurement(node,info,true))
            s.latency=242;assertNull(s.measurement(node,info,true))
            assertEquals(242,s.measurement(node,info,false))
            node.recordProbe(-3,250)
            assertNull(s.measurement(node,info,false))
            s.latency=-5
            assertNull(s.measurement(node,info,true))
        }
    }
    @Test fun siteResultsStayInTheTaskWhileRetryOnlyReplacesRequestedSites(){
        val history=CheckHistory()
        val s=SiteResults()
        val id=s.begin(listOf(1,2,3))
        s.record(id,1,204,now=1000)
        s.record(id,2,-3,now=1010)
        s.record(id,3,200,now=1020)
        history.remember("a",s)
        for(now in listOf(900999L,901000L,3_601_000L,DAY+1000,31*DAY)){
            val copy=history.restore("a")
            assertEquals(3,copy.done)
            assertEquals(2,copy.ok)
            assertEquals(-3,copy.codes[2])
            assertTrue(copy.pending.isEmpty())
            assertEquals(measurementAge(1000,now),copy.age(1,now))
            assertFalse(copy.span(now).contains("过期"))
        }
        val copy=history.restore("a")
        val retry=copy.begin(listOf(2))
        assertTrue(copy.record(retry,2,204,now=DAY+1010))
        history.remember("a",copy)
        val last=history.restore("a")
        assertEquals(3,last.done);assertEquals(3,last.ok)
        assertEquals("1 天前 至 刚刚",last.span(DAY+1100))
        assertEquals("时间待核实",last.age(1,999))
        assertTrue(last.pending.isEmpty())
        assertEquals(0,history.restore("different path").done)
        assertEquals(0,CheckHistory().restore("a").done)
    }
    @Test fun manualLatencyBelongsToTaskAndSurvivesNetworkChangesWithoutPretendingToBeLive() {
        val cache=TaskMeasurements()
        val source=Source(1,"local")
        val n=Node(9,source,"de","example","Trojan")
        assertTrue(cache.add(n,193,false,"wifi",1000))
        assertTrue(cache.add(n,111,true,"wifi",1100))
        for(ms in listOf(0,-12,-3,999,65536))assertFalse(cache.add(n,ms,false,"wifi",DAY+3000))
        assertEquals(1100,n.measuredAt)
        assertEquals("111 ms",n.delay)
        val rotated=Node(9,source,"de","example","Trojan")
        cache.restore(listOf(rotated),"cellular")
        assertTrue(rotated.differentNetwork)
        assertTrue(rotated.probeLabel().contains("上个网络"))
        assertEquals("111 ms",rotated.delay)
        cache.restore(listOf(rotated),"wifi")
        assertFalse(rotated.differentNetwork)
        assertFalse(cache.add(rotated,-12,true,"wifi"))
        assertTrue(cache.add(rotated,-3,true,"wifi"))
        assertEquals("超时",rotated.failure)
        assertTrue(cache.add(rotated,172,false,"wifi"))
        assertEquals("",rotated.failure)
        val fresh=Node(9,source,"de","example","Trojan")
        TaskMeasurements().restore(listOf(fresh),"wifi")
        assertEquals(0,fresh.measuredAt)
        cache.restore(emptyList(),"wifi")
        cache.restore(listOf(fresh),"wifi")
        assertEquals(0,fresh.measuredAt)
    }
    @Test fun relativeLabelsAndClockCorrectionAreNotHealthSignals(){
        listOf(0L to "刚刚",59_999L to "刚刚",60_000L to "1 分钟前",
            899999L to "14 分钟前",900000L to "15 分钟前",3600000L to "1 小时前",
            DAY to "1 天前",30*DAY to "30 天前",-2L to "时间待核实").forEach{(delta,label)->
            assertEquals(label,measurementAge(10000,10000+delta))
        }
        assertEquals("未测",measurementAge(0))
    }
    @Test fun memoryAccountsForEachRealWorkerAndNeverReportsAMissingOneAsZero(){
        assertEquals(2048L,RainMemory.parsePss(sequenceOf("Rss: 5100 kB","Pss:    2048 kB","Pss_Anon: 1111 kB")))
        assertNull(RainMemory.parsePss(sequenceOf("Rss: 2048 kB","SwapPss: 312 kB")))
        assertNull(RainMemory.parsePss(sequenceOf("Pss: -1 kB")))
        assertEquals("3.5 MiB",MemorySample(1024,listOf(2048,512)).text)
        assertEquals("1.0 MiB",MemorySample(1024,emptyList()).text)
        assertFalse(MemorySample(1024,listOf(2048,null)).complete)
        assertEquals("暂不可用",MemorySample(1024,listOf(null)).text)
        assertEquals("1.0 MiB",MemorySample(1024,listOf(null)).mainText)
        assertEquals("未运行",MemorySample(1024,emptyList()).coreText)
        assertEquals("暂不可用",MemorySample(1024,listOf(null)).coreText)
        assertEquals("2.5 MiB",MemorySample(1024,listOf(2048,512)).coreText)
        assertEquals("1.0 MiB",MemorySample(0,listOf(1024)).coreText)
        assertEquals("暂不可用",MemorySample(0,listOf(1024)).text)
    }
    @Test fun pendingResultsCannotExpireOrLeakIntoAnotherCheck() {
        val s=SiteResults();val token=s.begin(listOf(0,1))
        s.record(token,0,200,-7)
        assertEquals(1,s.ok);assertTrue(s.snapshot().pending.isEmpty())
        s.reset();assertFalse(s.record(token,1,204,204))
        assertEquals(0,s.done);assertEquals(0,s.firstOk)
    }
    @Test fun additionalConnectionIsNotCountedAsAnotherSite() {
        val s=SiteResults();val key=s.begin(listOf(1))
        val row="site $key 1 200 -7 true".split(' ')
        assertNull(SiteReply.parse(row.dropLast(1)))
        val r=requireNotNull(SiteReply.parse(row))
        assertTrue(s.record(r.key,r.index,r.code,r.first,r.extra))
        assertEquals(1,s.parallel);assertEquals(1,s.done);assertEquals(0,s.firstOk)
        s.begin(listOf(1));assertEquals(0,s.parallel)
    }
}
