package com.nascomic.reader.library.cover

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.nascomic.reader.format.BookOpener
import com.nascomic.reader.format.CancelSignal
import com.nascomic.reader.format.RenderedPageSource
import com.nascomic.reader.library.data.BookEntity
import com.nascomic.reader.library.data.ChapterEntity
import com.nascomic.reader.library.data.SourceEntity
import com.nascomic.reader.ui.reader.PageBitmapLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/**
 * 封面缩略图。
 *
 * 每本书取封面页（默认第 1 页）生成一张小图存在缓存里，书架直接读，不用每次解原图。
 * 缓存被系统清掉了会重新生成。
 */
class ThumbnailStore(private val context: Context) {

    private val dir: File = File(context.cacheDir, "reader/thumbs").apply { mkdirs() }

    data class Key(val bookId: Long, val contentVersion: Long, val coverPage: Int)

    fun key(book: BookEntity) = Key(book.id, book.contentVersion, book.coverPage)

    internal fun fileOf(book: BookEntity): File = fileOf(key(book))

    private fun fileOf(key: Key): File = File(dir, "b${key.bookId}-${key.contentVersion}-${key.coverPage}.jpg")

    /** 生成一本书的封面；打不开或没有页时返回 null，不回退到占位图 */
    suspend fun generate(
        book: BookEntity,
        source: SourceEntity,
        chapters: List<ChapterEntity>,
        opener: BookOpener,
        targetWidth: Int = TARGET_WIDTH,
    ): File? = withContext(Dispatchers.IO) {
        val signal = CancelSignal()
        // 取消时关闭阻塞中的远程请求，即使还没收到响应头。
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                signal.cancel()
            }
        }
        try {
            ensureActive()
            signal.run { generateBlocking(book, source, chapters, opener, targetWidth) { !isActive } }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            ensureActive()
            null
        } finally {
            watcher.cancel()
            signal.close()
        }
    }

    private fun generateBlocking(
        book: BookEntity,
        source: SourceEntity,
        chapters: List<ChapterEntity>,
        opener: BookOpener,
        targetWidth: Int,
        isCancelled: () -> Boolean,
    ): File? {
        // 首页只打开第一章；封面被设到别的章时由 opener 折算到那一章
        val pick = opener.coverPage(book, source, chapters, isCancelled)
        return pick.source.use { src ->
            val index = pick.index
            if (isCancelled() || index !in 0 until src.pageCount) return@use null
            // PDF 这类来源没有字节流，直接按尺寸渲染；返回 null（图片章）退回字节流
            val decoded = (src as? RenderedPageSource)
                ?.renderPage(index, targetWidth, targetWidth * 3 / 2)
                ?: src.openPage(index).use {
                    PageBitmapLoader.load(it, targetWidth, targetWidth * 3 / 2)
                }
                ?: return@use null

            try {
                if (isCancelled()) return@use null
                val scaled = scaleToWidth(decoded, targetWidth)
                try {
                    val out = fileOf(book)
                    if (publish(out, isCancelled) { stream ->
                        scaled.compress(Bitmap.CompressFormat.JPEG, 82, stream)
                    }) out else null
                } finally {
                    if (scaled !== decoded) scaled.recycle()
                }
            } finally {
                decoded.recycle()
            }
        }
    }

    /** Publish only a complete JPEG, with a single atomic rename in the destination directory. */
    internal fun publish(out: File, isCancelled: () -> Boolean = { false }, encode: (FileOutputStream) -> Boolean): Boolean {
        val tmp = runCatching { File.createTempFile(".cover-", ".tmp", out.parentFile) }.getOrNull() ?: return false
        return try {
            FileOutputStream(tmp).use { stream ->
                if (!encode(stream)) return false
                stream.fd.sync()
            }
            if (isCancelled() || tmp.length() == 0L) return false
            android.system.Os.rename(tmp.absolutePath, out.absolutePath)
            true
        } catch (_: Exception) {
            false
        } finally {
            tmp.delete()
        }
    }

    /** 读缓存好的封面，按所需尺寸降采样 */
    fun load(book: BookEntity, reqWidth: Int, reqHeight: Int): Bitmap? = load(key(book), reqWidth, reqHeight)

    fun load(key: Key, reqWidth: Int, reqHeight: Int): Bitmap? {
        val f = fileOf(key)
        if (!f.isFile) return null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(f.absolutePath, bounds)
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, reqWidth, reqHeight)
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            BitmapFactory.decodeFile(f.absolutePath, opts)
        } catch (_: Throwable) {
            null
        }
    }

    fun invalidate(bookId: Long) {
        dir.listFiles { _, name -> name.startsWith("b$bookId-") || name == "b$bookId.jpg" }
            ?.forEach { runCatching { it.delete() } }
    }

    /**
     * 清掉不属于现存书的残留，再按总体积收一遍。
     *
     * 只删「书已经不在」的图不够——在库的书多了，缩略图总量照样会涨上去；
     * 超过 [MAX_BYTES] 就按最久没动过的先删，下次滚到再生成。
     */
    fun prune(aliveIds: Set<Long>) {
        val alive = ArrayList<File>()
        dir.listFiles()?.forEach { f ->
            if (f.name.startsWith(".cover-")) {
                if (f.lastModified() < System.currentTimeMillis() - 24 * 60 * 60 * 1000L) f.delete()
                return@forEach
            }
            val id = f.name.removePrefix("b").substringBefore('-').toLongOrNull()
            if (id == null || id !in aliveIds) {
                runCatching { f.delete() }
            } else {
                alive += f
            }
        }
        var total = alive.sumOf { it.length() }
        if (total <= MAX_BYTES) return
        for (f in alive.sortedBy { it.lastModified() }) {
            if (total <= MAX_BYTES) break
            val size = f.length()
            if (runCatching { f.delete() }.getOrDefault(false)) total -= size
        }
    }

    private fun scaleToWidth(src: Bitmap, targetWidth: Int): Bitmap {
        if (src.width <= targetWidth) return src
        val h = (src.height.toFloat() * targetWidth / src.width).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, targetWidth, h, true)
    }

    private fun sampleSize(w: Int, h: Int, maxW: Int, maxH: Int): Int {
        if (w <= 0 || h <= 0 || maxW <= 0 || maxH <= 0) return 1
        var sample = 1
        while (w / (sample * 2) >= maxW && h / (sample * 2) >= maxH) {
            sample *= 2
            if (sample >= 16) break
        }
        return sample
    }

    private companion object {
        /** 三列网格下每格约 110dp，@3x 屏幕约 330px，留一点余量 */
        const val TARGET_WIDTH = 360

        /** 封面缓存的软上限：缩略图总量要封顶，不能随书库无限增长 */
        const val MAX_BYTES = 128L * 1024 * 1024
    }
}
