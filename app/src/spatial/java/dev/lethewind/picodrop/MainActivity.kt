package dev.lethewind.picodrop

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.pico.spatial.ui.foundation.dsl.DefaultWindowContainer
import com.pico.spatial.ui.foundation.dsl.launch
import com.pico.spatial.ui.platform.stub.SpatialLaunchActivity

class SpatialApp : DropApp() {
    override fun onCreate() {
        super.onCreate()
        launch {
            DefaultWindowContainer {
                AndroidView(
                    factory = { DropWindow(it) },
                    modifier = Modifier.windowConstraints(minWidth = 720.dp, minHeight = 480.dp).fillMaxSize()
                )
            }
        }
    }
}

class MainActivity : SpatialLaunchActivity()
