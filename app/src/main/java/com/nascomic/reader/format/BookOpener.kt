package com.nascomic.reader.format

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.core.net.toUri
import com.nascomic.reader.format.archive.LibArchiveCatalog
import com.nascomic.reader.format.epub.EpubBookSource
import com.nascomic.reader.format.pdf.PdfBookSource
import com.nascomic.reader.format.tar.TarCatalog
import com.nascomic.reader.smb.SmbClient
import com.nascomic.reader.smb.SmbRandomAccess
import com.nascomic.reader.smb.SmbTarget
import com.nascomic.reader.webdav.HttpRandomAccess
import com.nascomic.reader.webdav.WebDavClient
import com.nascomic.reader.format.zip.RandomAccessData
import com.nascomic.reader.format.zip.ZipCatalog
import com.nascomic.reader.library.data.BookEntity
import com.nascomic.reader.library.data.ChapterEntity
import com.nascomic.reader.library.data.SourceEntity
import com.nascomic.reader.library.scan.SafWalker
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.nio.ByteBuffer

/**
 * 把数据库里的一条书记录变成可读的 [BookSource]。
 *
 * 两种书型在这里合流：
 * - 单行本：压缩包 → [ZipBookSource]；目录 → [FolderBookSource]
 * - 章回体：逐章构造（目录或压缩包），再拼成 [MultiChapterSource]
 */
class BookOpener(private val context: Context) {

    private val secrets by lazy { com.nascomic.reader.settings.SecretStore(context) }

    /** 格式相关的三档偏好：包内是否全加载、PDF 渲染质量、EPUB 快速解析 */
    private val readerPrefs by lazy { com.nascomic.reader.settings.ReaderPrefs(context) }
    private val rootOnly get() = !readerPrefs.loadAllInArchive
    private val pdfQuality get() = readerPrefs.pdfRenderQuality
    private val fastEpub get() = readerPrefs.fastEpub

    /** 副本下载的互斥锁，按文件绝对路径分 */
    private companion object {
        val fetchLocks = Array(32) { Any() }
    }

    /** 阅读路径：章页数信库里记的，省掉逐章打开 */
    fun open(book: BookEntity, source: SourceEntity, chapters: List<ChapterEntity>): BookSource =
        open(book, source, chapters, trustStoredPages = true)

    internal fun openForCoverPicker(
        book: BookEntity, source: SourceEntity, chapters: List<ChapterEntity>, cancel: CancelSignal,
    ): BookSource = cancel.run { open(book, source, chapters, trustStoredPages = true) }

    /**
     * 核对路径：章页数一律重数，并且读当前源文件。
     *
     * 健康检查是拿实际页数去比库里的记录；沿用库里那几列，等于自己跟自己比，
     * 文件被换掉、页数变了也永远看不出来。PDF / 7z / RAR 平时会用落盘副本，
     * 审计必须跳过这些副本重新取一份，否则源文件换了也还是在数旧文件。
     */
    fun openForAudit(
        book: BookEntity,
        source: SourceEntity,
        chapters: List<ChapterEntity>,
        isCancelled: () -> Boolean = { false },
    ): BookSource = open(
        book,
        source,
        chapters,
        trustStoredPages = false,
        audit = true,
        isCancelled = isCancelled,
    )

    private fun open(
        book: BookEntity,
        source: SourceEntity,
        chapters: List<ChapterEntity>,
        trustStoredPages: Boolean,
        audit: Boolean = false,
        isCancelled: () -> Boolean = { false },
    ): BookSource {
        // 落盘副本只在打开时才需要，顺手按总量收一次：进一本新书是天然的检查点
        runCatching { LocalCopies.trim(context) }
        return when (source.kind) {
            SourceEntity.KIND_WEBDAV -> {
                val client = WebDavClient(source.account, secrets.get(source.secretRef), source.endpoint)
                openWith(WebDavBackend(client)) {
                    openRemote(book, chapters, it, trustStoredPages, audit, isCancelled)
                }
            }
            SourceEntity.KIND_SMB -> {
                val target = SmbTarget.parse(source.endpoint ?: error("这个来源没有地址"))
                val client = SmbClient(target, source.account, secrets.get(source.secretRef))
                openWith(SmbBackend(client)) {
                    openRemote(book, chapters, it, trustStoredPages, audit, isCancelled)
                }
            }
            else -> openLocal(
                book,
                source.treeUri ?: error("这个来源没有目录授权"),
                chapters,
                trustStoredPages,
                audit,
                isCancelled,
            )
        }
    }

    /** 建好书源，并把 backend 的生命周期绑上去；中途失败也要把连接还掉 */
    private inline fun openWith(backend: RemoteBackend, open: (RemoteBackend) -> BookSource): BookSource =
        try {
            val inner = open(backend)
            // PDF 这类「按尺寸现画」的书源必须保住 RenderedPageSource 这个身份，
            // 否则阅读页会去调 openPage 拿字节流，而那条路对它是空的
            if (inner is RenderedPageSource) {
                RemoteRenderedSource(inner, inner, backend)
            } else {
                RemoteBookSource(inner, backend)
            }
        } catch (e: Throwable) {
            runCatching { backend.close() }
            throw e
        }

    // ---- 远程 ----

    /**
     * 远端只需要这几件事；WebDAV 与 SMB 各实现一份，打开书的逻辑只写一遍。
     *
     * [close] 必须有：SMB 的每一次 open 都是一整个会话（TCP + 认证 + tree connect），
     * 书关掉时不还回去，NAS 上就会攒下没人用的连接——浏览书架时连接持续累积，
     * 到它的会话上限就再也不让连了。
     */
    private interface RemoteBackend : java.io.Closeable {
        fun list(dir: String): List<RemoteItem>
        fun fileVersion(ref: String): String
        fun openStream(ref: String): InputStream
        /** 可取消的取字节；请求一建好就挂到 [cancel] 上 */
        fun openStream(ref: String, cancel: CancelSignal): InputStream = openStream(ref)
        fun randomAccess(ref: String): RandomAccessData
        fun download(ref: String, out: File, isCancelled: () -> Boolean)
    }

    private class RemoteItem(val ref: String, val name: String, val isDir: Boolean, val version: String)

    private class WebDavBackend(private val client: WebDavClient) : RemoteBackend {
        override fun list(dir: String): List<RemoteItem> =
            client.list(dir).map { RemoteItem(it.url, it.name, it.isDirectory, listOf(it.size, it.etag, it.lastModified).joinToString("|")) }

        override fun fileVersion(ref: String): String = client.fileVersion(ref)

        override fun openStream(ref: String): InputStream = client.openStream(ref)

        override fun openStream(ref: String, cancel: CancelSignal): InputStream =
            client.openStream(ref, cancel)

        override fun randomAccess(ref: String): RandomAccessData =
            HttpRandomAccess(client, ref, client.size(ref))

        override fun download(ref: String, out: File, isCancelled: () -> Boolean) =
            client.download(ref, out, isCancelled)

        /** HTTP 走共享的连接池，没有需要还的东西 */
        override fun close() = Unit
    }

    private class SmbBackend(private val client: SmbClient) : RemoteBackend {
        override fun list(dir: String): List<RemoteItem> =
            client.list(dir).map { RemoteItem(it.path, it.name, it.isDirectory, listOf(it.size, it.lastModified).joinToString("|")) }

        override fun fileVersion(ref: String): String = client.fileVersion(ref)

        override fun openStream(ref: String): InputStream = client.openStream(ref)

        override fun openStream(ref: String, cancel: CancelSignal): InputStream =
            client.openStream(ref, cancel)

        override fun randomAccess(ref: String): RandomAccessData =
            SmbRandomAccess(client, ref, client.size(ref))

        override fun download(ref: String, out: File, isCancelled: () -> Boolean) =
            client.download(ref, out, isCancelled)

        override fun close() = runCatching { client.close() }.let { }
    }

    /**
     * 书关掉时把远端会话一并还回去。
     *
     * 章与页的书源自己不持有连接（目录书源的 close 是空的），连接在 backend 手里，
     * 所以必须在这层把它们绑在一起。
     */
    private class RemoteBookSource(
        private val inner: BookSource,
        private val backend: RemoteBackend,
    ) : BookSource by inner {
        override fun close() {
            runCatching { inner.close() }
            runCatching { backend.close() }
        }
    }

    /**
     * 远程的「现画」书源（PDF）：除了还连接，还要把 [RenderedPageSource] 一起转出去。
     *
     * 委托 `BookSource by inner` 只会带上 BookSource 那一半接口，渲染能力会在包装时丢掉，
     * 阅读页于是按字节流去解，结果是一页都出不来。
     */
    private class RemoteRenderedSource(
        private val inner: BookSource,
        private val renderer: RenderedPageSource,
        private val backend: RemoteBackend,
    ) : BookSource by inner, RenderedPageSource {
        override fun renderPage(page: Int, width: Int, height: Int) =
            renderer.renderPage(page, width, height)

        override fun close() {
            runCatching { inner.close() }
            runCatching { backend.close() }
        }
    }

    /**
     * 远程书：单文件按字节区间读，目录书逐页取流，章回体逐章拼。
     */
    private fun openRemote(
        book: BookEntity,
        chapters: List<ChapterEntity>,
        backend: RemoteBackend,
        trustStoredPages: Boolean,
        audit: Boolean,
        isCancelled: () -> Boolean,
    ): BookSource {
        if (isCancelled()) throw java.io.InterruptedIOException("已取消")
        if (book.format == BookEntity.FORMAT_FOLDER) {
            if (chapters.isEmpty()) return remoteFolder(backend, book.docRef, book.title, isCancelled)
            return openChaptered(chapters, trustStoredPages) { ch ->
                remoteChapter(backend, ch, book, audit, isCancelled)
            }
        }
        return when (book.format) {
            // 压缩包按内容判：zip → tar → 落盘交给 libarchive（7z / RAR / CBR）。
            // 只试 zip 与 tar 的话，远端那本 7z 永远打不开
            BookEntity.FORMAT_ZIP -> remoteArchive(book, book.docRef, backend, audit, isCancelled)
            BookEntity.FORMAT_EPUB ->
                EpubBookSource(ZipCatalog.open(backend.randomAccess(book.docRef)), fastEpub)
            // PDF 要文件描述符，得先落到本地
            else -> openLocalCopy(book, refresh = audit, isCancelled = isCancelled) {
                backend.download(book.docRef, it, isCancelled)
            }
        }
    }

    /** 封面要从哪份书源的哪一页取 */
    class CoverPage(val source: BookSource, val index: Int)

    /**
     * 封面用哪一页。
     *
     * 默认取首页，这时只建第一章——远程三百章的书在书架上滚到一次就是三百次请求。
     * 但用户可以把封面设到任意一页，那是**全书页号**：若封面落在后面的章里，
     * 只开第一章就会把它钳回首章末页。章页数量过就按它折算到「第几章 + 章内页」，
     * 没量过就整本打开——宁可慢一次，也别取错页。
     */
    fun coverPage(
        book: BookEntity,
        source: SourceEntity,
        chapters: List<ChapterEntity>,
        isCancelled: () -> Boolean = { false },
    ): CoverPage {
        val page = book.coverPage.coerceAtLeast(0)
        fun openBook() = CoverPage(open(book, source, chapters, trustStoredPages = true, isCancelled = isCancelled), page)
        if (page == 0 || book.format != BookEntity.FORMAT_FOLDER || chapters.size <= 1) {
            return openBook()
        }
        val ordered = chapters.sortedBy { it.ordinal }
        val hit = com.nascomic.reader.library.cover.CoverPageMap.pick(
            ordered.map { it.pageTotal },
            page,
        ) ?: return openBook()

        return CoverPage(openChapter(book, source, ordered[hit.first], isCancelled), hit.second)
    }

    /**
     * 只数页数：改书型时换算全局页号要用。
     *
     * 打开的是当前内容（不强制重取），也不写库、不缓存页；[ref] 可以是整本书，
     * 也可以是某一章的引用。打不开返回 null，由调用方决定整组不动。
     */
    fun countPages(
        book: BookEntity,
        source: SourceEntity,
        chapters: List<ChapterEntity>,
        ref: String,
    ): Int? = pageLayout(book, source, chapters, ref)?.count

    /** 一章（或整本）的页数与页序签名 */
    data class PageLayout(val count: Int, val signature: String)

    /**
     * 数页数，同时记下**页序**。
     *
     * 只比页数不够：作者把 p1、p2 换成 p2、p3，页数没变，进度却指到了另一张图。
     * 核对完整引用与来源提供的文件版本；ZIP 另用中央目录中的每页 CRC。
     * 打不开返回 null，由调用方决定整组不动。
     */
    fun pageLayout(
        book: BookEntity,
        source: SourceEntity,
        chapters: List<ChapterEntity>,
        ref: String,
    ): PageLayout? = runCatching {
        val chapter = chapters.firstOrNull { it.chapterRef == ref }
        if (ref != book.docRef && chapter == null) return@runCatching null
        fun layout(open: () -> BookSource, version: (() -> String)?): PageLayout? {
            val before = version?.invoke()
            return open().use { opened ->
                if (opened.pageCount <= 0) return@use null
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                fun add(value: String) {
                    val bytes = value.toByteArray(Charsets.UTF_8)
                    digest.update(ByteBuffer.allocate(4).putInt(bytes.size).array())
                    digest.update(bytes)
                }
                add(ref)
                add(before.orEmpty())
                for (p in 0 until opened.pageCount) {
                    val (identity, revision) = when (opened) {
                        is FolderBookSource -> opened.pageIdentity(p)
                        is ZipBookSource -> opened.pageIdentity(p)
                        else -> opened.pageName(p) to ""
                    }
                    add(identity)
                    add(revision)
                }
                if (version?.invoke() != before) return@use null
                PageLayout(opened.pageCount, digest.digest().joinToString("") { "%02x".format(it) })
            }
        }
        val folder = chapter?.let { it.chapterKind == ChapterEntity.KIND_FOLDER }
            ?: (book.format == BookEntity.FORMAT_FOLDER)
        fun remote(backend: RemoteBackend): PageLayout? = backend.use {
            layout({
                if (chapter == null) openRemote(book, emptyList(), backend, false, true) { false }
                else remoteChapter(backend, chapter, book, audit = true)
            }, if (folder) null else ({ backend.fileVersion(ref) }))
        }
        when (source.kind) {
            SourceEntity.KIND_WEBDAV -> remote(WebDavBackend(WebDavClient(source.account, secrets.get(source.secretRef), source.endpoint)))
            SourceEntity.KIND_SMB -> remote(SmbBackend(SmbClient(SmbTarget.parse(source.endpoint ?: error("No endpoint")),
                source.account, secrets.get(source.secretRef))))
            else -> {
                val tree = source.treeUri ?: return@runCatching null
                val walker = SafWalker(context, Uri.parse(tree))
                layout({
                    if (chapter == null) openLocal(book, tree, emptyList(), false, true) { false }
                    else openLocalChapter(walker, chapter, audit = true)
                }, if (folder) null else ({ walker.versionOf(ref) }))
            }
        }
    }.getOrNull()

    /** 只打开某一章，其余不碰 */
    private fun openChapter(
        book: BookEntity, source: SourceEntity, ch: ChapterEntity, isCancelled: () -> Boolean,
    ): BookSource =
        when (source.kind) {
            SourceEntity.KIND_WEBDAV -> {
                val client = WebDavClient(source.account, secrets.get(source.secretRef), source.endpoint)
                openWith(WebDavBackend(client)) { remoteChapter(it, ch, book, audit = false, isCancelled = isCancelled) }
            }
            SourceEntity.KIND_SMB -> {
                val target = SmbTarget.parse(source.endpoint ?: error("这个来源没有地址"))
                val client = SmbClient(target, source.account, secrets.get(source.secretRef))
                openWith(SmbBackend(client)) { remoteChapter(it, ch, book, audit = false, isCancelled = isCancelled) }
            }
            else -> openLocalChapter(
                SafWalker(context, Uri.parse(source.treeUri ?: error("这个来源没有目录授权"))),
                ch,
                audit = false,
                isCancelled = isCancelled,
            )
        }

    /** 一章可以是目录、压缩包，也可以是一份 PDF */
    private fun remoteChapter(
        backend: RemoteBackend,
        ch: ChapterEntity,
        book: BookEntity,
        audit: Boolean,
        isCancelled: () -> Boolean = { false },
    ): BookSource = when (ch.chapterKind) {
        ChapterEntity.KIND_FOLDER -> remoteFolder(backend, ch.chapterRef, ch.title, isCancelled)
        ChapterEntity.KIND_PDF -> openPdfCopy(
            book.id,
            ch.chapterRef,
            refresh = audit,
            isCancelled = isCancelled,
        ) { backend.download(ch.chapterRef, it, isCancelled) }
        else -> remoteArchive(book, ch.chapterRef, backend, audit, isCancelled)
    }

    /**
     * 远程压缩包：先按 zip 试，再按 tar 头；都不成再整份下回本地交给 libarchive。
     *
     * 独立的一本 7z / RAR / CBR 与「章是一本 7z」走的是同一条路——
     * 以前前者只试 zip 与 tar，于是远端那种书根本打不开。
     */
    private fun remoteArchive(
        book: BookEntity,
        ref: String,
        backend: RemoteBackend,
        audit: Boolean,
        isCancelled: () -> Boolean,
    ): BookSource {
        if (isCancelled()) throw java.io.InterruptedIOException("已取消")
        runCatching { ZipBookSource(ZipCatalog.open(backend.randomAccess(ref)), rootOnly = rootOnly) }
            .getOrNull()?.let { return it }

        if (isCancelled()) throw java.io.InterruptedIOException("已取消")
        runCatching { TarBookSource(TarCatalog.open(backend.randomAccess(ref)), rootOnly = rootOnly) }
            .getOrNull()?.let { return it }

        // 副本名带上书的 id：两个来源里相对路径相同的章，不能共用同一份文件
        return openRemoteArchiveCopy(book.id, ref, refresh = audit, isCancelled = isCancelled) {
            backend.download(ref, it, isCancelled)
        }
    }

    internal fun openRemoteArchiveCopy(
        bookId: Long,
        ref: String,
        refresh: Boolean = false,
        isCancelled: () -> Boolean = { false },
        download: (File) -> Unit,
    ): BookSource {
        val dir = LocalCopies.remoteDir(context)
        val name = "a${bookId}_" + ref.hashCode().toUInt().toString(16)
        val file = File(dir, name)
        fun openCopy(): LibArchiveBookSource {
            val local = fetchOnce(dir, name, -1L, refresh, isCancelled, download)
            return LibArchiveBookSource(LibArchiveCatalog.open(local, pinCopy = true), rootOnly = rootOnly)
        }
        return synchronized(lockFor(file)) {
            try {
                openCopy()
            } catch (failure: Exception) {
                if (failure is java.util.concurrent.CancellationException) throw failure
                if (isCancelled()) throw java.io.InterruptedIOException("已取消")
                file.delete()
                openCopy()
            }
        }
    }

    /** 远程目录书：递归收集图片，按文件名自然序由 [FolderBookSource] 排好 */
    private fun remoteFolder(
        backend: RemoteBackend,
        dir: String,
        title: String,
        isCancelled: () -> Boolean = { false },
    ): BookSource {
        val entries = ArrayList<Pair<String, String>>()
        val versions = HashMap<String, String>()
        collectRemoteImages(backend, dir, "", entries, versions, 0, isCancelled)
        return FolderBookSource.from(entries, title, versions, object : PageOpener {
            override fun open(ref: String): InputStream = backend.openStream(ref)

            override fun open(ref: String, cancel: CancelSignal): InputStream =
                backend.openStream(ref, cancel)
        })
    }

    private fun collectRemoteImages(
        backend: RemoteBackend,
        dir: String,
        prefix: String,
        out: MutableList<Pair<String, String>>,
        versions: MutableMap<String, String>,
        depth: Int,
        isCancelled: () -> Boolean,
    ) {
        if (depth > 2) return
        if (isCancelled()) throw java.io.InterruptedIOException("已取消")
        for (item in backend.list(dir)) {
            if (isCancelled()) throw java.io.InterruptedIOException("已取消")
            val path = if (prefix.isEmpty()) item.name else "$prefix/${item.name}"
            when {
                item.isDir -> collectRemoteImages(backend, item.ref, path, out, versions, depth + 1, isCancelled)
                ImageNames.isImage(item.name) -> {
                    out += path to item.ref
                    versions[item.ref] = item.version
                }
            }
        }
    }

    /** 远程 PDF 章：下一份到本地再交给系统渲染 */
    private fun openPdfCopy(
        bookId: Long,
        ref: String,
        refresh: Boolean = false,
        isCancelled: () -> Boolean = { false },
        save: (File) -> Unit,
    ): BookSource {
        val local = fetchOnce(
            LocalCopies.remoteDir(context),
            "p${bookId}_" + ref.hashCode().toUInt().toString(16),
            expected = -1L,
            refresh = refresh,
            isCancelled = isCancelled,
            save = save,
        )
        return PdfBookSource(
            ParcelFileDescriptor.open(local, ParcelFileDescriptor.MODE_READ_ONLY),
            pdfQuality,
        )
    }

    /**
     * 必须落到本地文件的格式：PDF 走 `ParcelFileDescriptor`、libarchive 只认文件名。
     * 缓存名带书的 id 与大小，远端文件换了会重新下一份。
     * [refresh] 为 true 时跳过副本，重新取一份当前源文件（健康检查用）。
     */
    @androidx.annotation.VisibleForTesting
    internal fun openLocalCopy(
        book: BookEntity,
        refresh: Boolean = false,
        isCancelled: () -> Boolean = { false },
        save: (File) -> Unit,
    ): BookSource {
        val local = cachedCopy(book, refresh, isCancelled, save)
        return when (book.format) {
            BookEntity.FORMAT_PDF ->
                PdfBookSource(ParcelFileDescriptor.open(local, ParcelFileDescriptor.MODE_READ_ONLY), pdfQuality)
            else -> LibArchiveBookSource(LibArchiveCatalog.open(local), rootOnly = rootOnly)
        }
    }

    private fun cachedCopy(
        book: BookEntity,
        refresh: Boolean,
        isCancelled: () -> Boolean,
        save: (File) -> Unit,
    ): File = fetchOnce(
        LocalCopies.remoteDir(context),
        "b${book.id}_" + book.byteSize.takeIf { it > 0 },
        expected = book.byteSize,
        refresh = refresh,
        isCancelled = isCancelled,
        save = save,
    )

    /**
     * 取一份本地副本：有就复用，没有就下一份。
     *
     * 三道保险：
     * 一、长度对不上（知道应有大小的时候）当成没有——半份文件不能拿来当完整副本用；
     * 二、同一个键只让一个人下——书架和阅读页同时要同一本时，第二个等第一个，别各下一份；
     * 三、健康检查要求 [refresh]：先删旧副本再下，宁可多花一次下载，也不能拿旧文件充数。
     */
    private fun fetchOnce(
        dir: File,
        name: String,
        expected: Long,
        refresh: Boolean,
        isCancelled: () -> Boolean = { false },
        save: (File) -> Unit,
    ): File {
        if (isCancelled()) throw java.io.InterruptedIOException("已取消")
        val out = File(dir, name)
        if (!refresh && usable(out, expected)) return out
        synchronized(lockFor(out)) {
            if (isCancelled()) throw java.io.InterruptedIOException("已取消")
            if (!refresh && usable(out, expected)) return out
            if (out.exists()) runCatching { out.delete() }
            save(out)
            if (isCancelled()) {
                runCatching { out.delete() }
                throw java.io.InterruptedIOException("已取消")
            }
            return out
        }
    }

    private fun usable(file: File, expected: Long): Boolean {
        if (!file.isFile || file.length() <= 0L) return false
        return expected <= 0L || file.length() == expected
    }

    /** 每个副本一把锁；键是绝对路径，不会随书规模无限增长到离谱 */
    private fun lockFor(file: File): Any = fetchLocks[(file.absolutePath.hashCode() and Int.MAX_VALUE) % fetchLocks.size]

    // ---- 本地（SAF）----

    private fun openLocal(
        book: BookEntity,
        treeUri: String,
        chapters: List<ChapterEntity>,
        trustStoredPages: Boolean,
        audit: Boolean,
        isCancelled: () -> Boolean,
    ): BookSource {
        val walker = SafWalker(context, Uri.parse(treeUri))
        return when (book.format) {
            BookEntity.FORMAT_ZIP -> openArchive(walker, book.docRef, refresh = audit, isCancelled = isCancelled)
            BookEntity.FORMAT_PDF -> openPdf(walker, book.docRef)
            BookEntity.FORMAT_EPUB -> EpubBookSource(openCatalog(documentUri(walker, book.docRef)), fastEpub)
            BookEntity.FORMAT_FOLDER ->
                if (chapters.isEmpty()) {
                    openFolder(walker, book.docRef, book.title, strict = audit, isCancelled = isCancelled)
                } else {
                    openChaptered(walker, chapters, trustStoredPages, audit, isCancelled)
                }
            else -> throw UnsupportedOperationException("暂不支持这种格式：${book.format}")
        }
    }

    /**
     * 压缩包类书源。扩展名不可靠（cbz 里装 rar、tar 改名 .zip 都常见），
     * 所以按内容判断：zip 中央目录 → tar 头 → 交给 libarchive（7z / RAR）。
     */
    private fun openArchive(
        walker: SafWalker,
        docId: String,
        refresh: Boolean = false,
        isCancelled: () -> Boolean = { false },
    ): BookSource {
        if (isCancelled()) throw java.io.InterruptedIOException("已取消")
        val uri = documentUri(walker, docId)

        val zip = runCatching { ZipBookSource(openCatalog(uri), rootOnly = rootOnly) }.getOrNull()
        if (zip != null) return zip

        if (isCancelled()) throw java.io.InterruptedIOException("已取消")
        val pfd = openPfd(uri, docId)
        val tar = runCatching { TarBookSource(TarCatalog.open(ChannelRandomAccess(pfd)), rootOnly = rootOnly) }.getOrNull()
        if (tar != null) return tar
        runCatching { pfd.close() }

        // libarchive 只能按文件名重开，先把文件放到本地缓存
        val local = copyToCache(uri, docId, refresh, isCancelled)
        return LibArchiveBookSource(LibArchiveCatalog.open(local), rootOnly = rootOnly)
    }

    /**
     * 把 SAF 里的文件复制到 cacheDir。名字带上大小与修改时间，文件变了就换一份。
     * [refresh] 为 true 时是健康检查：即使名字没变也删掉重拷，保证读的是当前文件。
     */
    private fun copyToCache(
        uri: Uri,
        docId: String,
        refresh: Boolean,
        isCancelled: () -> Boolean = { false },
    ): File {
        if (isCancelled()) throw java.io.InterruptedIOException("已取消")
        val dir = LocalCopies.archivesDir(context)
        val stamp = runCatching {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use "0"
                val size = cursor.getColumnIndex(android.provider.OpenableColumns.SIZE)
                val mtime = cursor.getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                val s = if (size >= 0) cursor.getLong(size) else 0L
                val m = if (mtime >= 0) cursor.getLong(mtime) else 0L
                "${s}_$m"
            } ?: "0"
        }.getOrDefault("0")

        val name = docId.hashCode().toUInt().toString(16) + "_" + stamp
        val out = File(dir, name)
        if (refresh && out.exists()) runCatching { out.delete() }
        if (out.exists() && out.length() > 0) return out

        val pfd = openPfd(uri, docId)
        try {
            pfd.use { descriptor ->
                FileInputStream(descriptor.fileDescriptor).use { input ->
                    out.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            if (isCancelled()) throw java.io.InterruptedIOException("已取消")
                            val n = input.read(buffer)
                            if (n < 0) break
                            output.write(buffer, 0, n)
                        }
                    }
                }
            }
            if (isCancelled()) throw java.io.InterruptedIOException("已取消")
        } catch (e: Exception) {
            // 半份文件不能留在缓存里：下一次会把它当成完整副本直接用
            runCatching { out.delete() }
            throw e
        }
        return out
    }

    private fun documentUri(walker: SafWalker, docId: String): Uri =
        android.provider.DocumentsContract.buildDocumentUriUsingTree(
            Uri.parse(walker.treeUriString), docId
        )

    private fun openPfd(uri: Uri, docId: String): ParcelFileDescriptor =
        context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw java.io.FileNotFoundException("打不开文件：$docId")

    /** 打开为压缩包目录（epub 也是 zip） */
    private fun openCatalog(uri: Uri): ZipCatalog {
        val pfd = openPfd(uri, uri.toString())
        return try {
            ZipCatalog.open(ChannelRandomAccess(pfd))
        } catch (e: Exception) {
            runCatching { pfd.close() }
            throw e
        }
    }

    private fun openPdf(walker: SafWalker, docId: String): BookSource =
        PdfBookSource(openPfd(documentUri(walker, docId), docId), pdfQuality)

    private fun openFolder(
        walker: SafWalker,
        docId: String,
        title: String,
        strict: Boolean = false,
        isCancelled: () -> Boolean = { false },
    ): BookSource {
        val versions = HashMap<String, String>()
        val entries = listImages(walker, docId, prefix = "", strict = strict, isCancelled = isCancelled, versions = versions)
        return FolderBookSource.from(entries, title, versions) { ref ->
            walker.open(ref) ?: throw IllegalStateException("打不开图片：$ref")
        }
    }

    private fun openChaptered(
        walker: SafWalker,
        chapters: List<ChapterEntity>,
        trustStoredPages: Boolean,
        audit: Boolean,
        isCancelled: () -> Boolean,
    ): BookSource =
        openChaptered(chapters, trustStoredPages) { ch ->
            openLocalChapter(walker, ch, audit, isCancelled)
        }

    /** 本地的一章：目录、压缩包或 PDF */
    private fun openLocalChapter(
        walker: SafWalker,
        ch: ChapterEntity,
        audit: Boolean,
        isCancelled: () -> Boolean = { false },
    ): BookSource = when (ch.chapterKind) {
        ChapterEntity.KIND_ARCHIVE -> openArchive(walker, ch.chapterRef, refresh = audit, isCancelled = isCancelled)
        ChapterEntity.KIND_PDF -> openPdf(walker, ch.chapterRef)
        else -> openFolder(walker, ch.chapterRef, ch.title, strict = audit, isCancelled = isCancelled)
    }

    /**
     * 把若干章拼成一本书。
     *
     * 章的书源用到才建：库里有上次数出来的页数（[ChapterEntity.pageTotal]）就先信它，
     * 这样回来看第二遍不必把每一章都打开一次。第一次看没有页数，才会逐章打开数页。
     * [trustStoredPages] 为 false 时一律重数（健康检查用）。
     */
    private fun openChaptered(
        chapters: List<ChapterEntity>,
        trustStoredPages: Boolean,
        open: (ChapterEntity) -> BookSource,
    ): BookSource {
        val parts = chapters.sortedBy { it.ordinal }.map { ch ->
            MultiChapterSource.Part(
                title = ch.title,
                locator = ch.chapterRef.ifEmpty { ch.entryPrefix },
                declaredPages = if (trustStoredPages) {
                    ch.pageTotal.takeIf { it > 0 } ?: -1
                } else {
                    -1
                },
            ) { open(ch) }
        }
        return MultiChapterSource(parts)
    }

    /**
     * 递归收集目录下的图片，返回 (相对路径, docId)。
     * 只走两层：章目录 → 图片；再深的结构当作普通图片序列合并。
     */
    private fun listImages(
        walker: SafWalker,
        dirId: String,
        prefix: String,
        depth: Int = 0,
        strict: Boolean = false,
        isCancelled: () -> Boolean = { false },
        versions: MutableMap<String, String>,
    ): List<Pair<String, String>> {
        if (depth > 2) return emptyList()
        if (isCancelled()) throw java.io.InterruptedIOException("已取消")
        val out = ArrayList<Pair<String, String>>()
        // 阅读路径上读不到就当作这一层没有图：页少一页比整个书打不开好。
        // 健康检查（strict）相反——读不到必须报错，不能把「目录删了 / 没权限」说成「没有图片页」。
        val nodes = walker.list(dirId)
        if (nodes == null) {
            if (strict) throw java.io.IOException("目录读不到：$dirId")
            return emptyList()
        }
        for (node in nodes) {
            if (isCancelled()) throw java.io.InterruptedIOException("已取消")
            val path = if (prefix.isEmpty()) node.name else "$prefix/${node.name}"
            when {
                node.isDir -> out += listImages(walker, node.docId, path, depth + 1, strict, isCancelled, versions)
                ImageNames.isImage(node.name) -> {
                    out += path to node.docId
                    versions[node.docId] = "${node.size}:${node.lastModified}"
                }
            }
        }
        return out
    }
}

/**
 * 用文件描述符做随机读，压缩包按需取字节，不整包进内存。
 *
 * 必须一直攥着 [pfd]：[FileInputStream] 只借用描述符、不持有它，
 * PFD 一旦被回收，finalize 会把底层 fd 关掉，之后所有读取都是 Bad file descriptor。
 */
private class ChannelRandomAccess(private val pfd: ParcelFileDescriptor) : RandomAccessData {
    private val stream = FileInputStream(pfd.fileDescriptor)
    private val channel = stream.channel

    override val size: Long get() = channel.size()

    override fun read(offset: Long, dest: ByteArray, destOffset: Int, length: Int): Int {
        val buf = ByteBuffer.wrap(dest, destOffset, length)
        return channel.read(buf, offset)
    }

    override fun close() {
        runCatching { stream.close() }
        runCatching { pfd.close() }
    }
}
