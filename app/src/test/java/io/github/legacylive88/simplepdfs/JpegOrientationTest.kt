package io.github.legacylive88.simplepdfs

import io.github.legacylive88.simplepdfs.sign.JpegOrientation
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlin.random.Random

/**
 * Reading which way up a camera says its picture is. The pictures are put together here byte
 * by byte, as the JPEG and Exif specifications lay them out.
 */
class JpegOrientationTest {

    /** One part of a JPEG file: its marker, its length, what it holds. */
    private fun part(marker: Int, data: ByteArray): ByteArray = ByteArrayOutputStream().apply {
        write(0xFF)
        write(marker)
        write((data.size + 2) shr 8)
        write((data.size + 2) and 0xFF)
        write(data)
    }.toByteArray()

    /**
     * A camera's notes with the orientation in them.
     *
     * @param little the order in which the bytes of a number are written
     * @param before how many other notes come first
     * @param type how the number is written: 3 short, 4 long
     */
    private fun notes(orientation: Int, little: Boolean = true, before: Int = 2, type: Int = 3, count: Int = 1, tag: Int = 0x0112): ByteArray {
        val out = ByteArrayOutputStream()
        fun u16(v: Int) {
            if (little) { out.write(v and 0xFF); out.write(v shr 8) } else { out.write(v shr 8); out.write(v and 0xFF) }
        }
        fun u32(v: Int) {
            if (little) { u16(v and 0xFFFF); u16(v ushr 16) } else { u16(v ushr 16); u16(v and 0xFFFF) }
        }
        out.write("Exif".toByteArray())
        out.write(0)
        out.write(0)
        out.write((if (little) "II" else "MM").toByteArray())
        u16(42)
        u32(8)
        u16(before + 1)
        // who made the camera, and how many dots to the inch
        repeat(before) { i ->
            u16(0x010F + i)
            u16(3)
            u32(1)
            u16(7)
            u16(0)
        }
        u16(tag)
        u16(type)
        u32(count)
        if (type == 4) u32(orientation) else { u16(orientation); u16(0) }
        u32(0)
        return out.toByteArray()
    }

    private val start = byteArrayOf(0xFF.toByte(), 0xD8.toByte())
    private val jfif = part(0xE0, "JFIF\u0000\u0001\u0001\u0000\u0000\u0001\u0000\u0001\u0000\u0000".toByteArray(Charsets.ISO_8859_1))
    private val pixels = part(0xDA, ByteArray(10)) + ByteArray(200) { (it * 7).toByte() } + byteArrayOf(0xFF.toByte(), 0xD9.toByte())

    private fun read(bytes: ByteArray) = JpegOrientation.read(ByteArrayInputStream(bytes))

    @Test
    fun theOrientationIsReadWhicheverWayTheCameraWroteIt() {
        for (orientation in 1..8) {
            for (little in listOf(true, false)) {
                val what = "orientation $orientation, ${if (little) "low byte first" else "high byte first"}"
                assertEquals(what, orientation, read(start + part(0xE1, notes(orientation, little)) + pixels))
                assertEquals("$what, after other parts", orientation, read(start + jfif + part(0xFE, "a comment".toByteArray()) + part(0xE1, notes(orientation, little)) + pixels))
                assertEquals("$what, written as a long number", orientation, read(start + part(0xE1, notes(orientation, little, type = 4)) + pixels))
                assertEquals("$what, as the only note", orientation, read(start + part(0xE1, notes(orientation, little, before = 0)) + pixels))
            }
        }
        // the same kind of part is used for other things; the camera's notes can come after one
        val other = part(0xE1, "http://ns.adobe.com/xap/1.0/\u0000<x:xmpmeta/>".toByteArray(Charsets.ISO_8859_1))
        assertEquals(6, read(start + jfif + other + part(0xE1, notes(6)) + pixels))
        // filler bytes between parts are allowed
        assertEquals(8, read(start + byteArrayOf(0xFF.toByte(), 0xFF.toByte()) + part(0xE1, notes(8)).drop(1).toByteArray() + pixels))
        // a part as large as parts get
        assertEquals(3, read(start + part(0xE2, ByteArray(65533)) + part(0xE1, notes(3)) + pixels))
    }

    @Test
    fun aStreamThatDeliversLittleAtATimeIsReadJustTheSame() {
        val bytes = start + jfif + part(0xE2, ByteArray(5000)) + part(0xE1, notes(6, little = false)) + pixels
        val trickle = object : InputStream() {
            private var at = 0
            var asked = 0
            override fun read(): Int = if (at < bytes.size) bytes[at++].toInt() and 0xFF else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (at >= bytes.size) return -1
                val n = minOf(len, 3, bytes.size - at)
                System.arraycopy(bytes, at, b, off, n)
                at += n
                return n
            }
            // one that will not skip at all
            override fun skip(n: Long): Long = 0L.also { asked++ }
        }
        assertEquals(6, JpegOrientation.read(trickle))
    }

    @Test
    fun withoutANoteThePictureIsAsItIs() {
        val normal = JpegOrientation.NORMAL
        assertEquals("no notes at all", normal, read(start + jfif + pixels))
        assertEquals("notes without this one", normal, read(start + part(0xE1, notes(6, tag = 0x0132)) + pixels))
        assertEquals("the note comes after the pixels have begun", normal, read(start + jfif + pixels + part(0xE1, notes(6))))
        assertEquals("a number that means nothing", normal, read(start + part(0xE1, notes(0)) + pixels))
        assertEquals(normal, read(start + part(0xE1, notes(9)) + pixels))
        assertEquals(normal, read(start + part(0xE1, notes(70000, type = 4)) + pixels))
        assertEquals("several numbers where one belongs", normal, read(start + part(0xE1, notes(6, count = 2)) + pixels))
        assertEquals("written as text", normal, read(start + part(0xE1, notes(6, type = 2)) + pixels))
        assertEquals("not a JPEG: a PNG", normal, read(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte()) + ByteArray(100)))
        assertEquals("nothing", normal, read(ByteArray(0)))
        assertEquals(normal, read(start))
        assertEquals(normal, read(byteArrayOf(0xFF.toByte())))
    }

    @Test
    fun aFileThatIsNotWhatItClaimsDoesNoHarm() {
        val normal = JpegOrientation.NORMAL
        val good = start + jfif + part(0xE1, notes(6)) + pixels
        // cut off anywhere
        for (length in 0 until good.size - pixels.size) {
            assertEquals("cut off after $length bytes", normal, read(good.copyOf(length)))
        }
        // a part that says it is longer than the file
        assertEquals(normal, read(start + byteArrayOf(0xFF.toByte(), 0xE1.toByte(), 0xFF.toByte(), 0xFF.toByte()) + notes(6)))
        assertEquals(normal, read(start + byteArrayOf(0xFF.toByte(), 0xE0.toByte(), 0xFF.toByte(), 0xFF.toByte()) + ByteArray(50)))
        // a part that says it is shorter than its own length field
        assertEquals(normal, read(start + byteArrayOf(0xFF.toByte(), 0xE1.toByte(), 0, 1) + notes(6) + pixels))
        // notes that point outside themselves
        for (offset in listOf(0, 4, 7, 60, 0x7FFFFFFF, -1)) {
            val bad = notes(6)
            // the place of the list of notes: bytes 10..13 (after "Exif", two zeros, "II" and 42)
            bad[10] = offset.toByte(); bad[11] = (offset shr 8).toByte(); bad[12] = (offset shr 16).toByte(); bad[13] = (offset ushr 24).toByte()
            assertEquals("list said to be at $offset", normal, read(start + part(0xE1, bad) + pixels))
        }
        // notes that say there are more of them than there are
        val many = notes(6, before = 0)
        many[14] = 0xFF.toByte(); many[15] = 0xFF.toByte()
        assertEquals("the one note that is there is still found", 6, read(start + part(0xE1, many) + pixels))
        many[16] = 0 // and it is not the one looked for
        assertEquals(normal, read(start + part(0xE1, many) + pixels))
        // neither order of bytes, or not the number that must follow
        val order = notes(6); order[6] = 'X'.code.toByte()
        assertEquals(normal, read(start + part(0xE1, order) + pixels))
        val magic = notes(6); magic[8] = 43
        assertEquals(normal, read(start + part(0xE1, magic) + pixels))
        // parts without end
        val endless = ByteArrayOutputStream().apply { write(start); repeat(500) { write(part(0xE2, ByteArray(4))) }; write(part(0xE1, notes(6))) }
        assertEquals("gives up long before", normal, read(endless.toByteArray()))
        // and whatever else: never an error, always one of the eight
        val random = Random(42)
        repeat(3000) {
            val noise = good.clone()
            repeat(1 + random.nextInt(6)) { noise[2 + random.nextInt(noise.size - 2)] = random.nextInt(256).toByte() }
            val result = read(noise)
            assertEquals(true, result in 1..8)
        }
        repeat(500) {
            val result = read(start + Random(it).nextBytes(300))
            assertEquals(true, result in 1..8)
        }
        // a stream that fails
        val failing = object : InputStream() {
            private var at = 0
            override fun read(): Int = if (at < 6) good[at++].toInt() and 0xFF else throw java.io.IOException("gone")
        }
        assertEquals(normal, JpegOrientation.read(failing))
    }
}
