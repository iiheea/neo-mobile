package local.rain.nativeapp

import android.content.Context
import org.json.JSONObject
import org.json.JSONArray
import java.io.File
import java.io.FileOutputStream
import java.net.IDN
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.Normalizer
import java.util.Locale

// The editor accepts a pasted web address. Only its validated domain may
// enter a preview, a rule or a log. Rule files still require a bare name.
internal fun websiteHost(input:String):String?=runCatching {
    val raw=input.trim()
    require(raw.length in 3..2048 && raw.none{it.isISOControl() || it=='\\'})
    siteName(raw)?.let{return it}
    val url=java.net.URI(if("://" in raw)raw else "https://$raw")
    require(url.scheme.lowercase(Locale.ROOT) in setOf("http","https") && !url.isOpaque)
    val authority=requireNotNull(url.rawAuthority)
    require(url.rawUserInfo==null && '@' !in authority && '%' !in authority)
    val port=authority.substringAfter(':',"")
    if(':' in authority)require(port.all{it in '0'..'9'} && port.toInt() in 1..65535)
    siteName(authority.substringBefore(':'))
}.getOrNull()

internal fun siteName(input:String):String?=runCatching {
    val text=Normalizer.normalize(input.trim().lowercase(Locale.ROOT),Normalizer.Form.NFC)
        .replace('。','.').replace('．','.').replace('｡','.').removeSuffix(".")
    require(text.length in 3..512 && '.' in text && text.none{it in "/\\?#:@%*[]" || it.isWhitespace()})
    val ascii=IDN.toASCII(text,IDN.USE_STD3_ASCII_RULES).lowercase(Locale.ROOT)
    val labels=ascii.split('.')
    require(ascii.length<=253 && labels.size>1 && labels.all{it.length in 1..63})
    require(labels.last().matches(Regex("[a-z][a-z0-9-]{1,62}")))
    val unicode=IDN.toUnicode(ascii)
    require(unicode.split('.').none{it.startsWith("xn--")})
    if(text.any{it.code>127})require(unicode==text)
    ascii
}.getOrNull()

// The core returns a preview code for a domain in rule mode. A site in
// the exact web list (5) still accepts personal exceptions. Signed packs
// may also repeat a built-in node (3), never a LAN or direct decision.
internal fun customizableSite(code:Int)=code==0 || code==5
internal fun compatibleNodePack(codes:IntArray)=codes.all{customizableSite(it) || it==3}

internal fun previewRoute(code:Int,packed:Boolean,exception:String?,temporary:Boolean):String=when {
    code==1 -> "局域网 · 直连"
    code==2 -> "国内规则 · 直连"
    code==3 -> "保护规则 · 节点"
    code==4 -> "共享服务或规则冲突，保持原有判断"
    !customizableSite(code) -> "无法设置此域名"
    packed -> "扩展规则 · 节点"
    exception!=null -> pathLabel(exception)+if(temporary)" · 仅本次" else " · 已记住"
    code==5 -> "网站规则 · 节点"
    else -> "Rain 会根据网站地址自动选择，无法判断时走节点"
}

@ConsistentCopyVisibility
internal data class RulePack private constructor(val v:Long,val hosts:List<String>,val source:String) {
    val name get()=if(v==0L)"内置规则" else "扩展 $v · ${hosts.size} 个站点"
    val hash by lazy {source.toByteArray().digestHex()}
    companion object {
        val builtin=RulePack(0,emptyList(),"")
        fun decode(s:String):RulePack {
            val fields=SignedData.fields(s,"RULES")
            val version=fields.first().toLong()
            require(version in 1..2_147_483_647L && version.toString()==fields.first() && fields[1]=="Rain-20-exact")
            val hosts=fields.drop(2)
            require(hosts.size in 1..512 && hosts.all{siteName(it)==it} && hosts.sorted().distinct()==hosts)
            return RulePack(version,hosts,s)
        }
    }
}
internal data class RouteConfig(val pack:RulePack=RulePack.builtin,val personal:Map<String,String> = emptyMap()) {
    init {
        require(personal.size<=128 && personal.all{(h,v)->siteName(h)==h && v in listOf("node","direct") && h !in pack.hosts})
    }
    fun writeTo(args:JSONObject){
        args.put("ruleVersion",pack.v).put("pack",JSONArray(pack.hosts)).put("personal",JSONObject(personal))
    }
}
internal data class RuleState(val current:RouteConfig=RouteConfig(),val previous:RulePack?=null,
    val highest:Long=0,val digest:String="",val changed:Long=0) {
    fun applyPack(next:RulePack,now:Long,restore:Boolean=false):RuleState {
        require(next.hash!=current.pack.hash){"已在使用"}
        if(restore) require(next==previous || next==RulePack.builtin)
        else require(next.v>highest || next.v==highest && next.hash==digest){"版本过旧或同号内容不同"}
        val config=RouteConfig(next,current.personal)
        return RuleState(config,current.pack,maxOf(next.v,highest),if(next.v>highest)next.hash else digest,now)
    }
    fun encode()=JSONObject().apply{
        put("schema",1);put("current",current.pack.source)
        previous?.let{put("previous",it.source)}
        put("personal",JSONObject(current.personal))
        put("highest",highest);put("digest",digest);put("changed",changed)
    }.toString().toByteArray()
    companion object {
        fun read(bytes:ByteArray):RuleState=with(JSONObject(bytes.toString(Charsets.UTF_8))){
            require(getInt("schema")==1)
            fun pack(key:String)=getString(key).let{if(it.isEmpty())RulePack.builtin else RulePack.decode(it)}
            val settings=getJSONObject("personal")
            val map=settings.keys().asSequence().associateWith {settings.getString(it)}
            val active=pack("current")
            val prev=if(has("previous"))pack("previous") else null
            val top=getLong("highest")
            val digest=getString("digest")
            require(top>=maxOf(active.v,prev?.v?:0) && (if(top==0L)digest=="" else digest.matches(Regex("[a-f0-9]{64}"))))
            for(p in listOfNotNull(active,prev)) if(p.v>0 && p.v==top)require(p.hash==digest)
            RuleState(RouteConfig(active,map),prev,top,digest,getLong("changed"))
        }
    }
}

internal class RuleStorage(private val file:File) {
    private val tmp=File(file.parentFile,file.name+".pending")
    @Synchronized fun read():RuleState {
        if(tmp.exists())tmp.delete()
        return if(!file.exists())RuleState() else RuleState.read(file.inputStream().use{it.limited(1_048_576)})
    }
    @Synchronized fun save(old:RuleState,next:RuleState,beforeMove:()->Unit={}) {
        check(read()==old)
        try {
            FileOutputStream(tmp).use {it.write(next.encode());it.fd.sync()}
            check(RuleState.read(tmp.readBytes())==next)
            beforeMove()
            Files.move(tmp.toPath(),file.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
        } finally {tmp.delete()}
    }
}
internal object RuleFiles {
    @Volatile private var store:RuleStorage?=null
    fun open(c:Context)=store?:synchronized(this){store?:RuleStorage(File(c.applicationContext.noBackupFilesDir,"route-prefs.json")).also{store=it}}
    fun config(c:Context)=try {open(c).read().current}catch(_:Exception){throw ImportFailure("规则资料不可读，请检查分流设置")}
}
