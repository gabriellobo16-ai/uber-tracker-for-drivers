package com.ubertracker.drivers.service

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Display
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.ubertracker.drivers.data.CropFractions
import com.ubertracker.drivers.engine.FrameDeduper
import com.ubertracker.drivers.engine.LineAssembler
import com.ubertracker.drivers.engine.TextLine
import kotlin.math.max
import kotlin.math.min

/**
 * Screen -> cropped frame -> text. Frames live only in memory and are discarded after reading.
 * The projection itself belongs to the service; this class owns everything built on top of it.
 */
class OfferOcrProcessor(
    private val context: Context,
    private val crop: (landscape: Boolean) -> CropFractions,
    /** Where our own overlay is, so its dollar amounts are never read as an offer. */
    private val overlayRect: () -> Rect?,
    private val wantsAnotherRead: () -> Boolean,
    /** Both callbacks run on the main thread. */
    private val onText: (String) -> Unit,
    private val onBlocked: (Boolean) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val deduper = FrameDeduper()

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null

    // Touched only on the capture thread.
    private var latest: Image? = null
    private var frame: Bitmap? = null
    private var blankFrames = 0
    @Volatile private var lastText = ""

    @Volatile private var busy = false
    @Volatile private var released = false
    @Volatile var paused = false

    private data class Size(val width: Int, val height: Int, val dpi: Int, val scale: Float)

    /** Call once per projection, after the projection callback is registered. */
    fun start(projection: MediaProjection) {
        val t = HandlerThread("offer-ocr").also { it.start() }
        val h = Handler(t.looper)
        thread = t
        handler = h
        val size = captureSize()
        val r = newReader(size, h)
        reader = r
        display = projection.createVirtualDisplay(
            "offer-reader", size.width, size.height, size.dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, h,
        )
        h.postDelayed(tick, TICK_MS)
    }

    /** Rotation or unfolding. A projection allows one virtual display, so resize it in place. */
    fun onScreenChanged() {
        val h = handler ?: return
        h.post {
            if (released) return@post
            val size = captureSize()
            val old = reader
            if (old != null && old.width == size.width && old.height == size.height) return@post
            dropLatest()
            val r = newReader(size, h)
            reader = r
            display?.resize(size.width, size.height, size.dpi)
            display?.surface = r.surface
            old?.close()
            deduper.reset()
        }
    }

    fun release() {
        if (released) return
        released = true
        val h = handler
        if (h == null) {
            recognizer.close()
            return
        }
        h.removeCallbacks(tick)
        display?.release()
        display = null
        h.post {
            dropLatest()
            reader?.close()
            reader = null
            frame?.recycle()
            frame = null
            recognizer.close()
            thread?.quitSafely()
        }
    }

    @SuppressLint("WrongConstant") // RGBA_8888 is what a virtual display produces.
    private fun newReader(size: Size, h: Handler): ImageReader =
        ImageReader.newInstance(size.width, size.height, PixelFormat.RGBA_8888, 3).apply {
            // Always keep the newest frame. A still screen sends no more frames, so skipping one here
            // for throttling could lose the offer card completely.
            setOnImageAvailableListener({ source ->
                if (!released) runCatching { source.acquireLatestImage() }.getOrNull()?.let {
                    dropLatest()
                    latest = it
                }
            }, h)
        }

    private fun dropLatest() {
        latest?.close()
        latest = null
    }

    private val tick = object : Runnable {
        override fun run() {
            if (released) return
            if (!paused && !busy) runCatching { readLatest() }
            handler?.postDelayed(this, TICK_MS)
        }
    }

    private fun readLatest() {
        val image = latest
        if (image == null) {
            repeatLastText()
            return
        }
        val cropped = try {
            cropFrame(image)
        } finally {
            dropLatest()
        }
        val luma = luma(cropped)
        if (FrameDeduper.isBlank(luma)) {
            blankFrames++
            if (blankFrames == BLANK_LIMIT) main.post { if (!released) onBlocked(true) }
            cropped.recycle()
            return
        }
        if (blankFrames >= BLANK_LIMIT) main.post { if (!released) onBlocked(false) }
        blankFrames = 0
        if (!deduper.isNew(luma)) {
            cropped.recycle()
            repeatLastText()
            return
        }
        busy = true
        val t0 = System.currentTimeMillis()
        android.util.Log.i("UICHK", "ocr start ${cropped.width}x${cropped.height}")
        recognizer.process(InputImage.fromBitmap(cropped, 0))
            .addOnSuccessListener { text ->
                lastText = inReadingOrder(text)
                android.util.Log.i("UICHK", "ocr ${System.currentTimeMillis() - t0}ms paused=$paused: ${lastText.replace('\n', '|').take(200)}")
                if (!released && !paused) onText(lastText)
            }
            .addOnCompleteListener {
                cropped.recycle()
                busy = false
            }
    }

    /** An unchanged screen reads the same, so confirm the earlier reading without running OCR again. */
    private fun repeatLastText() {
        if (lastText.isNotEmpty() && wantsAnotherRead()) main.post { if (!released) onText(lastText) }
    }

    private fun cropFrame(image: Image): Bitmap {
        val plane = image.planes[0]
        val paddedWidth = plane.rowStride / plane.pixelStride
        var full = frame
        if (full == null || full.width != paddedWidth || full.height != image.height) {
            full?.recycle()
            full = Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888)
            frame = full
        }
        full!!.copyPixelsFromBuffer(plane.buffer)

        val area = cropRect(crop(image.width > image.height), image.width, image.height)
        val out = Bitmap.createBitmap(area.width(), area.height(), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawBitmap(full, area, Rect(0, 0, area.width(), area.height()), null)
        overlayRect()?.let { hud ->
            val s = captureSize().scale
            canvas.drawRect(
                hud.left * s - area.left, hud.top * s - area.top,
                hud.right * s - area.left, hud.bottom * s - area.top, maskPaint,
            )
        }
        return out
    }

    private val maskPaint = Paint().apply { color = Color.BLACK }

    private fun luma(b: Bitmap): IntArray {
        val pixels = IntArray(b.width * b.height)
        b.getPixels(pixels, 0, b.width, 0, 0, b.width, b.height)
        val sum = LongArray(GRID * GRID)
        val count = IntArray(GRID * GRID)
        for (y in 0 until b.height step 3) {
            val row = y * GRID / b.height * GRID
            for (x in 0 until b.width step 3) {
                val p = pixels[y * b.width + x]
                val cell = row + x * GRID / b.width
                sum[cell] += ((p shr 16 and 0xFF) * 3 + (p shr 8 and 0xFF) * 6 + (p and 0xFF)) / 10
                count[cell]++
            }
        }
        return IntArray(sum.size) { if (count[it] == 0) 0 else (sum[it] / count[it]).toInt() }
    }

    @Suppress("DEPRECATION") // getRealMetrics is the one call that works from a service on every version.
    private fun captureSize(): Size {
        val m = DisplayMetrics()
        context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(m)
        val scale = min(1f, MAX_SHORT_SIDE / min(m.widthPixels, m.heightPixels).toFloat())
        return Size(
            max(1, (m.widthPixels * scale).toInt()), max(1, (m.heightPixels * scale).toInt()),
            max(1, (m.densityDpi * scale).toInt()), scale,
        )
    }

    companion object {
        /** 400 ms is 2.5 frames per second. */
        private const val TICK_MS = 400L
        private const val MAX_SHORT_SIDE = 1080f
        private const val GRID = 48
        private const val BLANK_LIMIT = 6

        fun cropRect(c: CropFractions, width: Int, height: Int): Rect {
            val left = (c.left * width).toInt().coerceIn(0, width - 1)
            val top = (c.top * height).toInt().coerceIn(0, height - 1)
            // ML Kit rejects images smaller than 32 pixels on a side.
            val right = (c.right * width).toInt().coerceIn(min(width, left + 32), width)
            val bottom = (c.bottom * height).toInt().coerceIn(min(height, top + 32), height)
            return Rect(left, top, right, bottom)
        }

        fun inReadingOrder(text: Text): String = LineAssembler.assemble(
            text.textBlocks.flatMap { it.lines }.mapNotNull { line ->
                line.boundingBox?.let { TextLine(line.text, it.left, it.top, it.bottom) }
            },
        )
    }
}
