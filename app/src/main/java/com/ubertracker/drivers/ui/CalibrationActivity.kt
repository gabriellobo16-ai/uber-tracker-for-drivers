package com.ubertracker.drivers.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.ubertracker.drivers.R
import com.ubertracker.drivers.data.SessionManager
import com.ubertracker.drivers.engine.OfferParser
import com.ubertracker.drivers.engine.ParsedOffer
import com.ubertracker.drivers.service.OfferOcrProcessor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/** Lets the driver line the reading area up with the offer card. Free, and works offline. */
class CalibrationActivity : ComponentActivity() {
    private lateinit var session: SessionManager
    private lateinit var view: CropBoxView
    private lateinit var result: TextView
    private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    private val pickImage = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) load(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_calibration)
        session = SessionManager.get(this)
        view = findViewById(R.id.crop_view)
        result = findViewById(R.id.calibration_result)
        show(sampleScreen())
        findViewById<Button>(R.id.btn_pick).setOnClickListener { pickImage.launch("image/*") }
        findViewById<Button>(R.id.btn_test).setOnClickListener { test() }
        findViewById<Button>(R.id.btn_save).setOnClickListener {
            session.setCrop(isLandscape(), view.crop)
            Toast.makeText(this, "Saved for ${if (isLandscape()) "landscape" else "portrait"}", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    override fun onDestroy() {
        recognizer.close()
        super.onDestroy()
    }

    private fun isLandscape() = view.bitmap!!.let { it.width > it.height }

    private fun show(b: Bitmap) {
        view.bitmap = b
        view.crop = session.crop(b.width > b.height)
        result.text = "Not tested yet."
    }

    private fun load(uri: Uri) {
        lifecycleScope.launch {
            val b = withContext(Dispatchers.IO) {
                runCatching {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    contentResolver.openInputStream(uri).use { BitmapFactory.decodeStream(it, null, bounds) }
                    var sample = 1
                    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 4000) sample *= 2
                    val options = BitmapFactory.Options().apply { inSampleSize = sample }
                    contentResolver.openInputStream(uri).use { BitmapFactory.decodeStream(it, null, options) }
                }.getOrNull()
            }
            if (b != null && b.width >= 32 && b.height >= 32) show(b)
            else result.text = "That image could not be opened."
        }
    }

    private fun test() {
        val b = view.bitmap ?: return
        val r = OfferOcrProcessor.cropRect(view.crop, b.width, b.height)
        result.text = "Reading…"
        recognizer.process(InputImage.fromBitmap(Bitmap.createBitmap(b, r.left, r.top, r.width(), r.height()), 0))
            .addOnSuccessListener { result.text = describe(OfferParser.parse(OfferOcrProcessor.inReadingOrder(it))) }
            .addOnFailureListener { result.text = "The text reader could not start. Close the app and try again." }
    }

    private fun describe(o: ParsedOffer): String {
        fun leg(miles: Double?, minutes: Double?) = String.format(Locale.US, "%s mi, %s min", miles ?: "?", minutes ?: "?")
        val values = "Fare: ${o.fare?.let { String.format(Locale.US, "$%.2f", it) } ?: "?"}\n" +
            "Pickup: ${leg(o.pickupMiles, o.pickupMinutes)}\nTrip: ${leg(o.tripMiles, o.tripMinutes)}"
        return if (o.isComplete) "Everything was read.\n$values"
        else "Missing: ${o.missing.joinToString(", ")}. Make the box larger.\n$values"
    }

    /** A plain stand-in at this screen's own shape, for trying the box before a real screenshot exists. */
    private fun sampleScreen(): Bitmap {
        val m = resources.displayMetrics
        val w = 1080
        val h = (1080f * m.heightPixels / m.widthPixels).toInt().coerceIn(500, 2600)
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        c.drawColor(Color.rgb(214, 220, 226))
        val card = h - minOf(h * 0.55f, 900f)
        c.drawRect(0f, card, w.toFloat(), h.toFloat(), Paint().apply { color = Color.WHITE })
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
        val step = (h - card) / 8
        listOf(
            "SAMPLE OFFER" to 0.45f, "$14.75" to 0.9f, "5 min (1.2 mi) away" to 0.45f, "Main St, Midtown" to 0.4f,
            "23 mins (9.4 mi) trip" to 0.45f, "Airport Blvd, Northside" to 0.4f,
        ).forEachIndexed { i, (text, size) ->
            p.textSize = step * size
            c.drawText(text, 60f, card + step * (i + 1), p)
        }
        return b
    }
}
