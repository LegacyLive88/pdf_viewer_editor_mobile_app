package io.github.legacylive88.simplepdfs.sign

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import io.github.legacylive88.simplepdfs.pdfcore.StampImage
import java.io.IOException
import kotlin.math.max

/** Reads the picture someone chose. */
fun interface PictureReader {

    /**
     * The picture at [uri]: the right way up, in the colours of the screen, and no larger
     * than [SignaturePicture.DECODE_SIDE] on its longer side.
     *
     * @throws IOException when there is no picture there that this device can read
     */
    @Throws(IOException::class)
    fun read(uri: Uri): StampImage

    companion object {

        /** Reads with what the device itself brings: every kind of picture the device can show. */
        fun platform(context: Context): PictureReader {
            val app = context.applicationContext
            return PictureReader { uri ->
                val bitmap = try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) decode(app, uri) else decodeOld(app, uri)
                } catch (e: IOException) {
                    throw e
                } catch (e: Exception) {
                    // a provider that refuses, a picture too large for memory…
                    throw IOException("The picture could not be read", e)
                } catch (e: OutOfMemoryError) {
                    throw IOException("The picture is too large", e)
                }
                try {
                    val w = bitmap.width
                    val h = bitmap.height
                    if (w < 1 || h < 1 || w > StampImage.MAX_SIDE || h > StampImage.MAX_SIDE || w.toLong() * h > StampImage.MAX_PIXELS) {
                        throw IOException("The picture has an unusable size")
                    }
                    val pixels = IntArray(w * h)
                    bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
                    StampImage(w, h, pixels)
                } catch (e: OutOfMemoryError) {
                    throw IOException("The picture is too large", e)
                } finally {
                    bitmap.recycle()
                }
            }
        }

        /** How many pixels to take as one so that the longer side is no more than wanted. */
        private fun sampling(width: Int, height: Int): Int {
            val longer = max(width, height)
            return max(1, (longer + SignaturePicture.DECODE_SIDE - 1) / SignaturePicture.DECODE_SIDE)
        }

        /** Android 9 and later: turns the picture as its camera says and converts its colours. */
        @androidx.annotation.RequiresApi(Build.VERSION_CODES.P)
        private fun decode(context: Context, uri: Uri): Bitmap {
            val source = ImageDecoder.createSource(context.contentResolver, uri)
            return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                // the pixels are read back, which a picture kept on the graphics chip does not allow
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setTargetSampleSize(sampling(info.size.width, info.size.height))
                decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
            }
        }

        /**
         * Android 7 and 8, which read a camera's picture as its sensor saw it: lying on its
         * side when the phone was held upright. What the camera noted about that is read
         * with [JpegOrientation] and the picture turned accordingly.
         */
        private fun decodeOld(context: Context, uri: Uri): Bitmap {
            val resolver = context.contentResolver
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            (resolver.openInputStream(uri) ?: throw IOException("The picture cannot be opened")).use {
                BitmapFactory.decodeStream(it, null, bounds)
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IOException("This is not a picture")
            // this decoder only halves; the next power of two is taken
            var sample = 1
            while (sample < sampling(bounds.outWidth, bounds.outHeight)) sample *= 2
            val options = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = (resolver.openInputStream(uri) ?: throw IOException("The picture cannot be opened")).use {
                BitmapFactory.decodeStream(it, null, options)
            } ?: throw IOException("This is not a picture")
            val orientation = try {
                (resolver.openInputStream(uri) ?: return decoded).use { JpegOrientation.read(it.buffered()) }
            } catch (_: Exception) {
                JpegOrientation.NORMAL
            }
            val turn = Matrix()
            when (orientation) {
                JpegOrientation.FLIP_HORIZONTAL -> turn.setScale(-1f, 1f)
                JpegOrientation.ROTATE_180 -> turn.setRotate(180f)
                JpegOrientation.FLIP_VERTICAL -> turn.setScale(1f, -1f)
                JpegOrientation.TRANSPOSE -> {
                    turn.setRotate(90f)
                    turn.postScale(-1f, 1f)
                }
                JpegOrientation.ROTATE_90 -> turn.setRotate(90f)
                JpegOrientation.TRANSVERSE -> {
                    turn.setRotate(270f)
                    turn.postScale(-1f, 1f)
                }
                JpegOrientation.ROTATE_270 -> turn.setRotate(270f)
                else -> return decoded
            }
            val turned = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, turn, false)
            if (turned !== decoded) decoded.recycle()
            return turned
        }
    }
}
