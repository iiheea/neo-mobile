package local.rain.nativeapp

import android.app.Dialog
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONArray
import java.net.URI
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.Future
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.HttpsURLConnection

internal object LinkStore {
    private const val ALIAS="rain-subscription-urls-v1"
    @Synchronized private fun key():SecretKey {
        val store=KeyStore.getInstance("AndroidKeyStore").apply {load(null)}
        (store.getKey(ALIAS,null) as? SecretKey)?.let {return it}
        val params=KeyGenParameterSpec.Builder(ALIAS,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore").apply{init(params)}.generateKey()
    }
    fun seal(url:String,context:String?=null):String {
        val cipher=Cipher.getInstance("AES/GCM/NoPadding").apply {init(Cipher.ENCRYPT_MODE,key())}
        if(context!=null) cipher.updateAAD(context.toByteArray())
        return Base64.getEncoder().encodeToString(cipher.iv+cipher.doFinal(url.toByteArray()))
    }
    fun open(value:String,context:String?=null):String {
        val b=Base64.getDecoder().decode(value)
        val cipher=Cipher.getInstance("AES/GCM/NoPadding").apply {init(Cipher.DECRYPT_MODE,key(),GCMParameterSpec(128,b,0,12))}
        if(context!=null) cipher.updateAAD(context.toByteArray())
        return cipher.doFinal(b,12,b.size-12).toString(Charsets.UTF_8)
    }
}

internal fun Feed.outbounds():JSONArray {
    if(sealedNodes.isEmpty()) throw ImportFailure(if(sealedLink.isEmpty()) "请重新导入节点配置" else "请先更新此订阅")
    return JSONArray(LinkStore.open(sealedNodes,"nodes-v1:$fingerprint")).also {require(it.length()==servers.size)}
}

private fun fingerprint(value:String)=Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(value.toByteArray()))

internal fun fetchSubscription(uri:URI,configs:MutableList<String>?=null,request:HttpsRequest=HttpsRequest(),
                               open:(URI)->HttpsURLConnection={it.toURL().openConnection() as HttpsURLConnection}):Feed {
    var target=httpsAddress(uri.toASCIIString())?:throw ImportFailure("请使用有效的 HTTPS 地址")
    repeat(3) {
        request.ensureActive()
        val connection=open(target)
        request.attach(connection)
        try {
            connection.instanceFollowRedirects=false;connection.useCaches=false
            connection.connectTimeout=8000;connection.readTimeout=10000
            connection.setRequestProperty("User-Agent","sing-box/1.14.3 Rain/${BuildConfig.VERSION_NAME} Android")
            request.ensureActive()
            when(val code=connection.responseCode) {
                200 -> {
                    if(connection.contentLengthLong>MAX_FEED) throw ImportFailure("订阅超过 2 MiB")
                    val bytes=connection.inputStream.use(::readBounded)
                    request.ensureActive()
                    return parseFeed(bytes,connection.getHeaderField("Subscription-Userinfo"),configs)
                }
                301,302,303,307,308 -> {
                    val location=connection.getHeaderField("Location")?:throw ImportFailure("重定向缺少地址")
                    val next=httpsAddress(target.resolve(location).toASCIIString())?:throw ImportFailure("仅允许 HTTPS 重定向")
                    fun port(uri:URI)=if(uri.port<0) 443 else uri.port
                    if(!target.host.equals(next.host,true) || port(target)!=port(next))
                        throw ImportFailure("已阻止跨站跳转，请填写最终订阅地址")
                    target=next
                }
                else->throw ImportFailure("订阅请求失败 · HTTP $code")
            }
        } finally {request.release(connection)}
    }
    throw ImportFailure("重定向次数过多")
}

class FeedTransfer(private val a:RainActivity) {
    private val worker=Executors.newSingleThreadExecutor()
    private var generation=0
    private var task:Future<*>?=null
    private var transfer:HttpsRequest?=null
    private var owner:Dialog?=null
    private val core=CoreWorker(a)
    private var decision:Dialog?=null
    private var onDrop:(()->Unit)?=null
    fun dismiss(popup:Dialog) {
        if(popup===owner)cancel()
        if(popup===decision){decision=null;onDrop?.invoke();onDrop=null}
    }
    private fun cancel() {
        generation++;task?.cancel(true);transfer?.cancel();transfer=null
        core.stop();task=null;owner=null
    }
    fun close() {cancel();worker.shutdownNow()}
    private val progress=mutableMapOf<Int,String>()
    fun status(s:Source)=progress[s.id]
    fun refresh(s:Source) {
        if(s.feed?.sealedLink.isNullOrEmpty()) return a.form(s)
        if(progress[s.id]=="正在更新…") return
        fun mark(text:String) {
            progress[s.id]=text
            if(a.page==2) a.pageList?.invalidateViews()
        }
        mark("正在更新…")
        load(s,s.name,s.enabled,"",false,null) {mark(it);a.log(it)}
    }
    fun load(s:Source?,name:String,enabled:Boolean,input:String,pasted:Boolean,popup:Dialog?,error:(String)->Unit) {
        if(a.storageIssue)return error("无法读取原资料，请重新打开应用")
        if(task!=null || decision!=null) return error("另一条订阅正在更新")
        val old=s?.feed
        val version=++generation
        owner=popup
        val request=HttpsRequest()
        transfer=request
        task=worker.submit {
            val configs=mutableListOf<String>()
            var retained=emptySet<Int>()
            val result=runCatching {
                val feed=if(pasted) {
                    parseFeed(input.toByteArray(),configs=configs).copy(fingerprint=fingerprint(input))
                } else {
                    val url=if(input.isNotEmpty()) input else LinkStore.open(old!!.sealedLink)
                    val uri=httpsAddress(url)?:throw ImportFailure("请输入完整的 HTTPS 链接")
                    val feed=fetchSubscription(uri,configs,request)
                    if(Thread.currentThread().isInterrupted) throw InterruptedException()
                    feed.copy(sealedLink=if(input.isEmpty()) old!!.sealedLink else LinkStore.seal(uri.toASCIIString()),fingerprint=fingerprint(uri.toASCIIString()))
                }
                if(Thread.currentThread().isInterrupted) throw InterruptedException()
                val status=core.inspect(configs)
                val keep=configs.indices.filter {status[it]==0}
                if(keep.isEmpty()) throw ImportFailure("sing-box 未找到有效节点，请检查配置")
                var incoming=keep.map {feed.servers[it]}
                val payload=JSONArray(keep.map {configs[it]}).toString()
                if(old!=null && old.sealedNodes.isNotEmpty()) {
                    // Decryption and comparison stay off the main thread. Only
                    // the matching IDs cross to the UI, never the raw strings.
                    val prior=runCatching {old.outbounds()}.getOrNull()
                    if(prior!=null) {
                        incoming=matchRefresh(old.servers,incoming,prior::getString){configs[keep[it]]}
                        retained=incoming.retainedIds()
                    }
                }
                feed.copy(servers=incoming,sealedNodes=LinkStore.seal(payload,"nodes-v1:${feed.fingerprint}"))
            }
            a.handler.post {
                if(version!=generation || a.isDestroyed) return@post
                task=null;transfer=null;owner=null
                if(popup!=null && (!popup.isShowing || popup!==a.dialog)) return@post
                if(s!=null && a.catalog.sources.none {it===s}) return@post
                if(s!=null && s.feed!==old) return@post error("订阅已变化，请重试")
                val feed=result.getOrElse {
                    return@post error(when(it) {
                        is ImportFailure->it.reason
                        is java.security.GeneralSecurityException->"链接保护失败，请重新输入订阅"
                        is javax.net.ssl.SSLException->"HTTPS 证书或连接验证失败"
                        is java.net.SocketTimeoutException->"订阅请求超时，请稍后再试"
                        is java.io.IOException->"无法读取订阅，请检查网络和链接"
                        else->"无法解析订阅，请检查格式"
                    })
                }
                fun conflictsWithConnection():Boolean {
                    if(s==null)return false
                    val active=a.usedNodes(s)
                    return active.isNotEmpty() && (old?.fingerprint!=feed.fingerprint || active.any{it !in retained})
                }
                if(conflictsWithConnection())
                    return@post error("在用节点或订阅来源已变化，原连接已保留。断开后可更新")
                if(a.catalog.sources.any {it!==s && it.feed?.fingerprint==feed.fingerprint}) return@post error("这条订阅已经导入")
                val finalName=if(popup==null && s!=null)s.name else name
                if(a.catalog.duplicate(finalName,s)) return@post error("这个名称已被使用")
                val diff=FeedDiff.check(old,feed,retained,configs.size-feed.servers.size)
                fun accept(){
                    decision=null;onDrop=null
                    if(version!=generation || a.storageIssue || (s!=null && (s.feed!==old || a.catalog.sources.none{it===s})) ||
                        a.catalog.duplicate(finalName,s) || a.catalog.sources.any{it!==s && it.feed?.fingerprint==feed.fingerprint}){
                        if(s!=null)progress.remove(s.id)
                        a.notice("订阅资料已变化，请重试");a.refresh();return
                    }
                    if(s!=null && conflictsWithConnection()){
                        progress.remove(s.id);a.notice("请先断开正在使用的订阅，原资料已保留");a.refresh();return
                    }
                    a.probes.reset()
                    if(s!=null && diff.changed)a.backups.invalidate(s)
                    a.catalog.importFeed(finalName,feed,s?.enabled?:enabled,s,retained,
                        Tunnel.session?.restoreNode?:a.catalog.current?.id)
                    if(s!=null)progress.remove(s.id)
                    a.save(true);popup?.dismiss();a.refresh(toEnd=s==null)
                    val message=(if(s==null)"已导入" else "已更新")+" ${feed.servers.size} 个节点"+if(diff.skipped>0) " · 跳过 ${diff.skipped} 个" else ""
                    a.log(message)
                }
                if(!diff.confirm)accept()
                else if(!a.foreground || popup==null && a.dialog!=null) {
                    error("有变化需要确认，请在订阅页重新更新")
                } else {
                    a.confirmAction("核对订阅变化",diff.message(diff.newRevision(old)),if(s==null)"只导入可用节点" else "确认替换",apply=::accept)
                    decision=a.dialog
                    onDrop={
                        if(s!=null)progress.remove(s.id)
                        if(!a.isDestroyed)a.pageList?.invalidateViews()
                    }
                }
            }
        }
    }
}
