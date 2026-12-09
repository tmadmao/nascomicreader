package com.nascomic.reader.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.doOnLayout
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import com.nascomic.reader.R
import com.nascomic.reader.databinding.ActivityLuckyBinding
import com.nascomic.reader.format.BookOpener
import com.nascomic.reader.library.cover.ThumbnailStore
import com.nascomic.reader.library.data.BookEntity
import com.nascomic.reader.library.data.ReaderDatabase
import com.nascomic.reader.settings.AppPrefs
import com.nascomic.reader.ui.detail.DetailActivity
import com.nascomic.reader.ui.shelf.CoverBitmaps
import com.nascomic.reader.ui.shelf.ShelfAdapter
import com.nascomic.reader.ui.shelf.ShelfGrid
import com.nascomic.reader.ui.widget.padBySystemBars
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 试试手气：从全部书里随机抽六本，独立成一页。
 *
 * 抽的是**全部书**——不看书架当前的来源筛选与搜索词，也不排除已读完的：
 * 这个入口的意思就是「随便翻翻」，条件越少越对。
 */
class LuckyActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLuckyBinding
    private val db by lazy { ReaderDatabase.get(this) }
    private val prefs by lazy { AppPrefs(this) }
    private val thumbs by lazy { ThumbnailStore(applicationContext) }
    private val covers by lazy { CoverBitmaps(thumbs) }
    private val opener by lazy { BookOpener(this) }
    private lateinit var adapter: ShelfAdapter

    /** 当前这一批。转屏后按 id 复原，不重新抽——重抽会把刚看中的那本换掉 */
    private var current: List<BookEntity> = emptyList()

    private var loadJob: Job? = null

    /** 补封面的任务：换一批或退出时取消，别让旧的一批继续占 NAS 连接 */
    private var coverJob: Job? = null
    private val coverGeneration = Mutex()

    /** 当前格子宽度，补封面时按这个尺寸解 */
    private var coverWidth = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityLuckyBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.padBySystemBars()

        adapter = ShelfAdapter(covers, onClick = { book -> openBook(book.id) }, loadCoversOnBind = false)
        binding.list.adapter = adapter
        binding.back.setOnClickListener { finish() }
        binding.retry.setOnClickListener { load(redraw = true) }

        applyGridMetrics()
        val saved = savedInstanceState?.getLongArray(KEY_PICKS)?.toList().orEmpty()
        load(saved)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLongArray(KEY_PICKS, current.map { it.id }.toLongArray())
    }

    override fun onResume() {
        super.onResume()
        // 从详情 / 阅读页回来，重新读书目和进度，保持原来的顺序。
        if (current.isNotEmpty()) load()
    }

    override fun onDestroy() {
        super.onDestroy()
        coverJob?.cancel()
        covers.close()
    }

    private fun applyGridMetrics() {
        val fixed = prefs.shelfColumns
        val grid = GridLayoutManager(this, if (fixed > 0) fixed else 3)
        binding.list.layoutManager = grid
        binding.list.doOnLayout { list ->
            val available = list.width - list.paddingLeft - list.paddingRight
            val columns = if (fixed > 0) fixed else ShelfGrid.columns(available, dp(ShelfGrid.MIN_CELL_DP))
            val width = (ShelfGrid.cellWidth(available, columns) - dp(12)).coerceAtLeast(1)
            grid.spanCount = columns
            coverWidth = width
            adapter.setCoverSize(width, width * 4 / 3)
            ensureCovers(current)
        }
    }

    private fun load(ids: List<Long> = current.map { it.id }, redraw: Boolean = false) {
        if (loadJob?.isActive == true) return
        if (redraw) coverJob?.cancel()
        binding.retry.isEnabled = false
        loadJob = lifecycleScope.launch {
            try {
                val dao = db.bookDao()
                val books = if (redraw || ids.isEmpty()) {
                    dao.randomBatch(ids, SLOT_COUNT)
                } else {
                    val byId = dao.byIds(ids).associateBy { it.id }
                    // 书目有变化时保留还在库里的这几本；全没了才重抽。
                    ids.mapNotNull(byId::get).ifEmpty { dao.randomBatch(emptyList(), SLOT_COUNT) }
                }
                val progress = db.progressDao().forBooks(books.map { it.id }).associateBy { it.bookId }
                val empty = books.isEmpty()
                current = books
                adapter.submit(books, progress)
                if (redraw) binding.list.scrollToPosition(0)
                binding.count.text = getString(R.string.shelf_section_count, books.size)
                binding.list.visibility = if (empty) View.INVISIBLE else View.VISIBLE
                binding.empty.visibility = if (empty) View.VISIBLE else View.GONE
                binding.retryRow.visibility = if (empty) View.GONE else View.VISIBLE
                ensureCovers(books)
            } finally {
                binding.retry.isEnabled = true
            }
        }
    }

    /**
     * 补封面。
     *
     * 书架上的封面是随滚动一格格生成的，这一页没有滚动，抽到的书要是还没生成过缩略图，
     * 就会一直停在灰底。先显示已有封面，剩下的串行补齐；换一批时取消上一批。
     */
    private fun ensureCovers(books: List<BookEntity>) {
        coverJob?.cancel()
        val width = coverWidth
        if (books.isEmpty() || width == 0) return
        coverJob = lifecycleScope.launch {
            val height = width * 4 / 3
            suspend fun readCover(book: BookEntity) = withContext(Dispatchers.IO) {
                thumbs.load(book, width, height)
            }

            val missing = ArrayList<BookEntity>()
            for (book in books) {
                val bitmap = readCover(book)
                if (bitmap == null) missing += book else adapter.showCover(book, bitmap)
            }
            if (missing.isEmpty()) return@launch

            val sources = db.sourceDao().all().associateBy { it.id }
            for (book in missing) {
                val src = sources[book.sourceId] ?: continue
                try {
                    val bitmap = coverGeneration.withLock {
                        readCover(book) ?: run {
                            val chapters = db.chapterDao().forBook(book.id)
                            if (thumbs.generate(book, src, chapters, opener) == null) null else readCover(book)
                        }
                    }
                    bitmap?.let { adapter.showCover(book, it) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.d("Lucky", "封面生成失败 ${book.id}", e)
                }
            }
        }
    }

    private fun openBook(bookId: Long) {
        startActivity(
            Intent(this, DetailActivity::class.java)
                .putExtra(DetailActivity.EXTRA_BOOK_ID, bookId)
        )
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private companion object {
        const val SLOT_COUNT = 6
        const val KEY_PICKS = "lucky_picks"
    }
}
