package local.rain.nativeapp

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

internal const val MAX_APK=96L*1024*1024

// Report bytes actually written, with at most one UI update per percentage.
internal class UpdateOutput(private val sink:OutputStream,private val total:Long,private val changed:(Int)->Unit):OutputStream() {
    init {require(total in 1..MAX_APK)}
    private var count=0L
    private var percent=0
    override fun write(b:Int)=write(byteArrayOf(b.toByte()),0,1)
    override fun write(b:ByteArray,off:Int,len:Int) {
        require(count+len<=total)
        sink.write(b,off,len)
        count+=len
        val next=(100*count/total).toInt()
        if(next>percent) {
            percent=next
            changed(next)
        }
    }
}

// Accessed on the main thread only. A new process starts with no cached dot.
internal class StartupUpdate {
    var pending=true
        private set
    var available:AppRelease?=null
        private set

    fun finished(){pending=false}
    fun accept(verdict:UpdateVerdict,next:AppRelease) {
        when(verdict) {
            UpdateVerdict.NEW -> available=next
            UpdateVerdict.SAME -> available=null
            else -> error("Unverified update")
        }
    }
}

internal fun appVersion(version:String,code:Long)="$version ($code)"
internal fun packageSize(bytes:Long):String {
    require(bytes in 1..MAX_APK)
    return if(bytes<1048576) "${(bytes+1023)/1024} KiB"
    else String.format(java.util.Locale.ROOT,"%.1f MiB",bytes/1048576.0)
}
internal data class AppRelease(val id:String,val code:Long,val version:String,val minSdk:Int,val abi:String,
    val signer:String,val sha:String,val size:Long,val name:String,val changes:String) {
    companion object {
        fun read(text:String):AppRelease {
            val fields=SignedData.fields(text,"APP")
            require(fields.size==10)
            val (pkg,build,version,min,arch)=fields
            val (signer,digest,bytes,file,notes)=fields.drop(5)
            require(build.toLong() in 1..2_100_000_000 && min.toInt() in 1..200)
            require(pkg.matches(Regex("[a-z][a-z0-9_.]{1,159}")) && version.matches(Regex("[a-zA-Z0-9._-]{1,48}")))
            require(signer.matches(Regex("[a-f0-9]{64}")) && digest.matches(Regex("[a-f0-9]{64}")))
            require(file.matches(Regex("[A-Za-z0-9][a-zA-Z0-9._-]{1,110}\\.apk")) && bytes.toLong() in 1..MAX_APK)
            require(notes.length in 1..512 && notes.none{it.isISOControl()})
            return AppRelease(pkg,build.toLong(),version,min.toInt(),arch,signer,digest,bytes.toLong(),file,notes)
        }
    }
}
internal data class CurrentApp(val id:String,val code:Long,val signer:String,val sdk:Int,val abis:Set<String>,val sha:String)
internal enum class UpdateVerdict(val message:String) {
    WRONG_PACKAGE("包名不同，无法覆盖 Rain"),WRONG_SIGNER("签名不符，已拒绝"),OLD("这是较旧的构建，已拒绝"),
    COLLISION("同一构建号的文件不同，已拒绝"),ABI("处理器架构不匹配"),SDK("当前系统版本太低"),
    SAME("与本机安装的文件一致"),NEW("有更高版本"),MISMATCH("文件与签名清单不符"),STALE("渠道返回的版本早于上次确认，请核对来源")
}
internal fun compareRelease(installed:CurrentApp,next:AppRelease,previous:Long=0,lastHash:String="")=when{
    next.id!=installed.id -> UpdateVerdict.WRONG_PACKAGE
    next.signer!=installed.signer -> UpdateVerdict.WRONG_SIGNER
    next.abi !in installed.abis || next.abi!="arm64-v8a" -> UpdateVerdict.ABI
    next.minSdk>installed.sdk -> UpdateVerdict.SDK
    next.code<installed.code -> UpdateVerdict.OLD
    next.code<previous -> UpdateVerdict.STALE
    next.code==previous && lastHash!="" && next.sha!=lastHash -> UpdateVerdict.COLLISION
    next.code==installed.code -> if(next.sha==installed.sha)UpdateVerdict.SAME else UpdateVerdict.COLLISION
    else -> UpdateVerdict.NEW
}
internal fun AppRelease.sameFile(other:AppRelease)=copy(name=other.name,changes=other.changes)==other

internal fun releaseUrl(s:String):URI?=runCatching {
    val u=URI(s.trim())
    require(s.length<=1024 && u.scheme=="https" && !u.host.isNullOrEmpty() && u.userInfo==null && u.rawQuery==null && u.rawFragment==null)
    require(u.port==-1 || u.port in 1..65535)
    require(u.rawPath.matches(Regex("/[A-Za-z0-9/_.-]+")) && u.normalize()==u && !u.rawPath.endsWith("/"))
    u
}.getOrNull()

internal fun streamPackage(input:InputStream,out:OutputStream?,cap:Long=MAX_APK,alive:()->Boolean={true}):Pair<Long,String> {
    val digest=MessageDigest.getInstance("SHA-256")
    val buf=ByteArray(65536)
    var count=0L
    while(true) {
        if(!alive() || Thread.currentThread().isInterrupted)throw InterruptedException()
        val n=input.read(buf)
        if(n<0)break
        count+=n
        require(n>0 && count<=cap)
        digest.update(buf,0,n)
        out?.write(buf,0,n)
    }
    require(count>0)
    return count to digest.digest().hexString()
}
internal fun <T> readChannel(conn:HttpsURLConnection,limit:Long,close:()->Unit={conn.disconnect()},
    redirect:((URI)->T)?=null,consume:(InputStream)->T):T {
    var closed=false
    try {
        conn.instanceFollowRedirects=false;conn.useCaches=false
        conn.connectTimeout=7000;conn.readTimeout=12000
        conn.setRequestProperty("User-Agent","Rain-Update/1")
        conn.setRequestProperty("Accept-Encoding","identity")
        val code=conn.responseCode
        if (code in listOf(301,302,303,307,308) && redirect!=null) {
            val location=requireNotNull(conn.getHeaderField("Location"))
            val next=approvedReleaseRedirect(conn.url.toURI(),location)
            closed=true
            close()
            return redirect(next)
        }
        if(code!=200)throw java.io.IOException("HTTP $code")
        check(conn.contentLengthLong<=limit)
        return conn.inputStream.use(consume)
    } finally{if(!closed)close()}
}
