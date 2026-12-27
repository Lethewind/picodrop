package dev.lethewind.picodrop

import android.content.ActivityNotFoundException
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

/** The spatial panel and the standard activity need not share an ActivityResultRegistry. */
class PickActivity : ComponentActivity() {
    private val station get() = (application as DropApp).station
    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) {
            finish()
        } else {
            // Keep the transient read grant until the stream has been fully copied.
            station.send(uri).invokeOnCompletion { runOnUiThread { finish() } }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return
        try {
            picker.launch(arrayOf("*/*"))
        } catch (_: ActivityNotFoundException) {
            station.notice("设备上没有文件选择器")
            finish()
        }
    }
}
