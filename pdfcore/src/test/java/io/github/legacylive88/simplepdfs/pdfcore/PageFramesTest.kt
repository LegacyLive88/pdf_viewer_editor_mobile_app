package io.github.legacylive88.simplepdfs.pdfcore

import com.tom_roush.pdfbox.pdmodel.PDDocument
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.IOException

/**
 * How a page is turned and cut for display, as told to a renderer that does not work it out
 * itself ([PageFrames]; the renderer is Android 7's, see `TurnedPages` in the app).
 *
 * What is checked here is that the frame says what the file says, read directly, and that it
 * agrees with what a session says about the same page. That a page drawn with it *looks*
 * right is shown on the device (`ViewerDeviceTest.everyPageIsDrawnAsThePlatformDrawsAWholePage`).
 * `ImagePlacementTest` ties the frames to pictures that were placed: each must be found, by
 * an interpreter of the page's content, where the frame says its corners are.
 */
@RunWith(RobolectricTestRunner::class)
class PageFramesTest : PdfTestBase() {

    private fun frames(file: File) = PageFrames.open(file, File(file.parentFile, "frames-work").apply { mkdirs() })

    @Test
    fun aPageThatIsNeitherTurnedNorCutIsPlain() {
        val file = fixture("basic.pdf")
        val session = open(file)
        frames(file).use { frames ->
            assertEquals(session.pageCount, frames.pageCount)
            for (page in 0 until frames.pageCount) {
                val frame = frames.frame(page)!!
                assertTrue("page ${page + 1}", frame.isPlain)
                assertEquals(session.pageSize(page).width, frame.width, 0f)
                assertEquals(session.pageSize(page).height, frame.height, 0f)
                // the bottom left of the paper is the bottom left of the display, y turned over
                assertEquals(0f, frame.displayX(0f, 0f), 0f)
                assertEquals(frame.height, frame.displayY(0f, 0f), 0f)
                assertEquals(100f, frame.displayX(100f, 700f), 0f)
                assertEquals(frame.height - 700f, frame.displayY(100f, 700f), 0f)
            }
        }
    }

    @Test
    fun aTurnedOrCutPageIsFramedByItsVisibleBoxAndTheWayItIsTurned() {
        var turned = 0
        var moved = 0
        for (name in listOf("rotated.pdf", "a4_turned.pdf", "page_tree.pdf")) {
            val file = fixture(name)
            val session = open(file)
            frames(file).use { frames ->
                assertEquals(session.pageCount, frames.pageCount)
                PDDocument.load(file).use { doc ->
                    for (page in 0 until frames.pageCount) {
                        val where = "$name page ${page + 1}"
                        val frame = frames.frame(page)!!
                        val size = session.pageSize(page)
                        assertEquals(where, size.width, frame.width, 0.001f)
                        assertEquals(where, size.height, frame.height, 0.001f)

                        // what the file says, read here without the engine's help
                        val box = doc.getPage(page).cropBox
                        val quarterTurns = ((doc.getPage(page).rotation % 360 + 360) % 360) / 90
                        val w = frame.width
                        val h = frame.height
                        // the four corners of the visible box, counter-clockwise from the bottom
                        // left of the paper, and where on the display each must be: turned
                        // clockwise by a quarter, the bottom left of the paper is shown top left
                        val paper = listOf(
                            box.lowerLeftX to box.lowerLeftY, box.upperRightX to box.lowerLeftY,
                            box.upperRightX to box.upperRightY, box.lowerLeftX to box.upperRightY,
                        )
                        val display = listOf(0f to h, w to h, w to 0f, 0f to 0f) // not turned: bottom left, bottom right, top right, top left
                        for (corner in 0 until 4) {
                            // each quarter turn clockwise moves a corner on by one, clockwise on the display
                            val shown = display[(corner + 4 - quarterTurns) % 4]
                            val (x, y) = paper[corner]
                            assertEquals("$where: x of corner $corner", shown.first, frame.displayX(x, y), 0.002f)
                            assertEquals("$where: y of corner $corner", shown.second, frame.displayY(x, y), 0.002f)
                        }
                        val plain = quarterTurns == 0 && box.lowerLeftX == 0f && box.lowerLeftY == 0f
                        assertEquals("$where is plain", plain, frame.isPlain)
                        if (quarterTurns != 0) turned++
                        if (box.lowerLeftX != 0f || box.lowerLeftY != 0f) moved++
                    }
                }
            }
        }
        // the fixtures hold what this is about: every quarter turn, twice over, and boxes that begin elsewhere
        assertTrue("turned pages: $turned", turned >= 9)
        assertTrue("pages whose box does not begin at the origin: $moved", moved >= 4)
    }

    @Test
    fun everyQuarterTurnIsThere() {
        // rotated.pdf: not turned, 90, 180, 270, 90 with a crop box, a media box that begins at (100, 100), -90
        val file = fixture("rotated.pdf")
        frames(file).use { frames ->
            fun linear(page: Int) = frames.frame(page)!!.let { listOf(it.a, it.b, it.c, it.d) }
            assertEquals(listOf(1f, 0f, 0f, -1f), linear(0))
            assertEquals(listOf(0f, 1f, 1f, 0f), linear(1))
            assertEquals(listOf(-1f, 0f, 0f, 1f), linear(2))
            assertEquals(listOf(0f, -1f, -1f, 0f), linear(3))
            assertEquals(listOf(0f, 1f, 1f, 0f), linear(4))
            assertEquals(listOf(1f, 0f, 0f, -1f), linear(5))
            assertEquals("-90 is 270", listOf(0f, -1f, -1f, 0f), linear(6))
            // the crop box [36 60 500 760], turned: 700 wide and 464 high, its corner (36, 60) top left
            val cropped = frames.frame(4)!!
            assertEquals(700f, cropped.width, 0f)
            assertEquals(464f, cropped.height, 0f)
            assertEquals(0f, cropped.displayX(36f, 60f), 0f)
            assertEquals(0f, cropped.displayY(36f, 60f), 0f)
            // the media box [100 100 712 892]: not turned, but not plain either
            val moved = frames.frame(5)!!
            assertFalse(moved.isPlain)
            assertEquals(0f, moved.displayX(100f, 892f), 0f)
            assertEquals(0f, moved.displayY(100f, 892f), 0f)
            assertEquals(612f, moved.width, 0f)
            assertEquals(792f, moved.height, 0f)
        }
    }

    @Test
    fun whatCannotBeToldIsNotMadeUp() {
        val file = fixture("basic.pdf")
        val frames = frames(file)
        assertNull(frames.frame(-1))
        assertNull(frames.frame(frames.pageCount))
        assertNotNull(frames.frame(0))
        frames.close()
        frames.close() // closing twice is harmless
        frames.frame(0) // and asking afterwards does not fail, whatever it tells

        val work = tmp.newFolder()
        val junk = File(work, "junk.pdf").apply { writeText("this is not a PDF") }
        try {
            PageFrames.open(junk, work).close()
            fail("something that is not a PDF must not be read")
        } catch (_: IOException) {
            // expected
        }
        // a file that needs a password is not opened here either
        if (fixtureExists("encrypted_user.pdf")) {
            val locked = fixture("encrypted_user.pdf")
            try {
                PageFrames.open(locked, work).close()
                fail("a file that needs a password must not be read")
            } catch (_: IOException) {
                // expected
            }
        }
        // one that only restricts what may be done with it can be read: its pages are drawn, too
        if (fixtureExists("encrypted_owner.pdf")) {
            PageFrames.open(fixture("encrypted_owner.pdf"), work).use { owner ->
                assertTrue(owner.pageCount > 0)
                assertNotNull(owner.frame(0))
            }
        }
        // nothing is left behind next to the file, and the file is as it was
        assertEquals(listOf("junk.pdf"), work.list()!!.sorted())
    }
}
