package com.nascomic.reader.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import android.view.View
import android.widget.ImageView
import androidx.recyclerview.widget.RecyclerView
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.nascomic.reader.R
import com.nascomic.reader.library.cover.ThumbnailStore
import com.nascomic.reader.library.data.BookEntity
import com.nascomic.reader.library.data.ReaderDatabase
import com.nascomic.reader.library.data.SourceEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

@RunWith(AndroidJUnit4::class)
class LuckyCoverTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val thumbs = ThumbnailStore(context)
    private lateinit var db: ReaderDatabase
    // LuckyActivity uses the process singleton. Keep the fixture out of the device's library.
    private val singleton = ReaderDatabase::class.java.getDeclaredField("instance").apply { isAccessible = true }
    private var previous: Any? = null
    private val books = mutableListOf<BookEntity>()

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, ReaderDatabase::class.java).build()
        previous = singleton.get(null)
        singleton.set(null, db)
    }

    @After
    fun tearDown() {
        singleton.set(null, previous)
        db.close()
        books.forEach { thumbs.fileOf(it).delete() }
    }

    @Test
    fun drawsAndCachesMissingAndBrokenCoversWithoutScrolling() = runBlocking {
        DavFixture().use { dav ->
            val source = source(dav)
            val cold = book(source, "cold")
            val broken = book(source, "broken")
            val warm = book(source, "warm")
            assertFalse(thumbs.fileOf(cold).exists())
            thumbs.fileOf(broken).writeText("invalid image")
            thumbs.fileOf(warm).writeBytes(dav.jpeg)

            repeat(2) {
                ActivityScenario.launch(LuckyActivity::class.java).use { scenario ->
                    waitForCovers(scenario, setOf(cold, broken, warm))
                }
                for (book in listOf(cold, broken, warm)) {
                    checkNotNull(thumbs.load(book, 30, 40)).recycle()
                }
                assertEquals(1, dav.requests("/dav/cold/1.jpg"))
                assertEquals(1, dav.requests("/dav/broken/1.jpg"))
                assertEquals(0, dav.requests("/dav/warm/1.jpg"))
            }
        }
    }

    @Test
    fun redrawDisconnectsThePreviousBatchBeforeResponseHeaders() = runBlocking {
        DavFixture().use { dav ->
            val source = source(dav)
            val stalled = book(source, "stall")
            ActivityScenario.launch(LuckyActivity::class.java).use { scenario ->
                assertTrue("No cover request arrived", dav.waiting.await(5, TimeUnit.SECONDS))
                val next = (1..6).map { book(source, "next$it") }.toSet()
                scenario.onActivity { it.findViewById<View>(R.id.retry).performClick() }
                assertTrue("The old WebDAV request remained open", dav.disconnected.await(4, TimeUnit.SECONDS))
                assertFalse(thumbs.fileOf(stalled).exists())
                waitForCovers(scenario, next)
            }
        }
    }

    private fun waitForCovers(scenario: ActivityScenario<LuckyActivity>, expected: Set<BookEntity>) {
        val keys = expected.map(thumbs::key).toSet()
        val deadline = SystemClock.uptimeMillis() + 6_000
        var grid = ""
        do {
            var shown = emptySet<ThumbnailStore.Key>()
            scenario.onActivity { activity ->
                val list = activity.findViewById<RecyclerView>(R.id.list)
                shown = (0 until list.childCount).mapNotNull { index ->
                    val cover = list.getChildAt(index).findViewById<ImageView>(R.id.cover)
                    if (cover.drawable != null) cover.tag as? ThumbnailStore.Key else null
                }.toSet()
                grid = "layout=${list.layoutManager}, items=${list.adapter?.itemCount}, children=${list.childCount}, drawn=$shown"
                // A small screen may not fit all six cells. Every attached cell must have its cover.
                if (list.adapter?.itemCount != keys.size || shown.size != list.childCount) shown = emptySet()
            }
            if (shown.isNotEmpty() && keys.containsAll(shown) && expected.all { thumbs.fileOf(it).isFile }) return
            SystemClock.sleep(50)
        } while (SystemClock.uptimeMillis() < deadline)
        val files = expected.associate { it.title to thumbs.fileOf(it).length() }
        throw AssertionError("Lucky did not display the cached covers: $grid, disk sizes=$files")
    }

    private suspend fun source(dav: DavFixture): SourceEntity {
        val source = SourceEntity(kind = SourceEntity.KIND_WEBDAV, label = "WebDAV fixture", endpoint = dav.base, addedAt = 1)
        return source.copy(id = db.sourceDao().insert(source))
    }

    private suspend fun book(source: SourceEntity, name: String): BookEntity {
        val book = BookEntity(
            id = -800_000_000L - books.size, contentVersion = System.nanoTime(), sourceId = source.id,
            docRef = source.endpoint + name + "/", title = name, titleSort = name,
            format = BookEntity.FORMAT_FOLDER, addedAt = 1, modifiedAt = 1,
        )
        return book.also { db.bookDao().insert(it); books += it }
    }

    private class DavFixture : AutoCloseable {
        private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val base = "http://127.0.0.1:${server.localPort}/dav/"
        val waiting = CountDownLatch(1)
        val disconnected = CountDownLatch(1)
        private val requests = ConcurrentHashMap<String, Int>()
        val jpeg = ByteArrayOutputStream().use { bytes ->
            val bitmap = Bitmap.createBitmap(40, 60, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(Color.MAGENTA)
            bitmap.compress(Bitmap.CompressFormat.JPEG, 90, bytes)
            bitmap.recycle()
            bytes.toByteArray()
        }
        private val acceptor = thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { socket.use { runCatching { respond(it) } } }
            }
        }

        fun requests(path: String): Int = requests[path] ?: 0

        private fun respond(socket: Socket) {
            socket.soTimeout = 5_000
            val input = socket.getInputStream().bufferedReader()
            val (method, path) = input.readLine()?.split(' ') ?: return
            while (!input.readLine().isNullOrEmpty()) { }
            requests.merge(path, 1, Int::plus)
            if (path == "/dav/stall/") {
                waiting.countDown()
                while (input.read() != -1) { }
                disconnected.countDown()
                return
            }
            val listing = """
                <multistatus xmlns="DAV:"><response><href>${path}1.jpg</href><propstat>
                <prop><resourcetype/><getcontentlength>${jpeg.size}</getcontentlength></prop>
                <status>HTTP/1.1 200 OK</status></propstat></response></multistatus>
            """.trimIndent().toByteArray()
            val propfind = method == "PROPFIND"
            val body = if (propfind) listing else jpeg
            val status = if (propfind) "207 Multi-Status" else "200 OK"
            socket.getOutputStream().apply {
                write("HTTP/1.1 $status\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                write(body)
                flush()
            }
        }

        override fun close() {
            server.close()
            acceptor.join(1_000)
        }
    }
}
