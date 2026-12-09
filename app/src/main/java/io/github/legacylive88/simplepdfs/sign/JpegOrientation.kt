package io.github.legacylive88.simplepdfs.sign

import java.io.InputStream

/**
 * Which way up a camera says its JPEG picture is.
 *
 * A camera stores what its sensor saw and notes separately how the device was held. Android 9
 * and later turn the picture accordingly when they read it; Android 7 and 8 do not, and the
 * reader they offer for that note has known security bugs on those versions. The note is one
 * number in a well-defined place, so it is read here instead: from the stream, without
 * trusting any length the file states, and without ever failing on a file that is not what it
 * claims to be.
 */
object JpegOrientation {

    /** As stored: nothing to do. */
    const val NORMAL = 1
    const val FLIP_HORIZONTAL = 2
    const val ROTATE_180 = 3
    const val FLIP_VERTICAL = 4

    /** Mirrored along the diagonal from top left to bottom right. */
    const val TRANSPOSE = 5

    /** To be turned a quarter clockwise to be upright. */
    const val ROTATE_90 = 6

    /** Mirrored along the other diagonal. */
    const val TRANSVERSE = 7

    /** To be turned a quarter anticlockwise to be upright. */
    const val ROTATE_270 = 8

    /** No picture has more parts than this before its pixels begin. */
    private const val MAX_SEGMENTS = 64

    /**
     * The orientation noted in the picture [input] delivers: one of the constants above.
     * [NORMAL] when there is no note, when it makes no sense, or when this is no JPEG at all.
     * Reads no further than to where the pixels begin; does not close [input].
     */
    fun read(input: InputStream): Int = try {
        find(input)
    } catch (_: Exception) {
        NORMAL
    }

    private fun find(input: InputStream): Int {
        if (input.read() != 0xFF || input.read() != 0xD8) return NORMAL
        repeat(MAX_SEGMENTS) {
            // a part begins with FF (any number of them) and the byte that says what it is
            var marker = input.read()
            if (marker != 0xFF) return NORMAL
            while (marker == 0xFF) marker = input.read()
            when (marker) {
                // the pixels begin, or the picture ends: no note came before
                -1, 0xDA, 0xD9 -> return NORMAL
                // parts that are a marker and nothing else
                0x01, in 0xD0..0xD7 -> return@repeat
            }
            val high = input.read()
            val low = input.read()
            if (high < 0 || low < 0) return NORMAL
            val length = ((high shl 8) or low) - 2
            if (length < 0) return NORMAL
            if (marker != 0xE1) {
                if (!skip(input, length)) return NORMAL
                return@repeat
            }
            val data = ByteArray(length)
            if (!fill(input, data)) return NORMAL
            // other things use this kind of part too; the camera's notes say "Exif" first
            if (length >= 6 && data[0] == 'E'.code.toByte() && data[1] == 'x'.code.toByte() && data[2] == 'i'.code.toByte() &&
                data[3] == 'f'.code.toByte() && data[4].toInt() == 0 && data[5].toInt() == 0
            ) {
                return orientation(data, 6)
            }
        }
        return NORMAL
    }

    /** Reads the note out of a camera's notes, which begin at [start] in [data]. */
    private fun orientation(data: ByteArray, start: Int): Int {
        val size = data.size - start
        if (size < 8) return NORMAL
        // the notes say first in which order they write the bytes of a number
        val little = when {
            data[start] == 'I'.code.toByte() && data[start + 1] == 'I'.code.toByte() -> true
            data[start] == 'M'.code.toByte() && data[start + 1] == 'M'.code.toByte() -> false
            else -> return NORMAL
        }
        fun u16(at: Int): Int {
            val a = data[start + at].toInt() and 0xFF
            val b = data[start + at + 1].toInt() and 0xFF
            return if (little) (b shl 8) or a else (a shl 8) or b
        }
        fun u32(at: Int): Long = if (little) {
            u16(at).toLong() or (u16(at + 2).toLong() shl 16)
        } else {
            (u16(at).toLong() shl 16) or u16(at + 2).toLong()
        }
        if (u16(2) != 42) return NORMAL
        val list = u32(4)
        if (list < 8 || list > size - 2) return NORMAL
        val at = list.toInt()
        val entries = u16(at)
        for (i in 0 until entries) {
            val entry = at + 2 + i * 12
            if (entry + 12 > size) return NORMAL
            if (u16(entry) != 0x0112) continue
            // one number, written as a short one or (by a few cameras) a long one
            val value = when (u16(entry + 2)) {
                3 -> u16(entry + 8).toLong()
                4 -> u32(entry + 8)
                else -> return NORMAL
            }
            return if (u32(entry + 4) == 1L && value in NORMAL..ROTATE_270) value.toInt() else NORMAL
        }
        return NORMAL
    }

    private fun fill(input: InputStream, into: ByteArray): Boolean {
        var done = 0
        while (done < into.size) {
            val n = input.read(into, done, into.size - done)
            if (n <= 0) return false
            done += n
        }
        return true
    }

    private fun skip(input: InputStream, count: Int): Boolean {
        var left = count.toLong()
        while (left > 0) {
            val n = input.skip(left)
            if (n > 0) {
                left -= n
            } else {
                // a stream may decline to skip without being at its end
                if (input.read() < 0) return false
                left--
            }
        }
        return true
    }
}
