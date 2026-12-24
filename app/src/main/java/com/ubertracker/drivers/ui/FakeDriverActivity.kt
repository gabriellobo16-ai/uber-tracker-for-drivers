package com.ubertracker.drivers.ui
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.widget.TextView
class FakeDriverActivity : Activity() {
    private lateinit var t: TextView
    override fun onCreate(b: Bundle?) { super.onCreate(b); t = TextView(this).apply { textSize = 22f; setTextColor(Color.BLACK); setBackgroundColor(Color.rgb(225,230,235)); gravity = Gravity.BOTTOM; setPadding(60,60,60,200) }; setContentView(t); show(intent) }
    override fun onNewIntent(i: Intent) { super.onNewIntent(i); show(i) }
    private fun show(i: Intent) { t.text = String(i.getStringExtra("t").orEmpty().chunked(2).map { it.toInt(16).toByte() }.toByteArray()).replace("|", "\n"); android.util.Log.i("RT", "SCREEN ${t.text.toString().replace(10.toChar(), 47.toChar())}"); t.post { t.postOnAnimation { android.util.Log.i("RT", "drawn") } } }
}
