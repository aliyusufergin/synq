package dev.synq.app

import android.app.Activity
import android.os.Bundle
import android.widget.TextView

/** Placeholder screen until pairing exists (route item 2). */
class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(TextView(this).apply {
            text = "synq"
            textSize = 24f
            setPadding(48, 48, 48, 48)
        })
    }
}
