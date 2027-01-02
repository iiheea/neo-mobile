package local.rain.nativeapp

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class LogRecordTest {
    private val key=UUID.randomUUID().toString()
    private fun make(i:Int,bad:Boolean=i%10==0)=LogRecord(1_760_000_000_000L+i,i.toLong(),"flow",if(bad)"连接失败" else "收到数据后结束",key,key,1,-3,0,
        site="cdn${i%3}.example.org",protocol="tcp",family=4,port=443,path="node",reason="protected",
        code=if(bad)-6 else 0,problem=bad,data="行, 文字 \"值\"\n第二行",up=100L,down=if(bad)0L else 42L,flow=(i+1).toLong())
    @Test fun retentionThresholdsOnlyAdvanceUntilDeletionFinishes() {
        val now=35*DAY
        val initial=LogConfig(days=30,siteDays=7,mib=128)
        val reduced=initial.copy(days=7,siteDays=1,mib=16)
        val pending=LogTrim().include(initial,reduced,now)
        assertEquals(now-7*DAY,pending.cutoff(false))
        assertEquals(now-DAY,pending.cutoff(true))
        assertEquals(16,pending.size)
        assertEquals(pending,pending.include(reduced,initial,now))
        assertEquals(pending,pending.include(reduced,initial,now-DAY))
        val later=pending.include(reduced,initial,now+100)
        assertEquals(now-7*DAY+100,later.basic)
        assertEquals(now-DAY+100,later.sites)
        assertEquals(16,later.size)
    }
    @Test fun loggingModeChangesDoNotDiscardUnrelatedRecords() {
        val old=LogConfig()
        val keep=old.copy(basic=false,capture=Capture.ALWAYS)
        assertEquals(LogTrim(),LogTrim().include(old,keep,40*DAY))
        assertEquals(LogTrim(39*DAY,0),LogTrim().include(old,old.copy(days=1),40*DAY))
        assertEquals(LogTrim(0,39*DAY),LogTrim().include(old,old.copy(siteDays=30),40*DAY))
    }
    @Test fun flowScopeAndRejectedSecrets() {
        val row="flow 9 1 $key 2 0 0 tcp 4 443 api.example.org node default received 0 40 500 213 398 1760000000000".split(" ")
        val r=LogRecord.parseFlow(row,9,key,500,-3)!!
        assertEquals(500,r.down);assertEquals(40,r.up);assertEquals(398,r.duration)
        assertEquals("api.example.org",r.site)
        assertEquals(r,LogRecord.unpack(r.compact()))
        assertNull(LogRecord.parseFlow(row,10,key,500,0))
        assertNull(LogRecord.parseFlow(row.dropLast(1),9,key,500,0))
        for(unsafe in listOf("https://example.com/?token=SECRET","Cookie:SECRET","/SECRET","u:SECRET@a.example")){
            val v=LogRecord.parseFlow(row.map{if(it==row[10])unsafe else it},9,key,500,0)!!
            assertEquals("",v.site)
            assertFalse(v.compact().contains("SECRET"))
        }
    }
    @Test fun tlsNameRoutingHasAnAccurateLogReason() {
        val row="flow 9 1 $key 2 0 0 tcp 6 443 accounts.google.com node tls received 0 500 1000 100 200 1760000000000".split(" ")
        val record=LogRecord.parseFlow(row,9,key,500,0)!!
        assertEquals("accounts.google.com",record.site)
        assertEquals("TLS 域名规则",routeReason(record.reason))
        assertEquals(6,record.family)
        assertEquals("node",record.path)
        assertEquals(record,LogRecord.unpack(record.compact()))
    }
    @Test fun localTunnelControlDoesNotImplyNodeFault() {
        for((ip,family) in listOf("172.19.0.2" to 4,"fdfe:dcba:9876::2" to 6)){
            val row="flow 9 1 $key 2 1 0 tcp $family 853 $ip reject tundns blocked -13 0 0 0 1 1760000000000".split(" ")
            val result=LogRecord.parseFlow(row,9,key,2000,-2)!!
            assertEquals(ip,result.site)
            assertEquals(-13,result.code)
            assertEquals("reject",result.path)
            assertEquals("虚拟 DNS 未开放此端口",result.title)
            assertEquals("隧道内部 DNS 地址",routeReason(result.reason))
            assertEquals("连接已阻止",LogRecord.parseFlow(row.map{if(it=="tundns") "unmapped" else it},9,key,2000,-2)!!.title)
        }
    }
    @Test fun unknownCloseAfterDataDoesNotAssertSiteFailure(){
        val row="flow 9 1 $key 2 0 0 tcp 4 443 www.bahn.de direct exception error -1 517 1400 120 2094 1760000000000".split(" ")
        val r=LogRecord.parseFlow(row,9,key,2200,-3)!!
        assertEquals(-1,r.code)
        assertEquals("已收数据，结束原因未明",r.title)
        assertEquals(1400L,r.down)
    }
    @Test fun datagramAddressPreferenceDoesNotClaimSuccess(){
        for(family in listOf(4,6)){
            val next=10-family
            val row="flow 9 1 $key 2 0 0 udp $family 443 media.example.org direct retry$next ended 0 20 0 0 3153 1760000000000".split(" ")
            val item=LogRecord.parseFlow(row,9,key,3300,0)!!
            assertEquals(family,item.family)
            assertEquals("同站新连接优先 IPv$next",routeReason(item.reason))
            assertTrue(item.issue)
            assertEquals("已结束，未见回包",item.title)
            assertEquals(item,LogRecord.unpack(item.compact()))
        }
    }
    @Test fun noReplyIsAnIssueButNotAnInventedError() {
        for (proto in listOf("tcp","udp")) for (sent in listOf(0,517)) {
            val row="flow 9 1 $key 2 0 0 $proto 4 443 missing.invalid node default ended 0 $sent 0 0 936 1760000000000".split(" ")
            val r=LogRecord.parseFlow(row,9,key,1000,-3)!!
            assertEquals(sent>0,r.issue)
            assertEquals(0,r.code)
            assertEquals("已结束，未见回包",r.title)
            assertNull(r.mergeKey())
        }
    }
    @Test fun anonymousExportAndSpreadsheetInjection() {
        val json=LogEncoder(false,true)
        val raw=LogEncoder(true,true)
        val csv=LogEncoder(false,false)
        for(s in listOf("=formula","+formula","-formula","@abc","  =cmd","\tcmd")){
            val r=make(2).copy(title=s)
            assertTrue(JSONObject(json.line(1,r)).getString("summary").startsWith("'"))
            assertTrue(csv.line(1,r).contains("'$s"))
            val v=JSONObject(json.line(1,r))
            assertNotEquals(r.site,v.getString("site_or_ip"))
            assertEquals(r.site,JSONObject(raw.line(1,r)).get("site_or_ip"))
            assertEquals(v.getString("site_or_ip"),JSONObject(json.line(2,r)).get("site_or_ip"))
            assertNotEquals(v.getString("site_or_ip"),JSONObject(LogEncoder(false,true).line(1,r)).get("site_or_ip"))
        }
    }
    @Test fun unsavedFlowKeepsOneSlotAndTerminalCounters() {
        val q=EventBuffer(1024)
        repeat(1000){i->
            val final=make(i+1,(i+1)%10==0)
            val opening=final.copy(open=true,down=0,problem=false,code=0)
            q.offer(opening)
            q.offer(opening.copy(down=3))
            q.offer(final)
        }
        val (all,gaps)=q.take(2048)
        assertEquals(0L,gaps)
        assertEquals(1000,all.size)
        assertEquals(100,all.count{it.issue})
        assertEquals(1000,all.distinctBy{it.id}.size)
        assertTrue(all.none{it.open})
        val open=make(12,false).copy(open=true)
        val fault=make(100,true)
        val tiny=EventBuffer(2)
        tiny.offer(open)
        tiny.offer(open.copy(session="other"))
        tiny.offer(fault)
        assertEquals(1L,tiny.lost)
        tiny.offer(open.copy(open=false,problem=true))
        val (flushed,lost)=tiny.take(3)
        assertEquals(2L,lost)
        assertTrue(flushed.all{it.issue})
        tiny.offer(open)
        tiny.clear()
        tiny.offer(open.copy(open=false))
        assertEquals(1,tiny.size())
        tiny.offer(open.copy(session="other"))
        assertTrue(tiny.take(2).first.last().open)
        tiny.offer(open.copy(session="other",open=false))
        assertEquals(1,tiny.size())
    }
    @Test fun boundedBufferPrioritizesFailures(){
        val q=EventBuffer(256)
        repeat(900){q.offer(make(it,false))}
        repeat(100){q.offer(make(it,true))}
        val (records,lost)=q.take(300)
        assertEquals(256,records.size)
        assertEquals(744L,lost)
        assertEquals(100,records.count{it.problem})
        repeat(1000){q.offer(make(it,true))}
        val (bad,dropped)=q.take(300)
        assertEquals(1000L,dropped+bad.size)
        assertEquals(0,q.size())
        q.offer(make(1));q.clear();assertTrue(q.take(1).first.isEmpty())
    }
    @Test fun closedRowsAccountForAllConnectionsAndFailures(){
        val rows=List(1000){make(it)}
        val batch=compactBatch(rows,false)
        assertEquals(100,batch.items.count{it.problem})
        assertEquals(1000,batch.items.sumOf{it.times})
        assertEquals(100000L,batch.items.sumOf{it.up})
        assertEquals(900*42L,batch.items.sumOf{it.down})
        assertEquals(1000,compactBatch(rows,true).items.size)
        val stages=rows.flatMap{listOf(it.copy(open=true),it)}
        assertEquals(1000,compactBatch(stages,false).items.sumOf{it.times})
    }
    @Test fun durationsAndExpiry(){
        for(s in listOf("0","31","-2","1.2","","999999999999"))assertNull(LogConfig.parseDays(s))
        for(n in listOf(1,7,30)) for(mib in listOf(16,64,128)){
            assertEquals(n,LogConfig.parseDays(n.toString()))
            val c=LogConfig(days=n,siteDays=n,mib=mib,capture=Capture.BRIEF,boot=19,until=900_010)
            assertTrue(c.enabled(10,19,false));assertFalse(c.enabled(10,20,false));assertFalse(c.enabled(900_010,19,false))
            assertTrue(c.expired(100,false,100+n*DAY));assertFalse(c.expired(101,true,100+n*DAY))
            assertEquals(1024L*1024*mib,c.bytes)
        }
    }
    @Test fun interruptionIsRecordedAtDetectionTimeOnly() {
        val id=java.util.UUID.randomUUID().toString()
        for(interrupted in listOf(true,false))repeat(10){
            val r=recoveryNotice(interrupted,id,112233,12)
            assertEquals(interrupted,r.open)
            assertTrue(r.issue)
            assertEquals(if(interrupted)id else "",r.session)
            assertEquals(0,r.duration)
            assertEquals(112233,r.time)
            assertEquals("",r.id)
            assertEquals("",recoveryNotice(interrupted,"invalid?link=secret",1,2).session)
        }
    }
    @Test fun fullFailureQueueIsBoundedAndClearDoesNotReviveOldLoss() {
        val q=EventBuffer(2048)
        val r=make(1,true)
        repeat(100000){q.offer(r)}
        assertEquals(2048,q.size())
        assertEquals(97952L,q.lost)
        q.clear()
        q.offer(make(1,false))
        repeat(2048){q.offer(r)}
        val (all,dropped)=q.take(2048)
        assertEquals(1L,dropped)
        assertTrue(all.all{it.problem})
    }
    @Test fun activeStreamsStaySeparateWithoutPretendingToBeFailures() {
        val a=make(7,false).copy(open=true,title="已收到首批数据")
        val b=a.copy(flow=99)
        assertNull(a.mergeKey())
        assertEquals(2,compactBatch(listOf(a,b),false).items.size)
        for((i,r) in listOf(a,b,a.copy(problem=true),a.copy(problem=true,open=false)).withIndex()){
            val exported=JSONObject(LogEncoder(false,true).line(1,r))
            assertEquals(i>=2,exported.getBoolean("issue"))
            assertEquals(i<3,exported.getBoolean("incomplete"))
        }
    }
    @Test fun differentSourcesDoNotMerge(){
        val r=make(1,false)
        val list=listOf(r,r.copy(flow=2,session="other"),r.copy(flow=3,node=-5),r.copy(flow=4,mode=1),
            r.copy(flow=5,rule=3),r.copy(flow=6,revision=2),r.copy(flow=7))
        val batch=compactBatch(list,false)
        assertEquals(6,batch.items.size)
        assertEquals(2,batch.items.single{it.flow==0L}.times)
    }
    @Test fun unfinishedBatchReplacedOnce(){
        repeat(20){
            val start=make(42).copy(kind="sites",site="",flow=0,open=true)
            val done=start.copy(open=false,problem=true,data=List(12){"$it · -3 → -3"}.joinToString("\n"))
            val r=compactBatch(listOf(start,start.copy(kind="switch"),done),false)
            assertEquals(2,r.items.size)
            assertEquals(12,r.items.single{it.kind=="sites"}.data.lines().size)
        }
    }
}
