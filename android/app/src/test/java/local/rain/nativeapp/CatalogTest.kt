package local.rain.nativeapp

import org.junit.Assert.*
import org.junit.Test

class CatalogTest {
    @Test fun onlyConnectedParticlesMoveFast() {
        val orbit=OrbRotation(0L)
        val idle=orbit.angle(1000)
        assertEquals((Math.PI/24).toFloat(),idle,1e-6f)
        orbit.setPhase(Catalog.Phase.WAIT,1000)
        assertEquals(idle,orbit.angle(2000)-orbit.angle(1000),1e-6f)
        orbit.setPhase(Catalog.Phase.OFF,2000)
        assertEquals(idle*3,orbit.angle(3000),1e-6f)
        orbit.setPhase(Catalog.Phase.WAIT,3000)
        orbit.setPhase(Catalog.Phase.CONNECTED,4050)
        assertEquals(idle*4.05f,orbit.angle(4050),1e-6f)
        assertEquals(idle*8,orbit.angle(5500)-orbit.angle(4500),1e-6f)
        val before=orbit.angle(5500)
        orbit.setPhase(Catalog.Phase.OFF,5500)
        assertEquals(before,orbit.angle(5500),1e-6f)
        assertEquals(idle,orbit.angle(7000)-orbit.angle(6000),1e-6f)
    }
    @Test fun changingSpeedMidRampPreservesPositionAndVelocity() {
        val orbit=OrbRotation(0)
        orbit.setPhase(Catalog.Phase.CONNECTED,1000)
        val half=orbit.angle(1180)
        val step=half-orbit.angle(1179)
        orbit.setPhase(Catalog.Phase.OFF,1180)
        assertEquals(half,orbit.angle(1180),0f)
        assertEquals(step,orbit.angle(1181)-half,3e-6f)
        assertTrue(orbit.angle(1541)-orbit.angle(1540)<step)
        assertEquals(orbit.angle(1540),orbit.angle(1540+48_000L*200_000),1e-5f)
    }
    @Test fun tunnelSamplesAreIsolatedAndExpire() {
        val rates=TunnelRates();val values=FloatArray(28)
        rates.reset(1000);rates.push(2000,524288,8388608)
        assertEquals(.5f,rates.rate(0));assertEquals(8f,rates.rate(1))
        rates.window(0,2,values);val up=values.last()
        assertTrue(up>traceHeight(0f));assertEquals(traceHeight(0f),values[26])
        rates.window(1,2,values);assertTrue(values.last()>up)
        rates.window(0,3,values);assertEquals(traceHeight(0f),values.last())
        rates.window(0,43,values);assertTrue(values.all {it==traceHeight(0f)})
        rates.reset(0);rates.push(3000,50,60);assertEquals(0f,rates.rate(0))
        rates.window(1,3,values);assertTrue(values.all {it==traceHeight(0f)})
    }
    @Test fun smallUploadsAndIdleReadingsAreDistinct() {
        val rates=TunnelRates();val values=FloatArray(28)
        rates.reset(100);rates.push(599,512,0)
        val before=rates.revision
        assertEquals(512/1048576f,rates.rate(0));assertEquals(0f,rates.rate(1))
        rates.window(0,1,values,6);assertTrue(values[21]>traceHeight(0f)+.1f)
        rates.window(1,1,values,6);assertTrue(values.all {it==traceHeight(0f)})
        rates.push(1102,0,0);assertTrue(rates.revision>before)
        rates.window(0,2,values,6);assertTrue(values[20]>values[21]);assertEquals(0f,rates.rate(0))
        rates.reset(1200);rates.push(1199,80,90)
        assertEquals(0f,rates.rate(1));rates.window(0,2,values,6);assertTrue(values.all {it==traceHeight(0f)})
    }
    @Test fun movingLensReturnsToRest() {
        val travel=(0..100).map { lensTravel(it/100f) }
        assertEquals(0f,travel.first());assertEquals(1f,travel.last())
        assertTrue(travel.max() in 1.001f..1.02f)
        assertTrue(travel.all {it>=0f})
    }
    @Test fun pageTransitionStartsAndStopsWithoutOvershoot() {
        val fades=(-10..110).map {pageFade(it/100f)}
        assertEquals(0f,fades.first());assertEquals(1f,fades.last())
        assertTrue(fades.zipWithNext().all {(a,b)->a<=b})
        assertTrue(pageFade(.01f)<.001f && pageFade(.99f)>.999f)
        for(i in 0..100) {
            val t=i/100f
            val combined=1f-pageFade(t/.47f)+pageFade((t-.16f)/.7f)
            assertTrue(combined in .30f..1.001f)
        }
    }
    @Test fun curveMasksStayInsideEachCard() {
        val width=FlowClock.WIDTH;val band=FlowClock.BAND
        for(x in 0 until width) {
            val core=FlowClock.opacity(x,false);val blur=FlowClock.opacity(x,true)
            assertEquals(core,FlowClock.opacity(width-1-x,false))
            assertEquals(blur,FlowClock.opacity(width-1-x,true))
            assertTrue(core+blur in 0f..1.00001f)
            if(x<5 || x in band-5..width-band+4) assertEquals(0f,core+blur)
        }
        for(start in listOf(0,width-band)) {
            assertTrue(FlowClock.opacity(start+20,true)>FlowClock.opacity(start+20,false))
            assertEquals(1f,FlowClock.opacity(start+band/2,false))
            assertEquals(0f,FlowClock.opacity(start+band/2,true))
        }
    }
    @Test fun curveTiming() {
        var ms=0L
        repeat(2400) {frame ->
            assertEquals(frame.toLong(), FlowClock.frame(ms))
            val delay=FlowClock.nextDelay(ms)
            assertTrue(delay in 41L..42L)
            ms+=delay
        }
        assertEquals(100000L,ms)
        for(t in listOf(0L,499L,500L,1579L,4_000_000_007L)) {
            assertEquals(t/500,FlowClock.frame(t)/FlowClock.STEP)
        }
    }
    private fun catalog():Catalog=Catalog().apply {
        val f=parseFeed("trojan://test@example.invalid:443#Tokyo\ntrojan://test@example.invalid:443#West".toByteArray())
        importFeed("A",f,true);importFeed("B",f,true);stars.add(-1)
    }
    @Test fun regionCodeDoesNotMatchHiddenFragments() {
        val feed=Feed(listOf(Server("维也纳","VLESS","at"),Server("达拉斯","VLESS","us"),
            Server("Tokyo","VLESS","jp")),null,null,null,1)
        val c=Catalog()
        c.importFeed("A",feed,true)
        c.stars.add(c.filtered("奥地利").single().id)
        assertEquals("at",c.filtered(" AT ").single().flag)
        assertEquals("us",c.filtered("us").single().flag)
        assertTrue(c.filtered("US",true).isEmpty())
        assertEquals("at",c.filtered("Vienna",true).single().flag)
        assertEquals("jp",c.filtered("To").single().flag)
        assertEquals(3,c.filtered("VL").size)
    }
    @Test fun sortedSearch() {
        val c=catalog()
        assertEquals(4,c.filtered().size)
        c.filtered()[0].ms=186;c.filtered()[1].ms=24
        assertEquals(24, c.filtered().first().ms)
        assertEquals(186, c.filtered()[1].ms)
        assertEquals(-1,c.current?.id)
        assertEquals(-1,c.filtered("ToKyo",true).single().id)
        c.group = 2
        assertEquals(2,c.filtered().size)
        assertTrue(c.filtered(onlyStars=true).isEmpty())
    }
    @Test fun emptyFavoritesAndSearchNeverFallBackToAllNodes() {
        val c=catalog();c.group=1
        val selected=c.filtered(onlyStars=true).single();val scope=ProbeScope(c.group,listOf(selected))
        c.stars.remove(selected.id)
        val empty=c.filtered(onlyStars=true)
        assertTrue(empty.isEmpty());assertFalse(scope.matches(c.group,empty))
        assertTrue(c.filtered("nothing-here").isEmpty())
        assertEquals(2,c.filtered().size)
    }
    @Test fun probeScopeTracksOverflowGroupsAndFiltersButIgnoresSorting() {
        val c=catalog();val feed=c.sources[0].feed!!
        repeat(12) {c.importFeed("Group $it",feed,true)}
        c.group=c.sources.last().id
        val rows=c.filtered();val scope=ProbeScope(c.group,rows)
        assertEquals(2,rows.size);assertTrue(rows.all {it.source.id==c.group})
        rows.first().recordProbe(500);rows.last().recordProbe(100)
        assertTrue(scope.matches(c.group,c.filtered()));assertEquals(rows.last(),c.filtered().first())
        c.stars.add(rows.first().id)
        assertFalse(scope.matches(c.group,c.filtered(onlyStars=true)))
        assertFalse(scope.matches(c.group,c.filtered("Tokyo")))
        c.group=2
        assertFalse(scope.matches(c.group,c.filtered()));assertTrue(c.filtered().all {it.ms==Int.MAX_VALUE})
        assertTrue(c.filtered(onlyStars=true).isEmpty())
        c.group=0
        assertFalse(scope.matches(c.group,c.filtered()));assertEquals(28,c.filtered().size)
        assertEquals(2,c.filtered(onlyStars=true).size)
    }
    @Test fun switchingFromAllToSoleGroupStillStopsOldProbe() {
        val c=catalog();c.change(c.sources.last(),false)
        val all=c.filtered();val scope=ProbeScope(0,all)
        c.group=c.sources.first().id
        assertEquals(all,c.filtered());assertFalse(scope.matches(c.group,c.filtered()))
    }
    @Test fun failedProbesClearStaleLatencyAndStayBelowSuccessfulRows() {
        val c=catalog();val (first,second)=c.filtered()
        first.recordProbe(30);second.recordProbe(150)
        first.recordProbe(-3);assertEquals("超时",first.failure)
        assertEquals(second,c.filtered().first())
        first.recordProbe(0);assertEquals(Int.MAX_VALUE,first.ms);assertTrue(first.failure.isEmpty())
        first.recordProbe(-9);assertEquals("响应异常",first.failure)
        first.recordProbe(25);assertEquals(first,c.filtered().first());assertTrue(first.failure.isEmpty())
    }
    @Test fun stopAndClean() {
        val c = catalog()
        val s = c.sources.first()
        c.phase = Catalog.Phase.WAIT
        c.group = 1
        assertTrue(c.change(s,false))
        assertEquals(Catalog.Phase.OFF,c.phase)
        assertEquals(2,c.current?.source?.id)
        assertEquals(0,c.group)
        assertTrue(-1 in c.stars)
        c.change(s,false,true)
        assertTrue(c.stars.isEmpty())
        c.change(c.sources.single(),false,true)
        assertNull(c.current)
    }
    @Test fun manySubscriptions() {
        val c = Catalog(mutableListOf())
        val feed=catalog().sources.first().feed!!
        repeat(256) { i -> c.importFeed("订阅$i",feed,true) }
        assertEquals(256,c.sources.map {sourceHue(it.id)}.toSet().size)
        assertEquals(512,c.filtered().map { it.id }.toSet().size)
        assertNull(address("https://u:p@host.test/a"))
        assertNull(address("file:///tmp/a"))
        assertNull(address("https://"))
        assertTrue(c.duplicate("订阅0"))
    }
}
