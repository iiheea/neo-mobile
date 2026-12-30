package local.rain.nativeapp

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.util.concurrent.atomic.AtomicInteger

// Only accept the result of ACTION_CREATE_DOCUMENT. Never call this helper
// for an input document, an existing subscription, or an arbitrary file path.
internal class CreatedDocument(private val remove:()->Boolean) {
    private val state=AtomicInteger()
    fun publish()=state.compareAndSet(0,1)
    fun discard():Boolean {
        if(!state.compareAndSet(0,2))return true
        return runCatching(remove).getOrDefault(false)
    }
    companion object {
        fun from(c:Context,uri:Uri):CreatedDocument {
            require(uri.scheme=="content")
            val app=c.applicationContext
            return CreatedDocument {
                if(DocumentsContract.isDocumentUri(app,uri))
                    DocumentsContract.deleteDocument(app.contentResolver,uri)
                else false
            }
        }
    }
}

internal fun RainActivity.discardNewDocument(uri:Uri,message:String) {
    val file=CreatedDocument.from(this,uri)
    Thread({
        val deleted=file.discard()
        handler.post {if(!isDestroyed)notice(message+if(deleted)"" else "，请删除未完成的文件")}
    },"Rain 文件清理").start()
}
