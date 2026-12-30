package local.rain.nativeapp

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

internal fun InputStream.limited(limit:Int):ByteArray {
    val out=ByteArrayOutputStream()
    val buffer=ByteArray(8192)
    while(true) {
        if(Thread.currentThread().isInterrupted)throw InterruptedException()
        val n=read(buffer)
        if(n<0)return out.toByteArray()
        require(n>0 && out.size()+n<=limit){"文件过大或不可读"}
        out.write(buffer,0,n)
    }
}
internal fun ByteArray.hexString()=joinToString(""){(it.toInt() and 255).toString(16).padStart(2,'0')}
internal fun ByteArray.digestHex()=MessageDigest.getInstance("SHA-256").digest(this).hexString()

internal object SignedData {
    // App release signing and rule pack signing are independent.
    private fun rsa(key:String) = KeyFactory.getInstance("RSA")
        .generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(key)))
    private val appKey by lazy { rsa("MIIBojANBgkqhkiG9w0BAQEFAAOCAY8AMIIBigKCAYEA21iUy6oWO3rBHavn3W82Z5lmQ9ne/5a1bRfsjXg5vb/t6zGoWo1Pt3sl85jkLVKP/RZvyjy2xrFinTUwm3pg/hxYP2f64ILb5pVs4HVaTpguVDNr/sa+p0Mhkq8VE5mquLLE5OJv3FNhm9Ga0HdSMt0epOF822LPVysVvUzoAnBw6e/W4x6ma3sTqtLIzvrhdVGc0NZ41MTwdUzeXjZgKN3wO5SBUffz3Az/NXCWmCwPcHzToWg28NdxJO6Z61KN9DauHkt9CuYzb/YhYnHDsrebVniAaCeu96fpw88M+9skQsg3T3Jm3n+z7gvSZvUFnOnW5r6StYtxNYo0BUN3QtSXYQwIKeI/pWxPKD1xKtCbplkYi04rvI0G6J6MHv1hJYo/k8jzpYFdXe2btWYfk5EdQ0OCmhR9NdZ2rNK0EbV0TQT7UarBHChWXHr02eh1+EFO1FifOkw+H9+K8/b3k1efSGLaf//zjuJ8ijaIsUKeFYHAdQeevVtib/m1oMvxAgMBAAE=") }
    private val rulesKey by lazy { rsa("MIIBojANBgkqhkiG9w0BAQEFAAOCAY8AMIIBigKCAYEAwW6MNX9zxcXtmlFTtlXv8xrG/kb2Q/8OK/w0/3zrHrFTuoJlMr9yIgjwIyIdyYp4bq4zAMl6FKvyXpaN8/Ea7cWKDKDBQh20Wpx4sj+jkzWAwTf2AS4jJle7CVku0G0YIlDN/TMXziFd1GiTd5jWtErC7AvpxLwYYDRPM5Y1qHIRPtJT3OuWWi8fBcNESU136DChyzXmnkZYcgaRyktGSz7S3K5Kn9oBsFUQ1XctyWQTVU/IUfUiX3Cd4YKgYjbU0Aq01YWy5QA/o5DCb1VaO8feLCd1uGsGgKXtwoh6kjooSrUR8Qrab+H5IdK/9ZBBj/IN9u4EqigCZVmHpIeQEYmuMuvanazF6nK3kypNCz/JmYZQBzgrAPwyCNihvHVxfQOHEE4nGb7AVXwd6SivoxHjEHE2DRQNXdsUnf/PmW562bu1eo2sObo7zQWeuCV1Dls6ZG8SigCpgp8pgN5mEmymcVo2On3RxF0rG731+hHCvdL5303EUC4nWqe5wQ0BAgMBAAE=") }
    fun fields(text:String,type:String):List<String> {
        require(text.length in 520..262800 && text.endsWith('\n') && '\r' !in text && '\u0000' !in text)
        val line=text.indexOf('\n')
        require(line==512)
        val sig=Base64.getDecoder().decode(text.substring(0,line))
        val body=text.substring(line+1)
        require(body.startsWith("RAIN-$type-1\n"))
        val verifier=Signature.getInstance("SHA256withRSA")
        verifier.initVerify(when(type) {
            "APP" -> appKey
            "RULES" -> rulesKey
            else -> error("Unknown signed document")
        })
        verifier.update(body.toByteArray(Charsets.UTF_8))
        require(verifier.verify(sig)){"签名不符"}
        return body.dropLast(1).split('\n').drop(1)
    }
}
