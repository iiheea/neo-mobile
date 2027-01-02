package local.rain.nativeapp

import org.json.JSONArray
import org.json.JSONObject
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.nodes.MappingNode
import org.yaml.snakeyaml.nodes.ScalarNode
import org.yaml.snakeyaml.nodes.SequenceNode
import java.io.InputStream
import java.io.StringReader
import java.net.URI
import java.net.URLDecoder
import java.util.Base64

const val MAX_FEED = 2 * 1024 * 1024
private const val MAX_NODES = 3000
class ImportFailure(val reason:String):Exception(reason)

data class Server(val label:String,val protocol:String,val flag:String,val id:Int=0) {
    internal val displayFlag=Regions.displayFlag(label,flag)
}
data class Feed(val servers:List<Server>,val used:Long?,val total:Long?,val expiry:Long?,
                val updated:Long,val sealedLink:String="",val fingerprint:String="",val sealedNodes:String="",
                val upload:Long?=null,val download:Long?=null,val format:String="",val ignored:Int=0) {
    fun pack():JSONArray {
        val rows=JSONArray()
        servers.forEach {rows.put(JSONArray().put(it.label).put(it.protocol).put(it.flag).put(it.id))}
        return JSONArray().put(rows).put(used?:-1L).put(total?:-1L).put(expiry?:-1L)
            .put(updated).put(sealedLink).put(fingerprint).put(sealedNodes)
            .put(upload?:-1L).put(download?:-1L).put(format)
    }
    companion object {
        fun unpack(data:JSONArray):Feed {
            val rows=data.getJSONArray(0)
            val servers=List(rows.length()) {i ->
                val row=rows.getJSONArray(i)
                val label=row.getString(0)
                val saved=row.getString(2)
                val flag=if(Regions.valid(saved)) saved else Regions.match(label)
                Server(Regions.title(label),row.getString(1),flag,row.getInt(3))
            }
            return Feed(servers,data.getLong(1).takeIf{it>=0},data.getLong(2).takeIf{it>0},
                data.getLong(3).takeIf{it>0},data.getLong(4),data.getString(5),data.getString(6),data.optString(7,""),
                data.optLong(8,-1).takeIf{it>=0},data.optLong(9,-1).takeIf{it>=0},data.optString(10,""))
        }
    }
}

fun httpsAddress(text:String):URI? = address(text)?.takeIf {
    it.scheme.equals("https",true) && it.port!=0 && it.toASCIIString().length<=8192
}

fun readBounded(input:InputStream):ByteArray {
    val result=java.io.ByteArrayOutputStream()
    val chunk=ByteArray(16384)
    while(true) {
        if(Thread.currentThread().isInterrupted) throw InterruptedException()
        val n=input.read(chunk)
        if(n<0) return result.toByteArray()
        if(n+result.size()>MAX_FEED) throw ImportFailure("订阅超过 2 MiB")
        result.write(chunk,0,n)
    }
}

private val clean=Regex("[\\p{Cc}\\p{Cf}]")
private val protocols=mapOf("ss" to "Shadowsocks","shadowsocks" to "Shadowsocks","ssr" to "SSR",
    "vmess" to "VMess","vless" to "VLESS","trojan" to "Trojan","tuic" to "TUIC",
    "hy2" to "Hysteria 2","hysteria2" to "Hysteria 2","hysteria" to "Hysteria",
    "wireguard" to "WireGuard","socks" to "SOCKS","socks5" to "SOCKS5","http" to "HTTP",
    "anytls" to "AnyTLS","shadowtls" to "ShadowTLS")

private fun decode64(text:String):String? {
    val body=text.replace("\r","").replace("\n","").replace('-','+').replace('_','/')
    return runCatching {String(Base64.getDecoder().decode(body),Charsets.UTF_8)}.getOrNull()
}

// Walk composed YAML nodes without constructing tagged objects or following
// recursive references. All outbound data stays separate from display metadata.
private class YamlValues {
    private val seen=java.util.IdentityHashMap<org.yaml.snakeyaml.nodes.Node,Boolean>()
    private var budget=MAX_FEED*2
    fun read(n:org.yaml.snakeyaml.nodes.Node,depth:Int=0):Any {
        if(depth>20 || --budget<0 || seen.put(n,true)!=null) throw ImportFailure("节点配置嵌套过深或存在循环")
        val result:Any=when(n) {
            is MappingNode -> JSONObject().apply {n.value.forEach {entry->
                val key=read(entry.keyNode,depth+1) as? String?:throw ImportFailure("节点字段无效")
                if(has(key) || key=="<<") throw ImportFailure("不支持重复或合并的节点字段")
                val value=read(entry.valueNode,depth+1)
                // YAML may tag a digit-only short ID as an integer. Its leading
                // zeroes and the spelling of other identity fields are significant.
                val literal=(entry.valueNode as? ScalarNode)?.value
                put(key,if(literal!=null && key in identityKeys) literal else value)
            }}
            is SequenceNode -> JSONArray().apply {n.value.forEach {put(read(it,depth+1))}}
            is ScalarNode -> {
                budget-=n.value.length
                if(budget<0) throw ImportFailure("节点配置过大")
                when(n.tag) {
                    org.yaml.snakeyaml.nodes.Tag.BOOL -> n.value.lowercase() in listOf("true","yes","on")
                    org.yaml.snakeyaml.nodes.Tag.INT -> n.value.toLongOrNull()?:n.value
                    else -> n.value
                }
            }
            else->throw ImportFailure("节点字段无效")
        }
        seen.remove(n);return result
    }
}

private val identityKeys=setOf("short-id","public-key","uuid","password","username","sni","servername","client-fingerprint","fingerprint")

internal fun outboundJSON(n:JSONObject):String {
    val type=when(val kind=n.optString("type").lowercase()) {"shadowsocks"->"ss";"hy2"->"hysteria2";"socks"->"socks5";else->kind}
    n.put("type",type)
    if(n.has("server_port")) {
        n.put("port",n.get("server_port"))
        if(type=="ss") n.put("cipher",n.optString("method"))
        if(type=="vmess") {n.put("alterId",n.optInt("alter_id"));n.put("cipher",n.optString("security","auto"))}
        n.optJSONObject("tls")?.let {tls->
            n.put("tls",tls.optBoolean("enabled"))
            val sni=tls.optString("server_name")
            n.put("sni",sni);n.put("servername",sni);n.put("alpn",tls.optJSONArray("alpn"))
            tls.optJSONObject("utls")?.let {n.put("client-fingerprint",it.optString("fingerprint"))}
            tls.optJSONObject("reality")?.takeIf {it.optBoolean("enabled")}?.let {
                n.put("reality-opts",JSONObject().put("public-key",it.optString("public_key")).put("short-id",it.optString("short_id")))
            }
        }
        n.optJSONObject("transport")?.let {
            val net=it.optString("type");n.put("network",net)
            when(net) {
                "ws"->n.put("ws-opts",it)
                "grpc"->n.put("grpc-opts",JSONObject().put("grpc-service-name",it.optString("service_name")))
            }
        }
    }
    return n.toString()
}

fun parseFeed(data:ByteArray,header:String?=null,configs:MutableList<String>?=null):Feed {
    if(data.size>MAX_FEED) throw ImportFailure("订阅超过 2 MiB")
    val raw=data.toString(Charsets.UTF_8).removePrefix("\uFEFF").trim()
    val text=if(raw.none {it==':' || it=='{' || it=='['}) decode64(raw)?.trim()?:raw else raw
    val servers=mutableListOf<Server>()
    var entriesSeen=0
    val counts=mutableMapOf<Pair<String,String>,Int>()
    val yaml=YamlValues()
    fun add(type:String,label:String,config:()->String) {
        val protocol=protocols[type.lowercase()]?:return
        if(servers.size>=MAX_NODES) throw ImportFailure("单次导入最多 3000 个节点")
        val name=label.take(160).replace(clean,"").trim().take(80)
            .takeUnless {it.isBlank() || "://" in it || '@' in it}?:"$protocol ${servers.size+1}"
        val key=name to protocol
        val n=(counts[key]?:0)+1;counts[key]=n
        val flag=Regions.match(name)
        val title=Regions.title(name)
        configs?.add(config())
        servers+=Server(if(n==1) title else "$title · $n",protocol,flag)
    }
    val format=when {
        text.startsWith("{") || text.startsWith("[")-> {
            val entries=if(text.startsWith("[")) JSONArray(text) else JSONObject(text).let {
                it.optJSONArray("outbounds")?:it.optJSONArray("proxies")?:JSONArray()
            }
            for(i in 0 until entries.length()) {
                val n=entries.optJSONObject(i)?:continue
                if(n.has("server") || n.optString("type") in protocols)entriesSeen++
                if(n.optString("server").isBlank()) continue
                add(n.optString("type"),n.optString("name",n.optString("tag"))) {outboundJSON(n)}
            }
            "JSON"
        }
        Regex("(?m)^proxies\\s*:").containsMatchIn(text)-> {
            // Inspect YAML nodes without constructing Java objects or expanding aliases.
            val limits=LoaderOptions().apply {maxAliasesForCollections=10;nestingDepthLimit=32;codePointLimit=MAX_FEED}
            val root=Yaml(limits).compose(StringReader(text)) as? MappingNode
            val proxies=root?.value?.find {(it.keyNode as? ScalarNode)?.value=="proxies"}?.valueNode as? SequenceNode
            entriesSeen=proxies?.value?.size?:0
            proxies?.value?.forEach { item ->
                val fields=(item as? MappingNode)?.value?:return@forEach
                fun field(key:String)=(fields.firstOrNull{(it.keyNode as? ScalarNode)?.value==key}?.valueNode as? ScalarNode)?.value.orEmpty()
                if(field("server").isNotBlank()) add(field("type"),field("name")) {outboundJSON(yaml.read(item) as JSONObject)}
            }
            "Clash YAML"
        }
        else -> {
            text.lineSequence().forEach { line ->
                val link=line.trim()
                if("://" in link)entriesSeen++
                if(link.length !in 8..16384 || "://" !in link) return@forEach
                val kind=link.substringBefore("://").lowercase()
                if(kind !in protocols || kind=="http") return@forEach
                val payload=link.substringAfter("://").substringBefore('#')
                val label=runCatching {URLDecoder.decode(link.substringAfter('#',""),"UTF-8")}.getOrDefault("")
                if(kind=="vmess" && '@' !in payload) {
                    val node=runCatching {JSONObject(decode64(payload)?:"")}.getOrNull()
                    if(node!=null && node.optString("add").isNotBlank()) add(kind,node.optString("ps",label)) {link}
                } else if(kind=="ssr" || (kind=="ss" && '@' !in payload)) {
                    val content=decode64(payload)?:return@forEach
                    if(':' in content) add(kind,label) {link}
                } else {
                    val endpoint=payload.substringBefore('?').substringAfterLast('@').substringBefore('/')
                    if(endpoint.substringBeforeLast(':',"").isNotBlank() && (endpoint.substringAfterLast(':').toIntOrNull()?:0) in 1..65535) add(kind,label) {link}
                }
            }
            if(text==raw) "分享链接" else "Base64"
        }
    }
    if(servers.isEmpty()) throw ImportFailure("未识别到节点，请检查订阅格式")
    val quota=header.orEmpty().split(';').associate {it.substringBefore('=').trim().lowercase() to it.substringAfter('=').trim().toLongOrNull()}
    val up=quota["upload"]?.takeIf{it>=0}; val down=quota["download"]?.takeIf{it>=0}
    val used=if(up!=null && down!=null && up<=Long.MAX_VALUE-down) up+down else null
    return Feed(servers,used,quota["total"]?.takeIf{it>0},quota["expire"]?.takeIf{it in 1..253402300799L},System.currentTimeMillis(),
        upload=up,download=down,format=format,ignored=(entriesSeen-servers.size).coerceAtLeast(0))
}
