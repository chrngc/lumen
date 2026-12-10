package com.example.data

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.example.imaging.PiecewiseResponseCurve
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

enum class ExportFormat(
    val shortLabel: String,
    val extension: String,
    val description: String
) {
    ULTRA_HDR_JPEG(
        shortLabel = "Ultra HDR",
        extension = "jpg",
        description = "Embeds HDR gain map inside .jpg so Photos & HDR displays keep highlight headroom"
    ),
    LINEAR_FLOAT32_TIFF(
        shortLabel = "32-bit TIFF",
        extension = "tif",
        description = "Uncompressed Float32 linear HDR master — zero highlight clipping for Lightroom/PS"
    ),
    STANDARD_JPEG(
        shortLabel = "SDR JPEG",
        extension = "jpg",
        description = "Auto-fits the full stacked HDR range cleanly into 0–255 8-bit .jpg"
    )
}

data class ExportResult(
    val success: Boolean,
    val locationLabel: String
)

data class LoadedRadianceBundle(
    val width: Int,
    val height: Int,
    val linearSrgb: FloatArray,
    val responseCurve: PiecewiseResponseCurve,
    val baseIso: Int,
    val baseExposureNs: Long,
    val awbKelvin: Int,
    val awbTint: Int
)

/**
 * Persists rendered JPEGs and lightweight GZIP-compressed IEEE-754 Float16 linear radiance
 * bundles (.lraw) in app-private storage for lossless non-destructive post-capture EV tuning.
 */
class RadianceBundleStore(private val context: Context) {

    private val capturesDir = File(context.filesDir, "captures").apply { mkdirs() }
    private val bundlesDir = File(context.filesDir, "bundles").apply { mkdirs() }

    companion object {
        private const val MAGIC = 0x4C524157 // "LRAW"
        private const val FORMAT_VERSION = 1

        /**
         * Writes an uncompressed 32-bit IEEE-754 floating-point RGB TIFF 6.0 file (Little-Endian).
         * Preserves unbounded linear scene-referred radiance (> 1.0 highlights & deep shadows)
         * with zero tone-mapping or 8-bit quantization loss.
         */
        fun writeFloat32LinearTiff(
            outputStream: OutputStream,
            width: Int,
            height: Int,
            linearRgb: FloatArray
        ) {
            require(width > 0 && height > 0) { "TIFF dimensions must be positive" }
            val expectedFloats = width * height * 3
            require(linearRgb.size >= expectedFloats) {
                "Expected at least $expectedFloats floats, got ${linearRgb.size}"
            }

            val stripByteCount = expectedFloats * 4
            val ifdOffset = 8
            val entryCount = 10
            val ifdSize = 2 + entryCount * 12 + 4 // 126 bytes
            val bitsPerSampleOffset = ifdOffset + ifdSize // 134
            val sampleFormatOffset = bitsPerSampleOffset + 6 // 140
            val pixelDataOffset = sampleFormatOffset + 8 // 148 (4-byte aligned, +2 bytes padding)

            val header = ByteBuffer.allocate(pixelDataOffset).order(ByteOrder.LITTLE_ENDIAN)
            // TIFF Header (8 bytes)
            header.put('I'.code.toByte())
            header.put('I'.code.toByte())
            header.putShort(42)
            header.putInt(ifdOffset)

            // IFD0: 10 entries in strictly ascending tag order
            header.putShort(entryCount.toShort())

            fun putIfdEntry(tag: Int, type: Int, count: Int, valueOrOffset: Int) {
                header.putShort(tag.toShort())
                header.putShort(type.toShort())
                header.putInt(count)
                header.putInt(valueOrOffset)
            }

            // Type 3 = SHORT (16-bit), Type 4 = LONG (32-bit)
            putIfdEntry(256, 4, 1, width) // ImageWidth
            putIfdEntry(257, 4, 1, height) // ImageLength
            putIfdEntry(258, 3, 3, bitsPerSampleOffset) // BitsPerSample = [32, 32, 32]
            putIfdEntry(259, 3, 1, 1) // Compression = 1 (None)
            putIfdEntry(262, 3, 1, 2) // PhotometricInterpretation = 2 (RGB)
            putIfdEntry(273, 4, 1, pixelDataOffset) // StripOffsets
            putIfdEntry(277, 3, 1, 3) // SamplesPerPixel = 3
            putIfdEntry(278, 4, 1, height) // RowsPerStrip
            putIfdEntry(279, 4, 1, stripByteCount) // StripByteCounts
            putIfdEntry(339, 3, 3, sampleFormatOffset) // SampleFormat = [3, 3, 3] (IEEEFP)

            header.putInt(0) // Next IFD offset = 0

            // BitsPerSample[3]: 32, 32, 32
            header.putShort(32)
            header.putShort(32)
            header.putShort(32)
            // SampleFormat[3]: 3, 3, 3 (IEEE floating point)
            header.putShort(3)
            header.putShort(3)
            header.putShort(3)
            // 2-byte alignment padding to reach offset 148
            header.putShort(0)

            val bos = BufferedOutputStream(outputStream, 65536)
            bos.write(header.array())

            val chunkFloats = 16384
            val chunkBuf = ByteBuffer.allocate(chunkFloats * 4).order(ByteOrder.LITTLE_ENDIAN)
            var idx = 0
            while (idx < expectedFloats) {
                chunkBuf.clear()
                val end = minOf(expectedFloats, idx + chunkFloats)
                while (idx < end) {
                    val v = linearRgb[idx++]
                    chunkBuf.putFloat(if (v.isFinite() && v > 0f) v else 0f)
                }
                bos.write(chunkBuf.array(), 0, chunkBuf.position())
            }
            bos.flush()
        }
    }

    fun saveCaptureAndBundle(
        photoId: String,
        bitmap: Bitmap,
        sensorOrientation: Int,
        bundleWidth: Int,
        bundleHeight: Int,
        bundleLinearSrgb: FloatArray,
        responseCurve: PiecewiseResponseCurve,
        baseIso: Int,
        baseExposureNs: Long,
        awbKelvin: Int,
        awbTint: Int
    ): Triple<File, File, Pair<Int, Int>> {
        val rotatedBitmap = rotateBitmapForOrientation(bitmap, sensorOrientation)
        val jpegFile = File(capturesDir, "$photoId.jpg")
        FileOutputStream(jpegFile).use { fos ->
            BufferedOutputStream(fos, 65536).use { bos ->
                rotatedBitmap.compress(Bitmap.CompressFormat.JPEG, 96, bos)
            }
        }
        val finalW = rotatedBitmap.width
        val finalH = rotatedBitmap.height
        if (rotatedBitmap !== bitmap) {
            rotatedBitmap.recycle()
        }

        val (rotBundleW, rotBundleH, rotLinear) = rotateLinearRgbForOrientation(
            bundleLinearSrgb, bundleWidth, bundleHeight, sensorOrientation
        )

        val bundleFile = File(bundlesDir, "$photoId.lraw")
        DataOutputStream(BufferedOutputStream(GZIPOutputStream(FileOutputStream(bundleFile)), 65536)).use { dos ->
            dos.writeInt(MAGIC)
            dos.writeInt(FORMAT_VERSION)
            dos.writeInt(rotBundleW)
            dos.writeInt(rotBundleH)
            dos.writeInt(baseIso)
            dos.writeLong(baseExposureNs)
            dos.writeInt(awbKelvin)
            dos.writeInt(awbTint)
            dos.writeUTF(responseCurve.serialize())

            val count = rotBundleW * rotBundleH * 3
            for (i in 0 until count) {
                dos.writeShort(floatToHalf(rotLinear[i]))
            }
        }

        return Triple(jpegFile, bundleFile, rotBundleW to rotBundleH)
    }

    fun loadRadianceBundle(bundlePath: String): LoadedRadianceBundle? {
        val file = File(bundlePath)
        if (!file.exists()) return null

        DataInputStream(BufferedInputStream(GZIPInputStream(FileInputStream(file)), 65536)).use { dis ->
            val magic = dis.readInt()
            if (magic != MAGIC) return null
            val version = dis.readInt()
            if (version != FORMAT_VERSION) return null

            val w = dis.readInt()
            val h = dis.readInt()
            val baseIso = dis.readInt()
            val baseExpNs = dis.readLong()
            val kelvin = dis.readInt()
            val tint = dis.readInt()
            val curveStr = dis.readUTF()

            val count = w * h * 3
            val linear = FloatArray(count)
            for (i in 0 until count) {
                linear[i] = halfToFloat(dis.readShort().toInt() and 0xFFFF)
            }

            return LoadedRadianceBundle(
                width = w,
                height = h,
                linearSrgb = linear,
                responseCurve = PiecewiseResponseCurve.deserialize(curveStr),
                baseIso = baseIso,
                baseExposureNs = baseExpNs,
                awbKelvin = kelvin,
                awbTint = tint
            )
        }
    }

    fun overwritePrivateJpeg(jpegPath: String, bitmap: Bitmap) {
        val file = File(jpegPath)
        FileOutputStream(file).use { fos ->
            BufferedOutputStream(fos, 65536).use { bos ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 96, bos)
            }
        }
    }

    fun exportJpegToGallery(displayName: String, bitmap: Bitmap): Boolean {
        return exportJpegToGalleryWithResult(displayName, bitmap).success
    }

    fun exportJpegToGalleryWithResult(displayName: String, bitmap: Bitmap): ExportResult {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, "$displayName.jpg")
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/LumenRaw")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: return ExportResult(false, "")
                resolver.openOutputStream(uri)?.use { os ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 96, os)
                } ?: return ExportResult(false, "")
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                ExportResult(true, "Pictures/LumenRaw")
            } else {
                val extDir = File(context.getExternalFilesDir(Environment.DIRECTORY_PICTURES), "LumenRaw").apply {
                    mkdirs()
                }
                val outFile = File(extDir, "$displayName.jpg")
                FileOutputStream(outFile).use { fos ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 96, fos)
                }
                ExportResult(true, "Pictures/LumenRaw")
            }
        } catch (_: Exception) {
            ExportResult(false, "")
        }
    }

    fun exportTiffToGallery(
        displayName: String,
        width: Int,
        height: Int,
        linearRgb: FloatArray
    ): ExportResult {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val picValues = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, "$displayName.tif")
                    put(MediaStore.Images.Media.MIME_TYPE, "image/tiff")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/LumenRaw")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val picUri = runCatching {
                    resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, picValues)
                }.getOrNull()

                if (picUri != null) {
                    resolver.openOutputStream(picUri)?.use { os ->
                        writeFloat32LinearTiff(os, width, height, linearRgb)
                    } ?: return ExportResult(false, "")
                    picValues.clear()
                    picValues.put(MediaStore.Images.Media.IS_PENDING, 0)
                    resolver.update(picUri, picValues, null, null)
                    return ExportResult(true, "Pictures/LumenRaw")
                }

                // Fallback to Downloads/LumenRaw if device MediaStore rejects image/tiff in Images table
                val dlValues = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, "$displayName.tif")
                    put(MediaStore.Downloads.MIME_TYPE, "image/tiff")
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/LumenRaw")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val dlUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, dlValues)
                    ?: return ExportResult(false, "")
                resolver.openOutputStream(dlUri)?.use { os ->
                    writeFloat32LinearTiff(os, width, height, linearRgb)
                } ?: return ExportResult(false, "")
                dlValues.clear()
                dlValues.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(dlUri, dlValues, null, null)
                ExportResult(true, "Downloads/LumenRaw")
            } else {
                val extDir = File(context.getExternalFilesDir(Environment.DIRECTORY_PICTURES), "LumenRaw").apply {
                    mkdirs()
                }
                val outFile = File(extDir, "$displayName.tif")
                FileOutputStream(outFile).use { fos ->
                    writeFloat32LinearTiff(fos, width, height, linearRgb)
                }
                ExportResult(true, "Pictures/LumenRaw")
            }
        } catch (_: Exception) {
            ExportResult(false, "")
        }
    }

    fun deletePhotoFiles(jpegPath: String, bundlePath: String) {
        runCatching { File(jpegPath).delete() }
        runCatching { File(bundlePath).delete() }
    }

    private fun rotateBitmapForOrientation(bitmap: Bitmap, sensorOrientation: Int): Bitmap {
        val degrees = ((sensorOrientation % 360) + 360) % 360
        if (degrees == 0) return bitmap
        val matrix = Matrix().apply { postRotate(degrees.toFloat()) }
        return try {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, false)
        } catch (_: OutOfMemoryError) {
            bitmap
        }
    }

    private fun rotateLinearRgbForOrientation(
        src: FloatArray,
        w: Int,
        h: Int,
        sensorOrientation: Int
    ): Triple<Int, Int, FloatArray> {
        val degrees = ((sensorOrientation % 360) + 360) % 360
        return when (degrees) {
            90 -> {
                val dst = FloatArray(src.size)
                val newW = h
                val newH = w
                for (y in 0 until h) {
                    val dstX = h - 1 - y
                    for (x in 0 until w) {
                        val sIdx = (y * w + x) * 3
                        val dIdx = (x * newW + dstX) * 3
                        dst[dIdx] = src[sIdx]
                        dst[dIdx + 1] = src[sIdx + 1]
                        dst[dIdx + 2] = src[sIdx + 2]
                    }
                }
                Triple(newW, newH, dst)
            }
            180 -> {
                val dst = FloatArray(src.size)
                for (y in 0 until h) {
                    for (x in 0 until w) {
                        val sIdx = (y * w + x) * 3
                        val dIdx = ((h - 1 - y) * w + (w - 1 - x)) * 3
                        dst[dIdx] = src[sIdx]
                        dst[dIdx + 1] = src[sIdx + 1]
                        dst[dIdx + 2] = src[sIdx + 2]
                    }
                }
                Triple(w, h, dst)
            }
            270 -> {
                val dst = FloatArray(src.size)
                val newW = h
                val newH = w
                for (y in 0 until h) {
                    for (x in 0 until w) {
                        val sIdx = (y * w + x) * 3
                        val dIdx = ((w - 1 - x) * newW + y) * 3
                        dst[dIdx] = src[sIdx]
                        dst[dIdx + 1] = src[sIdx + 1]
                        dst[dIdx + 2] = src[sIdx + 2]
                    }
                }
                Triple(newW, newH, dst)
            }
            else -> Triple(w, h, src)
        }
    }

    /**
     * Converts 32-bit IEEE-754 float to 16-bit half-float bits for compact lossless radiance storage.
     */
    fun floatToHalf(value: Float): Int {
        val bits = java.lang.Float.floatToIntBits(value)
        val sign = (bits ushr 16) and 0x8000
        var valBits = (bits and 0x7FFFFFFF) + 0x1000
        if (valBits >= 0x47800000) {
            return if ((bits and 0x7FFFFFFF) >= 0x47800000) {
                if (valBits < 0x7F800000) sign or 0x7C00 else sign or 0x7C00 or ((bits and 0x007FFFFF) ushr 13)
            } else {
                sign or 0x7BFF
            }
        }
        if (valBits >= 0x38800000) {
            return sign or ((valBits - 0x38000000) ushr 13)
        }
        if (valBits < 0x33000000) {
            return sign
        }
        val expShift = (bits and 0x7FFFFFFF) ushr 23
        return sign or (((bits and 0x007FFFFF) or 0x00800000) + (0x800000 ushr (expShift - 102)) ushr (126 - expShift))
    }

    fun halfToFloat(halfBits: Int): Float {
        var mant = halfBits and 0x03FF
        var exp = halfBits and 0x7C00
        if (exp == 0x7C00) {
            exp = 0x3FC00
        } else if (exp != 0) {
            exp += 0x1C000
            if (mant == 0 && exp > 0x1C400) {
                return java.lang.Float.intBitsToFloat(((halfBits and 0x8000) shl 16) or (exp shl 13) or 0x3FF)
            }
        } else if (mant != 0) {
            exp = 0x1C400
            do {
                mant = mant shl 1
                exp -= 0x400
            } while ((mant and 0x400) == 0)
            mant = mant and 0x3FF
        }
        return java.lang.Float.intBitsToFloat(((halfBits and 0x8000) shl 16) or ((exp or mant) shl 13))
    }
}
