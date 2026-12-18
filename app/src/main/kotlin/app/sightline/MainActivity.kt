package app.sightline

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import app.sightline.camera.probe.ProbeScreen
import app.sightline.core_ui.theme.SightlineColors
import app.sightline.core_ui.theme.SightlineTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            SightlineTheme {
                Box(modifier = Modifier.fillMaxSize().background(SightlineColors.Ink)) {
                    ProbeScreen()
                }
            }
        }
    }
}
