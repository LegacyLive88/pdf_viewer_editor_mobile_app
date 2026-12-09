package io.github.legacylive88.simplepdfs.sign

import android.content.Context
import io.github.legacylive88.simplepdfs.pdfcore.StampImage
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream

/**
 * Keeps the signature picture between sessions: one file in the app's private storage, which
 * no other app can read and which is not part of any backup (see `data_extraction_rules.xml`).
 *
 * The file holds the pixels exactly as they are placed, so that the same signature put into a
 * document on different days is the same picture, and the document stores it once.
 */
class SignatureStore(private val file: File) {

    constructor(context: Context) : this(File(context.filesDir, FILE_NAME))

    /** The stored signature, or null when there is none (or the file cannot be read: then it is as good as none). */
    fun load(): StampImage? {
        if (!file.isFile) return null
        return try {
            DataInputStream(InflaterInputStream(file.inputStream().buffered())).use { input ->
                if (input.readInt() != MAGIC) return null
                val width = input.readInt()
                val height = input.readInt()
                if (width !in 1..StampImage.MAX_SIDE || height !in 1..StampImage.MAX_SIDE) return null
                if (width.toLong() * height > StampImage.MAX_PIXELS) return null
                val bytes = ByteArray(width * 4)
                val pixels = IntArray(width * height)
                for (y in 0 until height) {
                    input.readFully(bytes)
                    var k = 0
                    for (x in 0 until width) {
                        pixels[y * width + x] = ((bytes[k].toInt() and 0xFF) shl 24) or ((bytes[k + 1].toInt() and 0xFF) shl 16) or
                            ((bytes[k + 2].toInt() and 0xFF) shl 8) or (bytes[k + 3].toInt() and 0xFF)
                        k += 4
                    }
                }
                StampImage(width, height, pixels)
            }
        } catch (_: Exception) {
            null
        }
    }

    /** Stores [image] in place of whatever was stored. Either all of it is stored or the old one stays. */
    @Throws(IOException::class)
    fun save(image: StampImage) {
        val parent = file.absoluteFile.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) throw IOException("No place to keep the signature")
        val fresh = File(file.path + ".new")
        try {
            DataOutputStream(DeflaterOutputStream(fresh.outputStream().buffered())).use { out ->
                out.writeInt(MAGIC)
                out.writeInt(image.width)
                out.writeInt(image.height)
                val bytes = ByteArray(image.width * 4)
                for (y in 0 until image.height) {
                    var k = 0
                    for (x in 0 until image.width) {
                        val p = image.pixels[y * image.width + x]
                        bytes[k] = (p ushr 24).toByte()
                        bytes[k + 1] = (p ushr 16).toByte()
                        bytes[k + 2] = (p ushr 8).toByte()
                        bytes[k + 3] = p.toByte()
                        k += 4
                    }
                    out.write(bytes)
                }
            }
            if (!fresh.renameTo(file)) {
                file.delete()
                if (!fresh.renameTo(file)) throw IOException("The signature could not be kept")
            }
        } finally {
            fresh.delete()
        }
    }

    /** Forgets the signature. */
    fun clear() {
        file.delete()
        File(file.path + ".new").delete()
    }

    private companion object {
        const val FILE_NAME = "signature.bin"

        /** "LSP" and the version of this layout. */
        const val MAGIC = 0x4C535001
    }
}
