package local.rain.nativeapp

import android.content.Context
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File
import java.util.concurrent.atomic.AtomicLong

// Keep the cutoff chosen when the user changes retention. A later
// increase must not bring back records whose deletion was still queued.
internal data class LogTrim(val basic:Long=0,val sites:Long=0,val size:Int=128) {
    fun include(old:LogConfig,next:LogConfig,now:Long):LogTrim = LogTrim(
        if(old.days==next.days)basic else maxOf(basic,now-minOf(old.days,next.days)*DAY),
        if(old.siteDays==next.siteDays)sites else maxOf(sites,now-minOf(old.siteDays,next.siteDays)*DAY),
        if(old.mib==next.mib)size else minOf(size,old.mib,next.mib)
    )
    fun cutoff(site:Boolean)=if(site)sites else basic
}

internal data class LogItem(val seq:Long,val record:LogRecord)
internal data class LogPage(val rows:List<LogItem>,val count:Long,val oldest:Long,val bytes:Long,val high:Long,val loss:Long,
                            val expired:Long,val evicted:Long,val uncertain:Boolean,val active:Int=0,
                            val hasMore:Boolean=false)
internal data class Batch(val items:List<LogRecord>,val replaced:Set<String>)
internal fun compactBatch(input:List<LogRecord>,individual:Boolean):Batch {
    val byId=linkedMapOf<String,LogRecord>()
    val replace=linkedSetOf<String>()
    val out=mutableListOf<LogRecord>()
    val merged=mutableMapOf<String,Int>()
    for((i,r) in input.withIndex()) {
        val key=r.id
        if(key.isNotEmpty() && (r.open || r.kind in listOf("flow","connect","switch","probe","network","sites","backup"))) {
            replace.add(key)
            byId[key]=r
        } else byId["#$i"]=r
    }
    for(r in byId.values) {
        val key=if(individual)null else r.mergeKey()
        val index=merged[key]
        if(index!=null) out[index]=out[index].merge(r)
        else {if(key!=null)merged[key]=out.size;out+=r}
    }
    return Batch(out,replace)
}

// One application-private DB. The owner serializes mutations. Readers release
// their cursor every page, including during an export to a slow provider.
internal class LogDatabase(context:Context,name:String="rain-journal.db"):SQLiteOpenHelper(context,name,null,1) {
    private val path=context.getDatabasePath(name)
    data class Snapshot(val filter:LogFilter,val high:Long,val revision:Long,val open:List<LogItem>)
    // Finished rows are append-only. Freeze only the mutable slots, within a
    // memory budget. A replacement need not invalidate a slow file export.
    fun snapshot(q:LogFilter):Snapshot {
        val high=high()
        val open=mutableListOf<LogItem>()
        var size=0
        var before=Long.MAX_VALUE
        while(true) {
            val rows=rows(q,high,before,256,true)
            size+=rows.sumOf{it.record.compact().length}
            check(size<=1024*1024 && open.size+rows.size<=2048){"Too many pending entries"}
            open+=rows
            if(rows.size<256)break
            before=rows.last().seq
        }
        return Snapshot(q,high,removed.get(),open)
    }
    fun readPage(snapshot:Snapshot,before:Long,limit:Int=256):List<LogItem> {
        check(removed.get()==snapshot.revision){"History was cleared, evicted or expired"}
        val stable=rows(snapshot.filter,snapshot.high,before,limit,false)
        if(snapshot.open.isEmpty())return stable
        // Disconnect seals slots in place. A row can then be present in
        // both sets with the same sequence. Keep its original frozen copy.
        val frozen=snapshot.open.asSequence().filter{it.seq<before}.take(limit).toList()
        return (frozen+stable).distinctBy{it.seq}.sortedByDescending{it.seq}.take(limit)
    }
    private var capacity=0L
    val removed=AtomicLong()
    override fun onConfigure(db:SQLiteDatabase) {
        db.disableWriteAheadLogging()
        db.rawQuery("PRAGMA secure_delete=ON",null).use{it.moveToFirst()}
        db.rawQuery("PRAGMA journal_size_limit=0",null).use{it.moveToFirst()}
    }
    override fun onCreate(db:SQLiteDatabase){
        db.execSQL("CREATE TABLE history(seq INTEGER PRIMARY KEY AUTOINCREMENT,t INTEGER NOT NULL,site INTEGER NOT NULL,bad INTEGER NOT NULL,kind TEXT NOT NULL,slot TEXT,body TEXT NOT NULL)")
        db.execSQL("CREATE INDEX by_time ON history(site,t)")
        db.execSQL("CREATE UNIQUE INDEX unfinished ON history(slot) WHERE slot IS NOT NULL")
        db.execSQL("CREATE TABLE counters(k TEXT PRIMARY KEY,n INTEGER NOT NULL)")
        db.execSQL("INSERT INTO counters VALUES('expired',0),('evicted',0),('lost',0)")
    }
    override fun onUpgrade(db:SQLiteDatabase,oldVersion:Int,newVersion:Int){error("未知日志版本")}
    fun bytes()=listOf("","-wal","-shm","-journal").sumOf{File(path.path+it).length()}
    private fun scalar(db:SQLiteDatabase,s:String,args:Array<String>?=null)=DatabaseUtils.longForQuery(db,s,args)
    private fun used(db:SQLiteDatabase)=(scalar(db,"PRAGMA page_count")-scalar(db,"PRAGMA freelist_count"))*db.pageSize
    private fun add(db:SQLiteDatabase,name:String,n:Long) {
        if(n>0)db.execSQL("UPDATE counters SET n=n+? WHERE k=?",arrayOf<Any>(n,name))
    }
    private inline fun transaction(db:SQLiteDatabase,block:()->Unit){
        db.beginTransaction()
        try {block();db.setTransactionSuccessful()} finally {db.endTransaction()}
    }
    // Leave enough for the entire rollback journal, even during cleanup.
    // A size change is applied only after old pages are reclaimed.
    private fun makeRoom(db:SQLiteDatabase,limit:Long,needed:Long) {
        var goal=limit-needed
        if(used(db)<=goal)return
        goal=(goal-limit/12).coerceAtLeast(128*1024)
        while(used(db)>goal) {
            var n=0L
            transaction(db) {
                db.execSQL("DELETE FROM history WHERE seq IN (SELECT seq FROM history ORDER BY bad,seq LIMIT 512)")
                n=scalar(db,"SELECT changes()")
                add(db,"evicted",n)
            }
            if(n==0L)break
            removed.incrementAndGet()
        }
    }
    fun enforce(c:LogConfig,now:Long,trim:LogTrim=LogTrim()){
        val db=writableDatabase
        val limit=minOf(c.bytes,trim.size*1048576L)*46/100
        var deleted=0L
        transaction(db){
            for(i in 0..1) {
                val cut=maxOf(trim.cutoff(i==1),now-(if(i==1)c.siteDays else c.days)*DAY)
                db.execSQL("DELETE FROM history WHERE site=? AND t<=?",arrayOf<Any>(i,cut))
                deleted+=scalar(db,"SELECT changes()")
            }
            add(db,"expired",deleted)
        }
        if(deleted>0)removed.incrementAndGet()
        if(capacity!=limit) {
            makeRoom(db,limit,256*1024)
            if(db.pageSize*scalar(db,"PRAGMA page_count")>limit)db.execSQL("VACUUM")
            check(db.setMaximumSize(limit)<=limit+db.pageSize)
            capacity=limit
        }
    }
    fun append(batch:Batch,c:LogConfig,lost:Long=0,now:Long=System.currentTimeMillis(),trim:LogTrim=LogTrim()) {
        if(capacity!=c.bytes*46/100)enforce(c,now)
        val db=writableDatabase
        val bodies=batch.items.map {it.compact()}
        val needed=bodies.sumOf {it.length*3L+260L}+128*1024
        makeRoom(db,capacity,needed)
        transaction(db) {
            if(batch.replaced.isNotEmpty())db.compileStatement("DELETE FROM history WHERE slot=? AND slot IS NOT NULL").use {del->
                for(key in batch.replaced) {
                    del.bindString(1,key)
                    del.executeUpdateDelete()
                }
            }
            db.compileStatement("INSERT INTO history(t,site,bad,kind,slot,body) VALUES(?,?,?,?,?,?)").use {insert->
                batch.items.forEachIndexed {i,r->
                    if(c.expired(r.end,r.detail,now) || r.end<=trim.cutoff(r.detail)) {add(db,"expired",1);return@forEachIndexed}
                    insert.bindLong(1,r.end)
                    insert.bindLong(2,if(r.detail)1L else 0L)
                    insert.bindLong(3,if(r.issue)1L else 0L)
                    insert.bindString(4,r.kind)
                    if(r.open && r.id.isNotBlank())insert.bindString(5,r.id) else insert.bindNull(5)
                    insert.bindString(6,bodies[i])
                    check(insert.executeInsert()>0)
                }
            }
            add(db,"lost",lost)
        }
    }
    // Closing a worker makes its unfinished slots immutable. Keep the
    // original incomplete flag and sequence in the record. No made-up close.
    fun sealPrevious(){
        writableDatabase.execSQL("UPDATE history SET slot=NULL WHERE slot IS NOT NULL")
    }
    fun sealSession(sid:String,through:Long=Long.MAX_VALUE){
        require(java.util.UUID.fromString(sid).toString()==sid && through>0L)
        // A flow slot is <36-character UUID>/<numeric sequence>.
        writableDatabase.execSQL("UPDATE history SET slot=NULL WHERE slot IS NOT NULL AND slot GLOB ? AND CAST(substr(slot,38) AS INTEGER)<=?",
            arrayOf<Any>("$sid/*",through))
    }
    fun clear() {
        val db=writableDatabase
        transaction(db) {db.delete("history",null,null);db.execSQL("UPDATE counters SET n=0")}
        removed.incrementAndGet()
        runCatching{db.execSQL("VACUUM")}
    }
    fun high()=scalar(readableDatabase,"SELECT COALESCE(MAX(seq),0) FROM history")
    fun rows(q:LogFilter,high:Long,before:Long=Long.MAX_VALUE,limit:Int=40,unfinished:Boolean?=null):List<LogItem> {
        require(limit in 1..512)
        val where=mutableListOf("seq<=?","seq<?","t>=?")
        val args=mutableListOf(high.toString(),before.toString(),q.since.toString())
        if(unfinished!=null)where+=if(unfinished)"slot IS NOT NULL" else "slot IS NULL"
        if(q.issues)where+="bad=1"
        if(q.kind.isNotEmpty()){where+="kind=?";args+=q.kind}
        if(q.text.isNotBlank()){where+="instr(lower(body),?)>0";args+=q.text.trim().take(253).lowercase()}
        if(q.group.isNotEmpty()){where+="instr(body,?)>0";args+=q.group}
        if(q.session.isNotEmpty()){where+="instr(body,?)>0";args+=q.session}
        val result=mutableListOf<LogItem>()
        readableDatabase.query("history",arrayOf("seq","body","bad"),where.joinToString(" AND "),args.toTypedArray(),
            null,null,"seq DESC",limit.toString()).use {cursor->
            while(cursor.moveToNext()) {
                val r=LogRecord.unpack(cursor.getString(1))
                // Older internal builds marked all unfinished rows as issues.
                // Preserve that historical flag for exports of those same rows.
                val record=if(r.open && !r.problem && cursor.getLong(2)!=0L)r.copy(problem=true) else r
                result+=LogItem(cursor.getLong(0),record)
            }
        }
        return result
    }
    fun page(q:LogFilter,before:Long,loss:Long,uncertain:Boolean,active:Int=0):LogPage {
        val db=readableDatabase
        val high=high()
        val counters=mutableMapOf<String,Long>()
        db.rawQuery("SELECT k,n FROM counters",null).use {c->while(c.moveToNext()) counters[c.getString(0)]=c.getLong(1)}
        // One look-ahead row prevents showing a dead pagination control at
        // a boundary of exactly 40 records. Keep the view bounded to 40.
        val candidates=rows(q,high,before,41)
        return LogPage(candidates.take(40),scalar(db,"SELECT COUNT(*) FROM history"),
            scalar(db,"SELECT COALESCE(MIN(t),0) FROM history"),bytes(),high,loss+counters.getValue("lost"),
            counters.getValue("expired"),counters.getValue("evicted"),uncertain,active,candidates.size>40)
    }
}
