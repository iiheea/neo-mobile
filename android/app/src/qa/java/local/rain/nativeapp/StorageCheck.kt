package local.rain.nativeapp

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import android.os.SystemClock
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Instrument only the dedicated validation package. No network or real feeds. */
class StorageCheck:Instrumentation() {
    override fun onCreate(arguments:Bundle?) {super.onCreate(arguments);start()}
    override fun onStart() {
        val result=Bundle()
        try {
            check(targetContext.packageName=="com.xiaosaik.rain.validation")
            check(context.packageName==targetContext.packageName)
            val rows=mutableListOf<String>()
            fun report(s:String) {rows+=s;sendStatus(0,Bundle().apply {putString("stream","$s\n")})}
            val key=UUID.randomUUID().toString()
            val base=System.currentTimeMillis()
            fun record(i:Int):LogRecord {
                val fail=i%10==0
                return LogRecord(base+i,10000L+i,"flow",if(fail)"拒绝连接" else "收到数据后结束",key,key,2,-2,0,
                    site="cdn-${i%123}.example.org",protocol="tcp",port=443,family=4,reason="protected",path="node",
                    code=if(fail)-6 else 0,problem=fail,data=if(i%17==0)"=测试,English \"A\"\n换行" else "",
                    duration=234,first=if(fail)0 else 175,up=123,down=if(fail)0 else 550,times=1,flow=i.toLong()+1)
            }
            val db=LogDatabase(targetContext,"qa-only.db")
            try {
                db.clear()
                // Sealing on disconnect must not duplicate an unfinished event in
                // a snapshot already being exported. Test both plain and filtered pages.
                for(mib in listOf(16,64,128)) repeat(10) { turn->
                    val cfg=LogConfig(mib=mib)
                    db.enforce(cfg,base)
                    repeat(8){batch->
                        val events=List(100){i->record(batch*100+i).copy(open=i%7==0)}
                        db.append(compactBatch(events,true),cfg,now=base)
                    }
                    val queries=listOf(LogFilter(),LogFilter(issues=true),LogFilter(text="cdn-7."))
                    val frozen=queries.map{db.snapshot(it)}
                    val expected=queries.map{q->
                        val first=db.rows(q,db.high(),limit=512)
                        if(first.size<512)first else first+db.rows(q,db.high(),first.last().seq,512)
                    }
                    if(turn%2==0)db.sealSession(key) else db.sealPrevious()
                    check(db.snapshot(LogFilter()).open.isEmpty())
                    for((index,cut) in frozen.withIndex()) {
                        val all=mutableListOf<LogItem>()
                        var before=Long.MAX_VALUE
                        val limit=listOf(13,256,100)[index]
                        while(true) {
                            val page=db.readPage(cut,before,limit)
                            if(page.isEmpty())break
                            all+=page
                            before=page.last().seq
                        }
                        check(all==expected[index]){"sealed rows=${all.size} expected=${expected[index].size} duplicates=${all.size-all.distinctBy{it.seq}.size}"}
                    }
                    db.clear()
                    report("sealed cap=$mib round=$turn checked=800 queries=3 result=PASS")
                }
                for(mib in listOf(16,64,128)){
                    val c=LogConfig(mib=mib)
                    db.enforce(c,base)
                    val start=SystemClock.elapsedRealtime()
                    val n=when(mib){16->30000;64->20000;else->100000}
                    var high=0L
                    var peak=0L
                    var maxWrite=0L
                    repeat(n/100){batch->
                        val records=List(100){record(batch*100+it)}
                        val since=SystemClock.elapsedRealtime()
                        db.append(compactBatch(records,true),c,now=base)
                        maxWrite=maxOf(maxWrite,SystemClock.elapsedRealtime()-since)
                        if(batch%10==0){peak=maxOf(peak,db.bytes());check(peak<=c.bytes)}
                        if(batch==9) {
                            val errors=db.rows(LogFilter(issues=true),db.high(),limit=256)
                            check(errors.size==100 && errors.all{it.record.code==-6})
                            check(db.rows(LogFilter(text="CDN-2.EXAMPLE.ORG"),db.high()).all{it.record.site=="cdn-2.example.org"})
                            report("cap=$mib first=1000 failures=${errors.size}")
                        }
                        if(batch==99)high=db.high()
                    }
                    val p=db.page(LogFilter(),Long.MAX_VALUE,0,false)
                    check(p.count+p.evicted==n.toLong())
                    check(p.bytes<=c.bytes)
                    if(mib>=64){
                        var before=Long.MAX_VALUE
                        var found=0
                        while(true) {
                            val rowsPage=db.rows(LogFilter(),high,before,256)
                            if(rowsPage.isEmpty())break
                            check(rowsPage.all{it.seq<=high && it.seq<before})
                            before=rowsPage.last().seq
                            found+=rowsPage.size
                        }
                        check(found==10000)
                        report("cap=$mib frozen=$found after=$n")
                    }else check(p.evicted>0)
                    report("cap=$mib inserted=$n retained=${p.count} evicted=${p.evicted} peak=$peak elapsedMs=${SystemClock.elapsedRealtime()-start} maxBatchMs=$maxWrite")
                    if(mib==128) {
                        check(p.count==100000L)
                        val dir=targetContext.filesDir
                        val csv=LogEncoder(true,false)
                        val json=LogEncoder(true,true)
                        var written=0
                        var before=Long.MAX_VALUE
                        File(dir,"rows.csv").bufferedWriter().use{a->
                            File(dir,"rows.jsonl").bufferedWriter().use{b->
                                a.write(csv.header())
                                while(true) {
                                    val page=db.rows(LogFilter(),p.high,before,256)
                                    if(page.isEmpty())break
                                    for(row in page) {
                                        a.write(csv.line(row.seq,row.record))
                                        val line=json.line(row.seq,row.record)
                                        b.write(line)
                                        if(written%100==0)check(JSONObject(line).getLong("seq")==row.seq)
                                        written++
                                    }
                                    before=page.last().seq
                                }
                            }
                        }
                        check(written==100000)
                        report("exported=$written format=csv,jsonl")
                    }
                    db.enforce(c,base+2*DAY)
                    val expired=db.page(LogFilter(),Long.MAX_VALUE,0,false)
                    check(expired.count==0L && expired.expired==p.count)
                    db.clear()
                    check(db.high()==0L)
                }
                val c=LogConfig(mib=16)
                db.enforce(c,base)
                val open=record(7).copy(open=true)
                repeat(20){
                    db.append(compactBatch(listOf(open),false),c)
                    check(db.rows(LogFilter(),db.high()).first().record.open)
                    db.append(compactBatch(listOf(record(7)),false),c)
                    check(!db.rows(LogFilter(),db.high()).first().record.open)
                    db.clear()
                }
                report("replacePending=20 clear=20 result=PASS")
                for(mib in listOf(16,64,128)) repeat(10) { round->
                    val cfg=LogConfig(mib=mib)
                    db.enforce(cfg,base)
                    fun writePage(batch:Int,mark:Boolean) {
                        val items=List(100){i->record(batch*100+i).copy(open=mark && i%17==0)}
                        db.append(compactBatch(items,true),cfg,now=base)
                    }
                    repeat(100){writePage(it,true)}
                    val snapshot=db.snapshot(LogFilter())
                    check(snapshot.open.size==600)
                    val errors=db.snapshot(LogFilter(issues=true))
                    var count=0
                    var before=Long.MAX_VALUE
                    repeat(100){i->
                        writePage(i+100,true)
                        if(i%10==0) {
                            val done=List(6){record(i*100+17*it)}
                            db.append(compactBatch(done,true),cfg,now=base)
                        }
                        val page=db.readPage(snapshot,before,100)
                        check(page.size==100 && page.all{it.seq==snapshot.high-count++})
                        check(page.count{it.record.open}==6)
                        before=page.last().seq
                    }
                    check(count==10000 && db.readPage(snapshot,before).isEmpty())
                    check(db.readPage(errors,Long.MAX_VALUE).all{it.record.issue})
                    check(db.bytes()<=cfg.bytes)
                    if(round%2==0)db.enforce(cfg,base+DAY*2) else db.clear()
                    check(runCatching{db.readPage(snapshot,Long.MAX_VALUE)}.isFailure)
                    db.clear()
                    report("concurrent cap=$mib round=$round frozen=$count appended=10000 changed=60 invalidated=true")
                }
            } finally {db.close()}
            result.putString("stream",rows.joinToString("\n"));finish(Activity.RESULT_OK,result)
        }catch(t:Throwable){
            result.putString("stream",t.stackTraceToString().take(2400));finish(Activity.RESULT_CANCELED,result)
        }
    }
}
