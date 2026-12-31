package com.videomirror.phone

import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.ListView
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.concurrent.thread

/** What the app does with the camera, and the licenses of the software in it. */
class AboutActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_about)
        val page = findViewById<ListView>(R.id.page)
        ViewCompat.setOnApplyWindowInsetsListener(page) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        val header = layoutInflater.inflate(R.layout.header_about, page, false) as ViewGroup
        header.findViewById<View>(R.id.back).setOnClickListener { finish() }
        header.findViewById<TextView>(R.id.version).text = getString(R.string.about_version, BuildConfig.VERSION_NAME)
        page.addHeaderView(header, null, false)
        val rows = ArrayAdapter<String>(this, R.layout.row_license)
        page.adapter = rows
        // There are thousands of paragraphs, so they're read in the background and shown as a list.
        thread {
            val text = resources.openRawResource(com.videomirror.shared.R.raw.licenses).bufferedReader().use { it.readText() }
            val paragraphs = text.split(Regex("\n\\s*\n")).map(String::trim).filter(String::isNotEmpty)
            runOnUiThread { if (!isDestroyed) rows.addAll(paragraphs) }
        }
    }
}
