package com.nisenonamae.anki2

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** ページが書き出したファイル(控え・ノートタイプなど)を、端末の「ダウンロード」に保存する。大きくても大丈夫なよう、少しずつ受け取る */
class Files(private val ctx: Context) {
    private class Job(val name: String, val mime: String, val tmp: File, val out: FileOutputStream)
    private val jobs = ConcurrentHashMap<Int, Job>()
    private val ids = AtomicInteger(0)

    fun begin(name: String, mime: String): Int {
        val id = ids.incrementAndGet()
        val safe = name.replace(Regex("""[\\/:*?"<>|]"""), "_").ifBlank { "download" }
        val tmp = File(ctx.cacheDir, "dl-$id.part")
        jobs[id] = Job(safe, mime.ifBlank { "application/octet-stream" }, tmp, FileOutputStream(tmp))
        return id
    }

    fun chunk(id: Int, b64: String) {
        val j = jobs[id] ?: return
        try { j.out.write(Base64.decode(b64, Base64.DEFAULT)) } catch (_: Exception) {}
    }

    fun fail(id: Int) {
        val j = jobs.remove(id) ?: return
        try { j.out.close() } catch (_: Exception) {}
        j.tmp.delete()
    }

    /** 保存できたらファイル名、だめなら null */
    fun end(id: Int): String? {
        val j = jobs.remove(id) ?: return null
        return try {
            j.out.close()
            if (Build.VERSION.SDK_INT >= 29) {
                val cv = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, j.name)
                    put(MediaStore.Downloads.MIME_TYPE, j.mime)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val r = ctx.contentResolver
                val uri = r.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: return null
                r.openOutputStream(uri)?.use { o -> j.tmp.inputStream().use { it.copyTo(o) } }
                cv.clear(); cv.put(MediaStore.Downloads.IS_PENDING, 0)
                r.update(uri, cv, null, null)
                j.name
            } else {
                val dir = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: return null
                val f = File(dir, j.name)
                j.tmp.copyTo(f, overwrite = true)
                f.absolutePath
            }
        } catch (e: Exception) {
            null
        } finally {
            j.tmp.delete()
        }
    }
}
