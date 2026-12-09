package com.nascomic.reader.library.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface PageEditDao {
    @Query("SELECT * FROM page_edits WHERE book_id = :bookId ORDER BY page_index")
    suspend fun forBook(bookId: Long): List<PageEditEntity>

    @Upsert
    suspend fun put(edit: PageEditEntity)

    @Query("DELETE FROM page_edits WHERE book_id = :bookId AND page_index = :page")
    suspend fun remove(bookId: Long, page: Int)
}

@Dao
interface SourceDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(source: SourceEntity): Long

    @Upsert
    suspend fun upsert(source: SourceEntity)

    @Query("SELECT * FROM sources ORDER BY added_at ASC")
    fun observeAll(): Flow<List<SourceEntity>>

    @Query("SELECT * FROM sources ORDER BY added_at ASC")
    suspend fun all(): List<SourceEntity>

    @Query("SELECT * FROM sources WHERE id = :id")
    suspend fun get(id: Long): SourceEntity?

    @Query("SELECT * FROM sources WHERE kind = :kind AND tree_uri = :treeUri LIMIT 1")
    suspend fun findByTreeUri(kind: Int, treeUri: String): SourceEntity?

    @Query("UPDATE sources SET book_mode = :mode WHERE id = :id")
    suspend fun updateBookMode(id: Long, mode: Int)

    @Query("UPDATE sources SET scan_state = :state, error_code = :errorCode, last_scan_at = :at WHERE id = :id")
    suspend fun setScanState(id: Long, state: Int, errorCode: Int?, at: Long)

    @Query("UPDATE sources SET scan_state = :state, error_code = :errorCode, last_scan_at = :at " +
        "WHERE id = :id AND scan_state = :scanning AND last_scan_at = :startedAt")
    suspend fun finishScanIfCurrent(
        id: Long, scanning: Int, startedAt: Long, state: Int, errorCode: Int?, at: Long?,
    )

    /**
     * 把「停在扫描中」的来源改成失败。
     *
     * 扫描开始时先标「扫描中」，这一步在入库事务之前单独提交；进程中途被杀时事务回滚了、
     * 这个状态却留着，界面就会永远显示「扫描中」，用户既看不到进度也重试不了。
     */
    @Query("UPDATE sources SET scan_state = :failed, error_code = :code WHERE scan_state = :scanning")
    suspend fun failStuckScans(scanning: Int, failed: Int, code: Int)

    @Query("DELETE FROM sources WHERE id = :id")
    suspend fun delete(id: Long)
}

/** 作者与他的书数：作家列表用 */
data class AuthorCount(val name: String, val total: Int)

@Dao
interface BookDao {

    /** 还没解析出作者的书：老库回填时用；写完 author 就不再被选中 */
    @Query("SELECT * FROM books WHERE author IS NULL")
    suspend fun withoutAuthor(): List<BookEntity>

    /** 每位作者有多少本；空作者不算在内 */
    @Query(
        "SELECT author AS name, COUNT(*) AS total FROM books " +
            "WHERE author IS NOT NULL AND author <> '' GROUP BY author"
    )
    suspend fun authorCounts(): List<AuthorCount>

    @Query("SELECT COUNT(*) FROM books WHERE author IS NULL OR author = ''")
    suspend fun booksWithoutAuthor(): Int

    @Query("SELECT * FROM books WHERE author = :author ORDER BY title_sort ASC")
    suspend fun byAuthor(author: String): List<BookEntity>

    /** 没有作者的书（图集常见），作家列表的「未知作者」用 */
    @Query("SELECT * FROM books WHERE author IS NULL OR author = '' ORDER BY title_sort ASC")
    suspend fun booksWithNoAuthor(): List<BookEntity>

    @Query("UPDATE books SET author = :author WHERE id = :id")
    suspend fun setAuthor(id: Long, author: String?)

    /** 整批改名：同一作者下所有书一起换，别让同一个人分成两条 */
    @Query("UPDATE books SET author = :fresh WHERE author = :old")
    suspend fun renameAuthor(old: String, fresh: String)

    /** 这位作者的书涉及哪些系列 */
    @Query(
        "SELECT * FROM series WHERE id IN (" +
            "SELECT sb.series_id FROM series_books sb JOIN books b ON b.id = sb.book_id " +
            "WHERE b.author = :author) ORDER BY name_sort ASC"
    )
    suspend fun seriesOfAuthor(author: String): List<SeriesEntity>

    @Query("UPDATE books SET author = :author, volume = :volume WHERE id = :id")
    suspend fun setAuthorAndVolume(id: Long, author: String?, volume: String?)

    /**
     * 只在「库里的值仍是读元数据那一刻的样子」时写入。
     *
     * 远端读一份元数据要几秒，这期间用户可能已经手动改过作者或卷号；无条件写回会把他的改动盖掉。
     * 影响 0 行就说明这一栏期间被动过，放弃这次写入。
     */
    @Query("UPDATE books SET author = :author WHERE id = :id AND author IS :expected")
    suspend fun setAuthorIfUnchanged(id: Long, author: String?, expected: String?)

    @Query("UPDATE books SET volume = :volume WHERE id = :id AND volume IS :expected")
    suspend fun setVolumeIfUnchanged(id: Long, volume: String?, expected: String?)

    /** 包内元数据试过了（读到了、包里没有、解析失败都算），下次进详情不必再开一次书 */
    @Query("UPDATE books SET meta_version = 1 WHERE id = :id")
    suspend fun markMetaRead(id: Long)


    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(book: BookEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(books: List<BookEntity>): List<Long>

    @Upsert
    suspend fun upsert(book: BookEntity)

    @Upsert
    suspend fun upsertAll(books: List<BookEntity>)

    @Query("SELECT * FROM books WHERE id = :id")
    suspend fun get(id: Long): BookEntity?

    @Query("SELECT * FROM books WHERE id IN (:ids)")
    suspend fun byIds(ids: List<Long>): List<BookEntity>

    /** 优先抽上一批没有的书；不满时再从上一批随机补足。 */
    @Query("""
        SELECT * FROM books
        ORDER BY CASE WHEN id IN (:previousIds) THEN 1 ELSE 0 END, random()
        LIMIT :limit
    """)
    suspend fun randomBatch(previousIds: List<Long>, limit: Int): List<BookEntity>

    @Query("SELECT * FROM books WHERE source_id = :sourceId AND doc_ref = :docRef LIMIT 1")
    suspend fun findByRef(sourceId: Long, docRef: String): BookEntity?

    @Query("UPDATE books SET doc_ref = :ref WHERE id = :id")
    suspend fun updateRef(id: Long, ref: String)

    /** 书架默认顺序：最近添加 */
    @Query("SELECT * FROM books ORDER BY added_at DESC, id DESC")
    fun observeRecentAdded(): Flow<List<BookEntity>>

    @Query("SELECT * FROM books ORDER BY title_sort ASC")
    fun observeByTitleAsc(): Flow<List<BookEntity>>

    @Query("SELECT * FROM books ORDER BY title_sort DESC")
    fun observeByTitleDesc(): Flow<List<BookEntity>>

    @Query("SELECT * FROM books WHERE source_id = :sourceId ORDER BY title_sort ASC")
    fun observeBySource(sourceId: Long): Flow<List<BookEntity>>

    /** 最近阅读：有进度记录的书，按进度更新时间倒序 */
    @Query(
        """
        SELECT b.* FROM books b
        INNER JOIN progress p ON p.book_id = b.id
        ORDER BY p.updated_at DESC
        """
    )
    fun observeRecentlyRead(): Flow<List<BookEntity>>

    @Query("SELECT * FROM books ORDER BY title_sort ASC")
    suspend fun allSorted(): List<BookEntity>

    @Query("SELECT * FROM books ORDER BY added_at DESC, id DESC")
    suspend fun allRecentAdded(): List<BookEntity>

    @Query(
        """
        SELECT b.* FROM books b
        INNER JOIN progress p ON p.book_id = b.id
        ORDER BY p.updated_at DESC
        """
    )
    suspend fun recentlyReadNow(): List<BookEntity>

    @Query("SELECT * FROM books WHERE source_id = :sourceId ORDER BY title_sort ASC")
    suspend fun bySourceNow(sourceId: Long): List<BookEntity>

    /**
     * 重命名：只写用户别名与排序键，`title` 保持来源上的名字。
     * 写 title 的话，下一次扫描比对不出差异会当成来源变了，又把文件名盖回来。
     */
    @Query("UPDATE books SET alias = :alias, title_sort = :titleSort WHERE id = :id")
    suspend fun rename(id: Long, alias: String?, titleSort: String)

    /** 换封面：只改这一本的取图页号，下次生成缩略图就按它取 */
    @Query("UPDATE books SET cover_page = :page WHERE id = :id")
    suspend fun updateCoverPage(id: Long, page: Int)

    @Query("UPDATE books SET cover_page = :page WHERE id = :id AND cover_page = :previous AND content_version = :version")
    suspend fun updateCoverIfUnchanged(id: Long, previous: Int, version: Long, page: Int): Int

    @Query("SELECT COUNT(*) FROM books")
    suspend fun count(): Int

    @Query("SELECT id FROM books")
    suspend fun ids(): List<Long>

    @Query("SELECT id FROM books WHERE source_id = :sourceId")
    suspend fun idsBySource(sourceId: Long): List<Long>

    @Query("SELECT COUNT(*) FROM books WHERE source_id = :sourceId")
    suspend fun countBySource(sourceId: Long): Int

    /** 每个来源下有几本：书源管理一屏要列出所有来源，别一条一条去数 */
    @Query("SELECT source_id AS sourceId, COUNT(*) AS total FROM books GROUP BY source_id")
    suspend fun countsBySource(): List<SourceCount>

    @Query("UPDATE books SET scan_state = :state, error_code = :errorCode WHERE id = :id")
    suspend fun setScanState(id: Long, state: Int, errorCode: Int?)

    @Query("UPDATE books SET page_total = :pages, chapter_total = :chapters WHERE id = :id")
    suspend fun setTotals(id: Long, pages: Int, chapters: Int)

    /**
     * 目录书重扫成功后，内容版本 +1。
     *
     * 目录书的字节数是 0，换图但页数不变时缓存键不会变，旧页会被继续命中。
     * 版本 +1 让页缓存键整个换掉，下次打开重新解码，代价是一次性重解。
     */
    @Query("UPDATE books SET content_version = content_version + 1 WHERE id = :id")
    suspend fun bumpContentVersion(id: Long)

    @Query("UPDATE books SET cover_page = :page WHERE id = :id")
    suspend fun setCoverPage(id: Long, page: Int)

    @Query("DELETE FROM books WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("DELETE FROM books WHERE source_id = :sourceId")
    suspend fun deleteBySource(sourceId: Long)

    /** 按 id 批量删（来源里消失的书）。列表长度要自己分段，别撞 SQLite 的变量上限 */
    @Query("DELETE FROM books WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<Long>)
}

@Dao
interface ChapterDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(chapters: List<ChapterEntity>): List<Long>

    @Query("SELECT * FROM chapters WHERE book_id = :bookId ORDER BY ordinal ASC")
    suspend fun forBook(bookId: Long): List<ChapterEntity>

    @Query("UPDATE chapters SET chapter_ref = :ref WHERE id = :id")
    suspend fun updateRef(id: Long, ref: String)

    @Query("SELECT * FROM chapters WHERE book_id = :bookId ORDER BY ordinal ASC")
    fun observeForBook(bookId: Long): Flow<List<ChapterEntity>>

    @Query("DELETE FROM chapters WHERE book_id = :bookId")
    suspend fun deleteForBook(bookId: Long)

    /** 建章是一次覆盖写：先清后插，避免残留 */
    @Transaction
    suspend fun replaceFor(bookId: Long, chapters: List<ChapterEntity>) {
        deleteForBook(bookId)
        insertAll(chapters)
    }
}

@Dao
interface ProgressDao {

    @Upsert
    suspend fun upsert(progress: ProgressEntity)

    @Query("SELECT * FROM progress WHERE book_id = :bookId")
    suspend fun forBook(bookId: Long): ProgressEntity?

    @Query("SELECT * FROM progress")
    suspend fun all(): List<ProgressEntity>

    @Query("SELECT * FROM progress WHERE book_id IN (:bookIds)")
    suspend fun forBooks(bookIds: List<Long>): List<ProgressEntity>

    @Query("SELECT * FROM progress WHERE book_id = :bookId")
    fun observeForBook(bookId: Long): Flow<ProgressEntity?>

    @Query("DELETE FROM progress WHERE book_id = :bookId")
    suspend fun delete(bookId: Long)
}

@Dao
interface BookmarkDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(bookmark: BookmarkEntity): Long

    @Query(
        "SELECT * FROM bookmarks WHERE book_id = :bookId ORDER BY chapter_ordinal ASC, page_in_chapter ASC"
    )
    fun observeForBook(bookId: Long): Flow<List<BookmarkEntity>>

    @Query(
        "SELECT * FROM bookmarks WHERE book_id = :bookId ORDER BY chapter_ordinal ASC, page_in_chapter ASC"
    )
    suspend fun forBookNow(bookId: Long): List<BookmarkEntity>

    @Query(
        """
        SELECT * FROM bookmarks
        WHERE book_id = :bookId AND chapter_ordinal = :chapter AND page_in_chapter = :page
        LIMIT 1
        """
    )
    suspend fun find(bookId: Long, chapter: Int, page: Int): BookmarkEntity?

    @Query("DELETE FROM bookmarks WHERE book_id = :bookId AND chapter_ordinal = :chapter AND page_in_chapter = :page")
    suspend fun deleteAt(bookId: Long, chapter: Int, page: Int)

    /** 重扫后章序变了时，把书签挪到新的章号上（页内页不变，章的内容没动） */
    @Query("UPDATE bookmarks SET chapter_ordinal = :chapter WHERE id = :id")
    suspend fun moveToChapter(id: Long, chapter: Int)

    @Query("DELETE FROM bookmarks WHERE id = :id")
    suspend fun delete(id: Long)

    /** 改书型重建时先清空这本书的书签，再按新落点一次写回 */
    @Query("DELETE FROM bookmarks WHERE book_id = :bookId")
    suspend fun deleteForBook(bookId: Long)
}

/** 分组计数的投影：来源 id 与该来源下的书数 */
data class SourceCount(val sourceId: Long, val total: Int)

@Dao
interface SeriesDao {

    @Insert
    suspend fun insert(series: SeriesEntity): Long

    @Query("SELECT * FROM series ORDER BY name_sort ASC")
    fun observeAll(): Flow<List<SeriesEntity>>

    @Query("SELECT * FROM series ORDER BY name_sort ASC")
    suspend fun all(): List<SeriesEntity>

    @Query("SELECT * FROM series WHERE id = :id")
    suspend fun get(id: Long): SeriesEntity?

    @Query("UPDATE series SET name = :name, name_sort = :nameSort WHERE id = :id")
    suspend fun rename(id: Long, name: String, nameSort: String)

    /** 删系列只删这一行；关联表靠外键级联跟着走，书本身不动 */
    @Query("DELETE FROM series WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("SELECT * FROM series_books WHERE series_id = :seriesId ORDER BY ordinal ASC")
    suspend fun members(seriesId: Long): List<SeriesBookEntity>

    @Query("SELECT * FROM series_books WHERE book_id = :bookId LIMIT 1")
    suspend fun membershipOf(bookId: Long): SeriesBookEntity?

    /** 一本只归一个系列：book_id 上有唯一索引，换系列时覆盖原来那行 */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putMember(member: SeriesBookEntity): Long

    @Query("DELETE FROM series_books WHERE book_id = :bookId")
    suspend fun removeMember(bookId: Long)

    @Query("UPDATE series_books SET ordinal = :ordinal WHERE id = :id")
    suspend fun moveMember(id: Long, ordinal: Int)

    @Query("SELECT MAX(ordinal) FROM series_books WHERE series_id = :seriesId")
    suspend fun lastOrdinal(seriesId: Long): Int?

    /** 追加到组尾。组内序只往后长，重排由界面显式调 moveMember */
    @Transaction
    suspend fun append(seriesId: Long, bookId: Long, at: Long) {
        val next = (lastOrdinal(seriesId) ?: -1) + 1
        putMember(SeriesBookEntity(seriesId = seriesId, bookId = bookId, ordinal = next, addedAt = at))
    }

    @Query("SELECT EXISTS(SELECT 1 FROM series_books WHERE series_id = :seriesId AND ordinal = :ordinal)")
    suspend fun hasOrdinal(seriesId: Long, ordinal: Int): Boolean

    @Query("UPDATE series_books SET ordinal = ordinal + 1 WHERE series_id = :seriesId AND ordinal >= :from")
    suspend fun shiftFrom(seriesId: Long, from: Int)

    /**
     * 插到指定位置：原来的书挪岗位让开。
     *
     * 改书型会把一本书拆成几本 / 并成一本，[ordinal] 取的是原成员的位置——
     * 一律追加到队尾会让系列里的顺序凭空变一次。
     */
    @Transaction
    suspend fun insertAt(seriesId: Long, bookId: Long, ordinal: Int?, at: Long) {
        if (ordinal == null) {
            append(seriesId, bookId, at)
            return
        }
        if (hasOrdinal(seriesId, ordinal)) shiftFrom(seriesId, ordinal)
        putMember(SeriesBookEntity(seriesId = seriesId, bookId = bookId, ordinal = ordinal, addedAt = at))
    }
}

/**
 * 单本书型覆盖。按节点查、按节点清，不跟书行走。
 *
 * 扫描时一次性把某个来源的覆盖读成 map，避免每个节点查一次库；
 * 清理由扫描结束时的 [prune] 统一做，部分目录没读到时调用方跳过。
 */
@Dao
interface BookModeOverrideDao {

    @Query("SELECT * FROM book_mode_overrides WHERE source_id = :sourceId")
    suspend fun forSource(sourceId: Long): List<BookModeOverrideEntity>

    @Query("SELECT * FROM book_mode_overrides WHERE source_id = :sourceId AND doc_ref = :docRef LIMIT 1")
    suspend fun get(sourceId: Long, docRef: String): BookModeOverrideEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(override: BookModeOverrideEntity): Long

    @Query("DELETE FROM book_mode_overrides WHERE source_id = :sourceId AND doc_ref = :docRef")
    suspend fun remove(sourceId: Long, docRef: String)

    /** 清掉这次扫描没再见到的节点；按段删，避免单条 SQL 绑定参数超限 */
    @Query("DELETE FROM book_mode_overrides WHERE source_id = :sourceId AND doc_ref IN (:refs)")
    suspend fun deleteRefs(sourceId: Long, refs: List<String>)

    @Query("SELECT doc_ref FROM book_mode_overrides WHERE source_id = :sourceId")
    suspend fun refsOf(sourceId: Long): List<String>
}

/** 作者别名。扫描写作者前查一次全表（作者量级是几百，不是书量级） */
@Dao
interface AuthorAliasDao {

    @Query("SELECT * FROM author_alias")
    suspend fun all(): List<AuthorAliasEntity>

    @Query("SELECT to_name FROM author_alias WHERE from_name = :from LIMIT 1")
    suspend fun targetOf(from: String): String?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(alias: AuthorAliasEntity)

    @Query("DELETE FROM author_alias WHERE from_name = :from")
    suspend fun remove(from: String)

    /** 合并 B→C 时，把所有指向 B 的旧名一起改成 C，别留两层 */
    @Query("UPDATE author_alias SET to_name = :to WHERE to_name = :from")
    suspend fun repoint(from: String, to: String)

    @Query("SELECT * FROM author_alias WHERE to_name = :to")
    suspend fun sourcesOf(to: String): List<AuthorAliasEntity>
}
