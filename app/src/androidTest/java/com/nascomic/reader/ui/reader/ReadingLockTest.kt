package com.nascomic.reader.ui.reader

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.nascomic.reader.R
import com.nascomic.reader.library.data.ReaderDatabase
import com.nascomic.reader.library.data.SourceEntity
import com.nascomic.reader.library.scan.LibraryScanner
import com.nascomic.reader.settings.ReaderPrefs
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread

@RunWith(AndroidJUnit4::class)
class ReadingLockTest {
    @Test
    fun lockHidesMenuEntryAndResetsPerReading() = runBlocking {
        withReadingSession { open ->
            open().use { session ->
                waitFor(session, "首页") { label(it) == page(1) }
                val defaultLeft = { a: ReadingActivity ->
                    a.resources.displayMetrics.density * 12f
                }

                // 菜单展开才出现锁图标
                assertFalse(read(session) { lock(it).isShown })
                tapCenter(session)
                waitFor(session, "菜单展开并出现锁图标") { topBar(it).isShown && lock(it).isShown }
                assertEquals(1f, read(session) { lock(it).alpha }, 0.001f)

                // 菜单展开时点菜单外只收起菜单，不翻页
                tapAt(session, 0.9f, 0.5f)
                waitFor(session, "点菜单外收起菜单") { !topBar(it).isShown }
                SystemClock.sleep(350)
                assertEquals(page(1), read(session) { label(it) })

                // 点锁图标上锁：菜单收起、图标常驻半透明
                tapCenter(session)
                waitFor(session, "菜单再次展开") { topBar(it).isShown && lock(it).isShown }
                tapLock(session)
                waitFor(session, "上锁") { !topBar(it).isShown && lock(it).isShown && lock(it).alpha < 0.7f }
                assertEquals(0.62f, read(session) { lock(it).alpha }, 0.001f)

                // 上锁后中央按 0.5 分区归右侧翻页，不呼出菜单
                tapCenter(session)
                waitFor(session, "上锁点中央翻页") { label(it) == page(2) }
                assertFalse(read(session) { topBar(it).isShown })
                assertTrue(read(session) { lock(it).isShown })

                // 左半屏回上一页
                tapAt(session, 0.25f, 0.5f)
                waitFor(session, "上锁点左半屏回上一页") { label(it) == page(1) }

                // 按住拖动换位置：不触发点击、不翻页
                val before = read(session) { a ->
                    val lp = lock(a).layoutParams as android.widget.FrameLayout.LayoutParams
                    lp.leftMargin to lp.topMargin
                }
                dragLock(session, 160f, 120f)
                val after = read(session) { a ->
                    val lp = lock(a).layoutParams as android.widget.FrameLayout.LayoutParams
                    lp.leftMargin to lp.topMargin
                }
                assertTrue("拖动后位置应改变：$before -> $after", after.first > before.first + 50)
                assertTrue("拖动后仍为上锁态", read(session) {
                    lock(it).isShown && lock(it).alpha < 0.7f
                })
                SystemClock.sleep(350)
                assertEquals(page(1), read(session) { label(it) })

                // 点已上锁的图标 = 解锁，图标随工具栏收起而隐藏
                tapLock(session)
                waitFor(session, "解锁后图标隐藏") { !lock(it).isShown && !topBar(it).isShown }
                assertEquals(page(1), read(session) { label(it) })

                // 解锁后点中央恢复菜单；本次阅读内位置保留
                tapCenter(session)
                waitFor(session, "解锁后菜单恢复") { topBar(it).isShown && lock(it).isShown }
                assertEquals(1f, read(session) { lock(it).alpha }, 0.001f)
                val reopened = read(session) { a ->
                    (lock(a).layoutParams as android.widget.FrameLayout.LayoutParams).leftMargin
                }
                assertTrue("本次阅读内保留拖动位置", reopened > before.first + 50)
                assertTrue("默认位置在左侧", before.first <= read(session) { defaultLeft(it) } + 2)

                // 退出阅读再进入：状态与位置重置
                session.close()
                open().use { again ->
                    waitFor(again, "重新进入首页") { label(it) == page(1) }
                    tapCenter(again)
                    waitFor(again, "重进后菜单可正常展开") {
                        topBar(it).isShown && lock(it).isShown
                    }
                    val p = read(again) { a ->
                        lock(a).layoutParams as android.widget.FrameLayout.LayoutParams
                    }
                    assertTrue("重进后回到左侧默认位置",
                        p.leftMargin <= read(again) { defaultLeft(it) } + 2)
                    assertEquals(1f, read(again) { lock(it).alpha }, 0.001f)

                    // 上锁后一直翻到书尾：书尾空态不显示锁图标
                    tapLock(again)
                    waitFor(again, "再次上锁") { !topBar(it).isShown && lock(it).isShown }
                    val endAt = SystemClock.uptimeMillis() + 8000
                    do {
                        var done = false
                        again.onActivity {
                            done = it.findViewById<View>(R.id.end_page).isShown
                            if (!done && !it.findViewById<View>(R.id.loading).isShown) {
                                // 逐次点中央偏右翻页
                                tapRaw(it, 0.5f + 0.3f, 0.5f)
                            }
                        }
                        if (done) break
                        SystemClock.sleep(120)
                    } while (SystemClock.uptimeMillis() < endAt)
                    assertTrue("应到书尾", read(again) {
                        it.findViewById<View>(R.id.end_page).isShown
                    })
                    assertFalse("书尾空态不显示锁图标", read(again) { lock(it).isShown })
                }
            }
        }
    }

    @Test
    fun menuOutsideDoubleTapClosesWithoutZoom() = runBlocking {
        withBook(doubleZoom = true) { session ->
            waitFor(session, "首页") { label(it) == page(1) }
            tapCenter(session)
            waitFor(session, "菜单展开") { topBar(it).isShown }

            doubleTapAt(session, 0.9f, 0.5f)
            waitFor(session, "双击菜单外只收菜单") { !topBar(it).isShown }
            SystemClock.sleep(350)
            assertEquals(page(1), read(session) { label(it) })
            assertFalse(read(session) {
                it.findViewById<ReaderView>(R.id.page).isZoomed
            })
        }
    }

    @Test
    fun lockIconReturnsAfterErrorClears() = runBlocking {
        withBook { session ->
            waitFor(session, "首页") { label(it) == page(1) }
            tapCenter(session)
            waitFor(session, "菜单展开") { topBar(it).isShown && lock(it).isShown }
            tapLock(session)
            waitFor(session, "上锁") { !topBar(it).isShown && lock(it).isShown }

            session.onActivity { activity ->
                val showError = ReadingActivity::class.java.getDeclaredMethod(
                    "showError", String::class.java
                )
                showError.isAccessible = true
                showError.invoke(activity, "lock audit failure")
            }
            waitFor(session, "错误页收起锁图标") {
                it.findViewById<View>(R.id.error).isShown && !lock(it).isShown
            }

            tapAt(session, 0.75f, 0.5f)
            waitFor(session, "下一页恢复") {
                !it.findViewById<View>(R.id.error).isShown && label(it) == page(2)
            }
            assertTrue("错误页消失后锁图标应恢复", read(session) { lock(it).isShown })
        }
    }

    @Test
    fun recreatedLockedReadingDoesNotShowZoneHint() = runBlocking {
        withBook(zoneHint = true) { session ->
            waitFor(session, "首页") { label(it) == page(1) }
            tapCenter(session)
            waitFor(session, "菜单展开") { topBar(it).isShown && lock(it).isShown }
            tapLock(session)
            waitFor(session, "上锁") { !topBar(it).isShown && lock(it).isShown }

            session.recreate()
            waitFor(session, "重建后仍上锁") {
                label(it) == page(1) && lock(it).isShown && lock(it).alpha < 0.7f
            }
            var hintSeen = false
            val deadline = SystemClock.uptimeMillis() + 1200
            do {
                if (read(session) { it.findViewById<View>(R.id.zone_hint).isShown }) {
                    hintSeen = true
                }
                SystemClock.sleep(40)
            } while (SystemClock.uptimeMillis() < deadline)
            assertFalse("上锁重建后不应再闪未锁的分区提示", hintSeen)
        }
    }

    @Test
    fun closingTapCannotTurnPageAfterLock() = runBlocking {
        withBook(doubleZoom = true) { session ->
            waitFor(session, "首页") { label(it) == page(1) }
            tapCenter(session)
            waitFor(session, "菜单展开") { topBar(it).isShown && lock(it).width > 0 }
            tapAt(session, 0.9f, 0.5f)
            SystemClock.sleep(95)
            tapLock(session)
            SystemClock.sleep(650)
            assertTrue("上锁", read(session) { lock(it).isShown && !topBar(it).isShown })
            assertEquals(page(1), read(session) { label(it) })
            tapAt(session, 0.9f, 0.5f)
            waitFor(session, "上锁后的新点击正常翻页") { label(it) == page(2) }
        }
    }

    @Test
    fun lockingDismissesRunningHint() = runBlocking {
        withBook(zoneHint = true) { session ->
            waitFor(session, "分区提示") { it.findViewById<View>(R.id.zone_hint).isShown }
            tapCenter(session)
            waitFor(session, "菜单展开") { topBar(it).isShown && lock(it).width > 0 }
            tapLock(session)
            waitFor(session, "上锁") { !topBar(it).isShown && lock(it).isShown }
            SystemClock.sleep(300)
            assertFalse("上锁后仍显示普通分区提示", read(session) { it.findViewById<View>(R.id.zone_hint).isShown })
        }
    }

    @Test
    fun paddedAreaAcceptsLockTap() = runBlocking {
        withBook { session ->
            waitFor(session, "首页") { label(it) == page(1) }
            tapCenter(session)
            waitFor(session, "菜单展开") { topBar(it).isShown && lock(it).width > 0 }
            session.onActivity {
                val root = it.findViewById<View>(R.id.reader_root)
                val icon = lock(it)
                val fx = (icon.right + 3 * icon.resources.displayMetrics.density) / root.width
                tapRaw(it, fx, (icon.top + icon.height / 2f) / root.height)
            }
            waitFor(session, "外扩区点击上锁") { lock(it).isShown && lock(it).alpha < 0.7f && !topBar(it).isShown }
            assertEquals(page(1), read(session) { label(it) })
        }
    }

    private suspend fun withBook(
        doubleZoom: Boolean = false,
        zoneHint: Boolean = false,
        block: (ActivityScenario<ReadingActivity>) -> Unit,
    ) = withReadingSession(doubleZoom, zoneHint) { open -> open().use(block) }

    private suspend fun withReadingSession(
        doubleZoom: Boolean = false,
        zoneHint: Boolean = false,
        block: (() -> ActivityScenario<ReadingActivity>) -> Unit,
    ) {
        assumeTrue(Build.VERSION.SDK_INT >= 29)
        val device = InstrumentationRegistry.getInstrumentation()
        val context = device.targetContext
        check(context.packageName.endsWith(".debug"))
        if (Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true)) {
            val command = "am start -W -n ${context.packageName}/com.nascomic.reader.ui.MainActivity"
            val result = ParcelFileDescriptor.AutoCloseInputStream(device.uiAutomation.executeShellCommand(command))
                .bufferedReader().use { it.readText() }
            assertTrue(result, result.contains("Status: ok"))
        }
        val archive = sampleArchive()
        val db = ReaderDatabase.get(context)
        for (source in db.sourceDao().all()) {
            val endpoint = source.endpoint ?: continue
            if (source.label != FIXTURE || source.addedAt != 1L || !endpoint.startsWith("http://127.0.0.1:")) continue
            val leftover = db.bookDao().bySourceNow(source.id).singleOrNull() ?: continue
            if (leftover.title != FIXTURE) continue
            db.sourceDao().delete(source.id)
            ReaderPrefs(context, leftover.id).clearBookOverrides()
            DiskPageCache(context).clearBook(leftover.id)
        }
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
            val peer = thread(isDaemon = true) { serve(server, archive) }
            val base = "http://127.0.0.1:${server.localPort}/"
            val url = base + "lock.cbz"
            val sourceId = db.sourceDao().insert(SourceEntity(kind = SourceEntity.KIND_WEBDAV,
                label = FIXTURE, endpoint = base, addedAt = 1))
            var book = 0L
            try {
                db.sourceDao().get(sourceId)!!
                assertEquals(1, LibraryScanner(context, db).scanRemoteForTest(db.sourceDao().get(sourceId)!!, base) {
                    listOf(LibraryScanner.RemoteEntry(url, "lock.cbz", false, archive.size.toLong()))
                }.added)
                book = db.bookDao().findByRef(sourceId, url)!!.id
                ReaderPrefs(context, book).apply {
                    scrollMode = 1
                    dualPage = false
                    tapFlipMode = 1
                    tapFlipSwap = false
                    this.zoneHint = zoneHint
                    showPageLabel = true
                    this.doubleZoom = doubleZoom
                    detectSideways = false
                    holdZoom = false
                    prefetchPrev = 0
                    prefetchNext = 0
                }
                fun open(): ActivityScenario<ReadingActivity> =
                    ActivityScenario.launch(Intent(context, ReadingActivity::class.java)
                        .putExtra(ReadingActivity.EXTRA_BOOK_ID, book)
                        .putExtra(ReadingActivity.EXTRA_START_PAGE, 0))

                block(::open)
            } finally {
                db.sourceDao().delete(sourceId)
                if (book != 0L) {
                    ReaderPrefs(context, book).clearBookOverrides()
                    DiskPageCache(context).clearBook(book)
                }
                server.close()
                peer.join(2000)
            }
        }
    }

    private fun lock(reader: ReadingActivity) = reader.findViewById<View>(R.id.lock)

    private fun topBar(reader: ReadingActivity) = reader.findViewById<View>(R.id.top_bar)

    private fun page(n: Int) = "$n / 4"

    private fun label(reader: ReadingActivity) =
        reader.findViewById<TextView>(R.id.page_label).text.toString()

    private fun windowPoint(reader: ReadingActivity, fx: Float, fy: Float): Pair<Float, Float> {
        val root = reader.findViewById<View>(R.id.reader_root)
        val loc = IntArray(2)
        root.getLocationInWindow(loc)
        return (loc[0] + root.width * fx) to (loc[1] + root.height * fy)
    }

    private fun tapRaw(reader: ReadingActivity, fx: Float, fy: Float, at: Long = SystemClock.uptimeMillis()) {
        val (x, y) = windowPoint(reader, fx, fy)
        val down = MotionEvent.obtain(at, at, MotionEvent.ACTION_DOWN, x, y, 0)
        val up = MotionEvent.obtain(at, at + 30, MotionEvent.ACTION_UP, x, y, 0)
        try {
            reader.dispatchTouchEvent(down)
            reader.dispatchTouchEvent(up)
        } finally {
            down.recycle()
            up.recycle()
        }
    }

    private fun tapAt(session: ActivityScenario<ReadingActivity>, fx: Float, fy: Float) {
        session.onActivity { tapRaw(it, fx, fy) }
    }

    private fun tapCenter(session: ActivityScenario<ReadingActivity>) = tapAt(session, 0.5f, 0.5f)

    private fun doubleTapAt(session: ActivityScenario<ReadingActivity>, fx: Float, fy: Float) {
        session.onActivity { reader ->
            val start = SystemClock.uptimeMillis()
            tapRaw(reader, fx, fy, start)
            tapRaw(reader, fx, fy, start + 80)
        }
    }

    private fun lockCenter(reader: ReadingActivity): Pair<Float, Float> {
        val lock = reader.findViewById<View>(R.id.lock)
        val loc = IntArray(2)
        lock.getLocationInWindow(loc)
        return (loc[0] + lock.width / 2f) to (loc[1] + lock.height / 2f)
    }

    private fun tapLock(session: ActivityScenario<ReadingActivity>) {
        session.onActivity { reader ->
            val (x, y) = lockCenter(reader)
            val at = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(at, at, MotionEvent.ACTION_DOWN, x, y, 0)
            val up = MotionEvent.obtain(at, at + 30, MotionEvent.ACTION_UP, x, y, 0)
            try {
                reader.dispatchTouchEvent(down)
                reader.dispatchTouchEvent(up)
            } finally {
                down.recycle()
                up.recycle()
            }
        }
    }

    private fun dragLock(session: ActivityScenario<ReadingActivity>, dx: Float, dy: Float) {
        session.onActivity { reader ->
            val (sx, sy) = lockCenter(reader)
            val at = SystemClock.uptimeMillis()
            val events = ArrayList<MotionEvent>()
            events.add(MotionEvent.obtain(at, at, MotionEvent.ACTION_DOWN, sx, sy, 0))
            val steps = 6
            for (i in 1..steps) {
                val x = sx + dx * i / steps
                val y = sy + dy * i / steps
                events.add(MotionEvent.obtain(at, at + i * 16L, MotionEvent.ACTION_MOVE, x, y, 0))
            }
            events.add(MotionEvent.obtain(at, at + (steps + 1) * 16L, MotionEvent.ACTION_UP, sx + dx, sy + dy, 0))
            try {
                events.forEach { reader.dispatchTouchEvent(it) }
            } finally {
                events.forEach { it.recycle() }
            }
        }
    }

    private fun <T> read(session: ActivityScenario<ReadingActivity>, block: (ReadingActivity) -> T): T {
        var out: T? = null
        session.onActivity { out = block(it) }
        @Suppress("UNCHECKED_CAST")
        return out as T
    }

    private fun waitFor(
        session: ActivityScenario<ReadingActivity>,
        what: String,
        condition: (ReadingActivity) -> Boolean,
    ) {
        val deadline = SystemClock.uptimeMillis() + 7000
        var state = ""
        do {
            var done = false
            session.onActivity {
                done = condition(it)
                state = "label=" + label(it) +
                    ", loading=" + it.findViewById<View>(R.id.loading).isShown +
                    ", error=" + it.findViewById<View>(R.id.error).isShown
            }
            if (done) return
            SystemClock.sleep(30)
        } while (SystemClock.uptimeMillis() < deadline)
        throw AssertionError("未等到：$what（$state）")
    }

    private fun sampleArchive(): ByteArray = ByteArrayOutputStream().use { out ->
        ZipOutputStream(out).use { zip ->
            for (page in 0..3) {
                val bitmap = Bitmap.createBitmap(240, 320, Bitmap.Config.ARGB_8888)
                try {
                    val canvas = Canvas(bitmap)
                    canvas.drawColor(Color.rgb(200 + page * 8, 190, 210))
                    zip.putNextEntry(ZipEntry("0${page + 1}.png"))
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, zip))
                    zip.closeEntry()
                } finally {
                    bitmap.recycle()
                }
            }
        }
        out.toByteArray()
    }

    private fun serve(server: ServerSocket, archive: ByteArray) {
        while (!server.isClosed) runCatching {
            server.accept().use { socket ->
                socket.soTimeout = 3000
                val reader = socket.getInputStream().bufferedReader()
                val request = reader.readLine().orEmpty()
                val headers = generateSequence { reader.readLine()?.takeIf(String::isNotEmpty) }.toList()
                val range = headers.firstNotNullOfOrNull {
                    Regex("Range: bytes=(\\d+)-(\\d+)", RegexOption.IGNORE_CASE).matchEntire(it)
                }
                val start = range?.groupValues?.get(1)?.toInt() ?: 0
                val end = range?.groupValues?.get(2)?.toInt()?.coerceAtMost(archive.lastIndex) ?: archive.lastIndex
                val length = end - start + 1
                val response = if (range == null) "200 OK" else "206 Partial Content"
                val contentRange = if (range == null) "" else "Content-Range: bytes $start-$end/${archive.size}\r\n"
                socket.getOutputStream().apply {
                    write("HTTP/1.1 $response\r\nContent-Length: $length\r\n${contentRange}Connection: close\r\n\r\n".toByteArray())
                    if (request.startsWith("GET ")) write(archive, start, length)
                    flush()
                }
            }
        }
    }

    private companion object {
        const val FIXTURE = "Lock regression fixture"
    }
}
