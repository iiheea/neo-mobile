package local.rain.nativeapp

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal const val DAY=86_400_000L
internal enum class Capture { OFF, BRIEF, SESSION, ALWAYS }
internal data class LogConfig(
    val basic:Boolean=true,val days:Int=7,val siteDays:Int=1,val mib:Int=64,
    val capture:Capture=Capture.OFF,val until:Long=0L,val boot:Int=-1
) {
    init {require(days in 1..30 && siteDays in 1..30 && mib in listOf(16,64,128))}
    val bytes get()=mib*1024L*1024
    fun enabled(now:Long,bootId:Int,session:Boolean)=when(capture) {
        Capture.OFF -> false
        Capture.BRIEF -> bootId==boot && boot>=0 && until-now in 1..900_000
        Capture.SESSION -> session
        Capture.ALWAYS -> true
    }
    fun expired(at:Long,isSite:Boolean,now:Long)=at<=now-(if(isSite) siteDays else days)*DAY
    companion object {
        fun parseDays(value:String):Int? = value.trim().toIntOrNull()?.takeIf {it in 1..30}
    }
}
// The timestamp is when the missing confirmation was discovered on reopen.
// A killed process cannot report a reliable end time or the reason it ended.
internal fun recoveryNotice(interrupted:Boolean,prior:String,now:Long,elapsed:Long):LogRecord {
    val sid=prior.takeIf{interrupted && runCatching{java.util.UUID.fromString(it).toString()==it}.getOrDefault(false)}.orEmpty()
    return LogRecord(now,elapsed,"system",if(interrupted)"上次连接缺少结束确认" else "历史日志可能有缺失",
        session=sid,problem=true,open=interrupted,
        data=if(interrupted)"重新打开时发现。无法确认中断原因和结束时间，部分事件可能未保存。"
        else "检测到更早的异常退出或写入中断，无法确认缺失范围。")
}

internal data class LogFilter(val text:String="",val issues:Boolean=false,val since:Long=0,
                              val group:String="",val session:String="",val kind:String="",val windowMinutes:Int=0) {
    fun refresh(now:Long=System.currentTimeMillis())=
        if(windowMinutes>0)copy(since=now-windowMinutes*60_000L) else this
    fun scope():String=buildList {
        if(issues)add("仅看问题")
        if(kind.isNotBlank())add(if(kind=="flow")"站点连接" else logKinds[kind]?:"事件")
        if(since>0)add("自 "+DateTimeFormatter.ofPattern("MM-dd HH:mm:ss",Locale.ROOT)
            .format(Instant.ofEpochMilli(since).atZone(ZoneId.systemDefault())))
        if(session.isNotBlank())add("指定会话")
        if(group.isNotBlank())add("指定操作")
        if(text.isNotBlank())add("含“$text”")
    }.joinToString(" · ").ifEmpty{"全部记录"}
}

internal val logKinds=mapOf("connect" to "连接","switch" to "切换","network" to "网络","probe" to "测速","sites" to "站点检测",
    "flow" to "连接详情","dns" to "域名解析","feed" to "订阅","rules" to "规则","update" to "应用更新","backup" to "备用",
    "system" to "系统","mark" to "手动标记","health" to "线路状态")
internal fun pathLabel(path:String)=when(path){
    "node","RainNode" -> "节点"
    "direct","DIRECT" -> "直连"
    "dns" -> "解析"
    "reject","BLOCK" -> "已阻止"
    else -> "未确认"
}
internal fun routeReason(why:String)=when(why){
    "ip"->"仅 IP"
    "mainland"->"国内规则"
    "protected"->"节点规则"
    "tls"->"TLS 域名规则"
    "lan"->"局域网"
    "classified"->"双栈地址判断"
    "retry4"->"同站新连接优先 IPv4"
    "retry6"->"同站新连接优先 IPv6"
    "default"->"默认节点"
    "unmapped"->"失效地址或入口不可用"
    "tundns"->"隧道内部 DNS 地址"
    "mode"->"当前模式"
    "exception"->"单站例外"
    "pack"->"扩展规则"
    "virtual"->"临时地址"
    "nohint"->"未返回地址提示"
    "system"->"系统解析"
    "remote"->"节点解析"
    else->"未知"
}
internal data class LogRecord(
    val time:Long,val elapsed:Long,val kind:String,val title:String,
    val op:String="",val session:String="",val revision:Long=0,val node:Int=0,val mode:Int=-1,
    val rule:Long=0,val site:String="",val protocol:String="",val family:Int=0,val port:Int=0,
    val path:String="",val reason:String="",val code:Int=0,val problem:Boolean=false,
    val data:String="",val duration:Long=0,val first:Long=0,val up:Long=0,val down:Long=0,
    val times:Int=1,val end:Long=time,val open:Boolean=false,val flow:Long=0,
    val zone:String=ZoneId.systemDefault().id
) {
    val detail get()=kind=="flow" || kind=="dns"
    // A long-running connection is incomplete by definition. Only reported
    // faults or an explicit recovery notice belong in the problems filter.
    val issue get()=problem
    val id get()=if(op.isEmpty() || (detail && flow==0L)) "" else if(detail) "$session/$flow" else "$kind/$op"
    fun compact()=JSONArray(listOf(time,elapsed,kind,title,op,session,revision,node,mode,rule,site,protocol,family,port,
        path,reason,code,problem,data,duration,first,up,down,times,end,open,flow,zone)).toString()
    fun displayTime()=runCatching {timeFmt.format(Instant.ofEpochMilli(time).atZone(ZoneId.of(zone)))}.getOrDefault(time.toString())
    fun mergeKey():String?=if(kind=="flow" && !open && !issue && code==0 && down>0)
        "$session|$op|$revision|$node|$mode|$rule|$site|$protocol|$family|$port|$path|$reason|$title|${end/10000}" else null
    fun merge(r:LogRecord)=copy(time=minOf(time,r.time),end=maxOf(end,r.end),duration=maxOf(duration,r.duration),
        first=maxOf(first,r.first),up=up+r.up,down=down+r.down,times=times+r.times,flow=0)
    companion object {
        private val timeFmt=DateTimeFormatter.ofPattern("MM-dd HH:mm:ss.SSS",Locale.ROOT)
        private val host=Regex("[A-Za-z0-9_.-]{1,253}")
        private val ipv6=Regex("[0-9a-fA-F:.]{2,45}")
        private val opFormat=Regex("[0-9a-fA-F-]{36}")
        fun unpack(s:String):LogRecord=with(JSONArray(s)) {
            LogRecord(getLong(0),getLong(1),getString(2),getString(3),getString(4),getString(5),getLong(6),getInt(7),getInt(8),
              getLong(9),getString(10),getString(11),getInt(12),getInt(13),getString(14),getString(15),getInt(16),getBoolean(17),
              getString(18),getLong(19),getLong(20),getLong(21),getLong(22),getInt(23),getLong(24),getBoolean(25),getLong(26),getString(27))
        }
        // Fixed shape from the child. No free-form exception or URL can enter.
        fun parseFlow(row:List<String>,epoch:Long,session:String,elapsed:Long,node:Int):LogRecord?=runCatching {
            require(row.size==20 && row[0]=="flow" && epoch>0 && row[1].toLong()==epoch)
            val op=row[3];require(opFormat.matches(op))
            val proto=row[7];require(proto in listOf("dns","tcp","udp"))
            val name=row[10].takeIf{it!="-" && (host.matches(it) || (it.count{c->c==':'}>=2 && ipv6.matches(it)))}.orEmpty()
            val path=row[11];val why=row[12]
            require(pathLabel(path)!="未确认" && routeReason(why)!="未知")
            val code=row[14].toInt();val stage=row[13]
            val duration=row[18].toLong()
            val start=row[19].toLong()
            val label=when(stage){
                "dns"->when(code){0->"收到解析答复";3->"域名不存在";2->"解析服务失败";5->"解析被拒绝";else->"解析异常"}
                "open"->"开始连接"
                "first"->"已收到首批数据"
                "received"->"收到数据后结束"
                "ended"->"已结束，未见回包"
                "blocked"->if(why=="tundns") "虚拟 DNS 未开放此端口" else "连接已阻止"
                "error"->when {
                    row[16].toLong()>0 -> if(code==-1)"已收数据，结束原因未明" else "已收数据，结束时"+probeError(code)
                    code==-1 -> "未见回包，原因未明"
                    else -> probeError(code)
                }
                else->error("invalid stage")
            }
            LogRecord(start,(elapsed-duration).coerceAtLeast(0),if(proto=="dns")"dns" else "flow",label,op,session,row[4].toLong(),node,
              row[5].toInt(),row[6].toLong(),name,proto,row[8].toInt(),row[9].toInt(),path,why,code,code!=0 || (stage=="ended" && row[15].toLong()>0 && row[16].toLong()==0L),
              duration=duration,first=row[17].toLong(),up=row[15].toLong(),down=row[16].toLong(),
              end=start+duration,open=stage=="open" || stage=="first",flow=row[2].toLong())
        }.getOrNull()
    }
}

// The same fields and order are used for both formats. The per-export salt
// makes pseudonyms stable within one file only. No look-up table is retained.
internal class LogEncoder(private val raw:Boolean,private val json:Boolean) {
    private val salt=ByteArray(16).also {SecureRandom().nextBytes(it)}
    private val digest=MessageDigest.getInstance("SHA-256")
    private fun site(name:String):String {
        if(raw || name.isBlank())return name
        digest.update(salt)
        return "站点-"+digest.digest(name.toByteArray()).take(8).joinToString(""){(it.toInt() and 255).toString(16).padStart(2,'0')}
    }
    private fun safe(s:String):String=if(s.trimStart().firstOrNull() in listOf('=','+','-','@') ||
        s.firstOrNull() in listOf('\r','\t','\n')) "'$s" else s
    private fun csv(v:Any)="\""+v.toString().replace("\"","\"\"")+"\""
    val columns=listOf("seq","time_ms","time_zone","uptime_ms","kind","summary","operation","session","network_revision","node_id",
        "mode","rules","site_or_ip","protocol","family","port","path","reason","code","issue","detail","duration_ms","first_ms",
        "up_bytes","down_bytes","count","end_ms","incomplete","flow_id")
    fun header()=if(json) "" else columns.joinToString(",",transform=::csv)+"\r\n"
    fun line(seq:Long,r:LogRecord):String {
        val values=with(r) {listOf(seq,time,zone,elapsed,kind,safe(title),op,session,revision,node,mode,rule,safe(site(site)),
            protocol,family,port,path,reason,code,issue,safe(data),duration,first,up,down,times,end,open,flow)}
        return if(json) JSONObject().apply{columns.forEachIndexed{i,c->put(c,values[i])}}.toString()+"\n"
            else values.joinToString(",",transform=::csv)+"\r\n"
    }
}
