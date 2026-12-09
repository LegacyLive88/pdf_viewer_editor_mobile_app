package io.github.legacylive88.simplepdfs

import io.github.legacylive88.simplepdfs.pdfcore.StampImage
import io.github.legacylive88.simplepdfs.sign.SignatureStore
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.DeflaterOutputStream

/**
 * Keeping the signature on the device. Plain files, so this runs anywhere.
 */
class SignatureStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun place() = File(tmp.newFolder(), "signature.bin")

    /** Every kind of pixel there is: see-through ones that still have a colour, extremes, and a pattern. */
    private fun picture(width: Int = 37, height: Int = 23): StampImage {
        val pixels = IntArray(width * height) { i -> (i * -0x61c88647) xor (i shl 7) }
        pixels[0] = 0
        pixels[1] = -1
        pixels[2] = 0x00FFFFFF
        pixels[3] = 0xFF000000.toInt()
        pixels[4] = 0x001A237E
        pixels[5] = 0x80FF0001.toInt()
        return StampImage(width, height, pixels)
    }

    /** A file as the store writes them, with a head of one's own choosing. */
    private fun write(file: File, magic: Int, width: Int, height: Int, pixels: Int) {
        DataOutputStream(DeflaterOutputStream(file.outputStream())).use { out ->
            out.writeInt(magic)
            out.writeInt(width)
            out.writeInt(height)
            repeat(pixels) { out.writeInt(0xFF102030.toInt()) }
        }
    }

    @Test
    fun whatIsKeptComesBackExactly() {
        val file = place()
        val store = SignatureStore(file)
        assertNull("nothing is kept to begin with", store.load())
        assertFalse(file.exists())

        val image = picture()
        store.save(image)
        assertTrue(file.isFile)
        val back = store.load()!!
        assertEquals(image.width, back.width)
        assertEquals(image.height, back.height)
        // Exactly, also where nothing can be seen: only then is the same signature the same
        // picture in every document, and stored there once.
        assertArrayEquals(image.pixels, back.pixels)
        // another store on the same file, as after the app was started again
        assertArrayEquals(image.pixels, SignatureStore(file).load()!!.pixels)
        assertEquals("nothing else is left lying about", listOf("signature.bin"), file.parentFile!!.list()!!.toList())

        // a real signature is mostly one colour: it takes little room
        val flat = StampImage(1200, 400, IntArray(1200 * 400) { if (it % 1200 in 300..305) 0xFF1A237E.toInt() else 0x001A237E })
        store.save(flat)
        assertTrue("kept in ${file.length()} bytes", file.length() < 40_000)
        assertArrayEquals(flat.pixels, store.load()!!.pixels)
    }

    @Test
    fun aNewSignatureTakesThePlaceOfTheOldOne() {
        val file = place()
        val store = SignatureStore(file)
        store.save(picture(37, 23))
        val other = picture(11, 60)
        store.save(other)
        val back = store.load()!!
        assertEquals(11, back.width)
        assertEquals(60, back.height)
        assertArrayEquals(other.pixels, back.pixels)
        assertEquals(listOf("signature.bin"), file.parentFile!!.list()!!.toList())

        // a place that does not exist yet is made
        val deep = File(File(tmp.newFolder(), "a"), "b/signature.bin")
        SignatureStore(deep).save(other)
        assertArrayEquals(other.pixels, SignatureStore(deep).load()!!.pixels)
    }

    @Test
    fun forgettingRemovesTheFile() {
        val file = place()
        val store = SignatureStore(file)
        store.clear() // nothing there: nothing happens
        store.save(picture())
        // what an interrupted save may have left behind goes as well
        val leftover = File(file.path + ".new").apply { writeText("half") }
        store.clear()
        assertFalse(file.exists())
        assertFalse(leftover.exists())
        assertNull(store.load())
        store.clear()
        store.save(picture(5, 5))
        assertNotNull(store.load())
    }

    @Test
    fun aFileThatIsNotASignatureIsAsGoodAsNone() {
        val file = place()
        val store = SignatureStore(file)
        val good = 0x4C535001

        file.writeBytes(ByteArray(0))
        assertNull("empty", store.load())
        file.writeText("this is not a signature at all")
        assertNull("something else", store.load())
        write(file, magic = 0x4C535002, width = 4, height = 4, pixels = 16)
        assertNull("written by a version that is not this one", store.load())
        write(file, good, width = 4, height = 4, pixels = 15)
        assertNull("cut short", store.load())
        write(file, good, width = 0, height = 4, pixels = 0)
        assertNull("no width", store.load())
        write(file, good, width = 4, height = -1, pixels = 0)
        assertNull("no height", store.load())
        write(file, good, width = 5000, height = 2, pixels = 0)
        assertNull("wider than a picture may be", store.load())
        write(file, good, width = 4000, height = 4000, pixels = 0)
        assertNull("more than fits in memory comfortably: must be refused before any room is made for it", store.load())
        // the real thing, cut off in the middle
        store.save(picture(200, 100))
        val bytes = file.readBytes()
        file.writeBytes(bytes.copyOf(bytes.size / 2))
        assertNull("half a file", store.load())

        // and the same head with all its pixels is one
        write(file, good, width = 4, height = 4, pixels = 16)
        assertEquals(0xFF102030.toInt(), store.load()!!.pixels[15])
    }

    @Test
    fun whenItCannotBeKeptThatIsSaidAndWhatWasKeptStays() {
        // somewhere nothing can be written: a file where the folder should be
        val blocked = File(tmp.newFile("occupied"), "signature.bin")
        try {
            SignatureStore(blocked).save(picture())
            fail("there is no place to keep it")
        } catch (e: IOException) {
            // expected
        }
        assertNull(SignatureStore(blocked).load())

        // the file's place taken by something that cannot be replaced
        val file = place()
        File(file, "in the way").apply { parentFile!!.mkdirs(); writeText("x") }
        try {
            SignatureStore(file).save(picture())
            fail("it cannot be put there")
        } catch (e: IOException) {
            // expected
        }
        assertNull(SignatureStore(file).load())
        assertFalse("no half-written file is left", File(file.path + ".new").exists())
    }
}
