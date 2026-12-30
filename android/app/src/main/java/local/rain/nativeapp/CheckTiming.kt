package local.rain.nativeapp

// These numbers are for the built-in test sites only. Times for the
// successful request are a breakdown of the total, never extra stages.
internal fun describePreflight(fields:List<String>,code:Int,direct:Boolean):String {
    if(fields.size!=7 || code==0)return ""
    val values=fields.map{it.toIntOrNull()?:return ""}
    val winner=values[0]
    val primary=values[1]
    val alternate=values[2]
    val total=values[3]
    val offset=values[4]
    val dial=values[5]
    val tls=values[6]
    if(winner !in 0..2 || primary !in -16..65535 || alternate !in -16..65535 ||
        primary==0 || total !in 0..120000 || offset !in 0..total ||
        dial !in -1..total || tls !in -1..total || (dial<0)!=(tls<0))return ""
    if(code>0) {
        if(winner==0 || code!=values[winner] || values[3-winner]>0)return ""
        if(dial>=0 && (direct || offset+dial+tls+code>total+1))return ""
    } else if(primary>0 || alternate>0 || dial>=0)return ""
    fun score(n:Int)=when {
        n==0 -> "未启动"
        n<0 -> "${probeError(n)} ($n)"
        direct -> "可达 $n ms"
        else -> "响应 $n ms"
    }
    val lines=mutableListOf("网页检测共 $total ms · 主站 ${score(primary)} · 备站 ${score(alternate)}")
    if(dial>=0) {
        val label=if(winner==1)"主站" else "备站"
        val start=if(offset>0)"晚 $offset ms 发起，" else ""
        lines+="$label · ${start}建连 $dial ms · TLS 握手 $tls ms · 等待响应 $code ms"
    }
    return lines.joinToString("\n")
}
