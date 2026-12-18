package app.sightline.camera.probe

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import app.sightline.core_ui.theme.SightlineColors
import app.sightline.core_ui.theme.Space

/**
 * P0 deliverable: what this phone's cameras can actually do.
 *
 * This screen is temporary. It exists so the device truth table is collected by
 * running the app, not by guessing from a spec sheet. It is replaced by the real
 * viewfinder in P1.
 */
@Composable
fun ProbeScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val report = remember { CameraProbe.probe(context) }
    val json = remember(report) { report.toJsonString() }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(SightlineColors.Ink)
            .safeDrawingPadding()
            .padding(Space.lg),
    ) {
        Text(
            text = "Device capability probe",
            style = MaterialTheme.typography.headlineMedium,
            color = SightlineColors.TextPrimary,
        )
        Text(
            text = "${report.device.manufacturer} ${report.device.model}  ·  API ${report.device.sdkInt}  ·  ${report.lenses.size} lens(es)",
            style = MaterialTheme.typography.bodyMedium,
            color = SightlineColors.TextSecondary,
            modifier = Modifier.padding(top = Space.xs),
        )

        LazyColumn(
            modifier = Modifier.weight(1f).padding(top = Space.lg),
            verticalArrangement = Arrangement.spacedBy(Space.md),
        ) {
            items(report.lenses) { lens -> LensCard(lens) }
        }

        Row(
            modifier = Modifier.fillMaxWidth().padding(top = Space.md),
            horizontalArrangement = Arrangement.spacedBy(Space.md),
        ) {
            Button(
                onClick = {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("sightline-probe", json))
                },
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.buttonColors(containerColor = SightlineColors.Amber),
            ) { Text("Copy JSON") }

            OutlinedButton(
                onClick = {
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, json)
                    }
                    context.startActivity(Intent.createChooser(intent, "Share probe"))
                },
                modifier = Modifier.weight(1f),
            ) { Text("Share") }
        }
    }
}

@Composable
private fun LensCard(lens: LensCapabilities) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = SightlineColors.Surface,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(Space.lg), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
            Text(
                text = lens.summaryLine(),
                style = MaterialTheme.typography.titleMedium,
                color = SightlineColors.TextPrimary,
            )
            CapabilityRow("RAW / DNG", lens.supportsRaw)
            CapabilityRow("Manual sensor", lens.manualControlsHonest)
            CapabilityRow("Flash", lens.flashAvailable)
            InfoRow("ISO", if (lens.isoMin != null) "${lens.isoMin} – ${lens.isoMax}" else "not reported")
            InfoRow(
                "Shutter",
                if (lens.exposureMinNs != null) {
                    "${formatShutter(lens.exposureMinNs)} – ${formatShutter(lens.exposureMaxNs ?: lens.exposureMinNs)}"
                } else "not reported",
            )
            InfoRow("Max zoom", lens.maxZoomRatio?.let { String.format("%.1f×", it) } ?: "not reported")
            InfoRow("Focal", lens.focalLengthsMm?.joinToString(" / ") { String.format("%.2f", it) } ?: "not reported")
            InfoRow("Sensor rotation", "${lens.sensorOrientation}°")
        }
    }
}

@Composable
private fun CapabilityRow(label: String, supported: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = SightlineColors.TextSecondary,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = if (supported) "yes" else "no",
            style = MaterialTheme.typography.labelSmall,
            color = if (supported) SightlineColors.Armed else SightlineColors.TextDisabled,
        )
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = SightlineColors.TextSecondary,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
            color = SightlineColors.TextPrimary,
        )
    }
}

private fun formatShutter(nanos: Long): String = when {
    nanos <= 0L -> "n/a"
    nanos < 1_000_000_000L -> "1/${Math.round(1_000_000_000.0 / nanos)}"
    else -> String.format("%.1fs", nanos / 1_000_000_000.0)
}
