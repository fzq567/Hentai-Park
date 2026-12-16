package android.util
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
/** JVM 自检用的最小 AtomicFile 替身，只覆盖 RuntimeJournal 用到的 API。 */
class AtomicFile(private val base: File) {
    val baseFile: File get() = base
    fun openRead(): FileInputStream = FileInputStream(base)
    fun startWrite(): FileOutputStream {
        base.parentFile?.mkdirs()
        return FileOutputStream(base)
    }
    fun finishWrite(stream: FileOutputStream) {
        try { stream.flush(); stream.fd.sync() } finally { stream.close() }
    }
    fun failWrite(stream: FileOutputStream) {
        try { stream.close() } catch (_: Exception) {}
        base.delete()
    }
    fun delete() { base.delete() }
}
