package com.nascomic.reader.library.data

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LuckyBatchTest {
    private lateinit var db: ReaderDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext,
            ReaderDatabase::class.java,
        ).build()
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun emptyAndSmallLibraryIncludeAllSourcesAndFinishedBooks() = runBlocking {
        assertTrue(db.bookDao().randomBatch(emptyList(), 6).isEmpty())
        seed(3, 2)
        db.progressDao().upsert(ProgressEntity(bookId = 5, finished = true, updatedAt = 1))

        val first = pick()
        assertEquals((1L..5L).toSet(), first.toSet())
        assertEquals(5, first.size)
        assertTrue(db.progressDao().forBooks(first).single().finished)
        assertEquals(first.toSet(), pick(first).toSet())
    }

    @Test
    fun exactlyTwelveBooksCanReplaceWholeBatch() = runBlocking {
        seed(6, 6)
        val first = pick()
        val next = pick(first)
        assertEquals(6, first.size)
        assertEquals(6, next.size)
        assertEquals((1L..12L).toSet(), (first + next).toSet())
    }

    @Test
    fun redrawWithEightBooksUsesBothUnseenBooks() = runBlocking {
        seed(4, 4)
        val first = pick()
        val next = pick(first)
        assertEquals(6, next.toSet().size)
        assertEquals((1L..8L).toSet(), (first + next).toSet())
    }

    private suspend fun pick(previous: List<Long> = emptyList()) =
        db.bookDao().randomBatch(previous, 6).map { it.id }

    private suspend fun seed(vararg sourceSizes: Int) {
        var id = 0L
        sourceSizes.forEachIndexed { index, count ->
            val source = db.sourceDao().insert(
                SourceEntity(
                    kind = SourceEntity.KIND_LOCAL,
                    label = "来源 $index",
                    treeUri = "content://test/$index",
                    addedAt = 1,
                ),
            )
            repeat(count) {
                id++
                db.bookDao().insert(
                    BookEntity(
                        id = id,
                        sourceId = source,
                        docRef = "书 $id",
                        title = "书 $id",
                        titleSort = "书 $id",
                        format = BookEntity.FORMAT_FOLDER,
                        addedAt = 1,
                        modifiedAt = 1,
                    ),
                )
            }
        }
    }
}
