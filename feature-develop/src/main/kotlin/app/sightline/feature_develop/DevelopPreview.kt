package app.sightline.feature_develop

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.sightline.core_ui.theme.Radius
import app.sightline.core_ui.theme.SightlineColors
import app.sightline.core_ui.theme.Space
import java.io.IOException
import kotlin.math.max
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val TAG = "DevelopPreview"

/** What TalkBack says about the photograph. It must not claim to show the edits. */
private const val PhotoDescription = "Captured photo. Your edits are not shown on it yet."

private const val PreviewPendingTitle = "Preview pending"
private const val PreviewPendingBody = "Edits are saved but not drawn on the photo yet."

/** Accessibility label for the pending affordance, which is deliberately not tappable. */
private const val PreviewPendingDescription =
    "Preview pending. Your edits are not rendered live yet, so the photo shows the original."

private const val LoadingText = "Loading photo"
private const val FailedText = "This photo could not be opened"

/**
 * The longest edge, in pixels, the preview is decoded to.
 *
 * WHY NOT FULL RESOLUTION: a 12 MP capture is 4000x3000 at 48 MB decoded. Decoding that to show it
 * in a preview box roughly 400 dp wide wastes tens of megabytes and, on a low-heap device, is how
 * photo editors get killed by the system right after the user takes a picture. 1080 px on the long
 * edge is more than the preview can display, so nothing visible is lost. The export path decodes
 * the original at full resolution separately; this bitmap is display only.
 */
private const val TargetLongEdgePx = 1080

/**
 * The develop screen's preview area.
 *
 * IT DOES NOT SHOW THE EDITS. This is the honest state of the app: the GL pipeline
 * (`app.sightline.render.graph`) is written but not yet executable on device, so there is nothing to
 * apply a recipe with. Drawing the original photo and letting the sliders move would be a lie the
 * user can see - "I dragged exposure and nothing happened" - so the panel carries a permanent,
 * disabled-looking "preview pending" affordance that says so in words, and the photo's own
 * accessibility description says so too. When the render graph lands, the bitmap produced here is
 * replaced by the graph's output and this badge, and the KDoc paragraph above, are deleted together.
 *
 * WHY THE URI ARRIVES AS A [String] AND NOT A [Uri]: Compose decides whether it may skip a
 * composable by comparing its parameters, and it can only do that for types it knows to be
 * immutable. `Uri` is a plain Java class with no such promise, so a `Uri` parameter makes this
 * composable unskippable - it would re-run on every slider frame, alongside the rest of the screen.
 * `String` is known immutable, so the image area is skipped entirely while a finger is on a slider,
 * which is the whole point of keeping the decode and the sliders in separate composables. The screen
 * converts the `Uri` once, in a `remember`.
 *
 * @param photoUri the captured photo, as produced by the camera module.
 * @param modifier applied to the root box. The caller gives it the space between the top bar and
 *   the slider panel.
 */
@Composable
fun DevelopPreview(
    photoUri: String,
    modifier: Modifier = Modifier,
) {
    val resolver = LocalContext.current.contentResolver

    // Keyed on the URI, so a different photo decodes once and a recomposition for any other reason
    // decodes nothing. The decode runs off the main thread because it is file I/O plus a JPEG
    // decode: doing it inline would drop frames on the very first frame of the screen.
    val preview by produceState<PreviewImage>(initialValue = PreviewImage.Loading, key1 = photoUri) {
        value = PreviewImage.Loading
        value = withContext(Dispatchers.IO) { decodePreview(resolver, photoUri) }
    }

    Box(
        modifier = modifier
            .background(SightlineColors.InkElevated)
            .padding(Space.sm),
        contentAlignment = Alignment.Center,
    ) {
        when (val image = preview) {
            is PreviewImage.Ready -> PreviewBitmap(
                bitmap = image.bitmap,
                modifier = Modifier.fillMaxSize(),
            )

            is PreviewImage.Loading -> PreviewMessage(
                text = LoadingText,
                modifier = Modifier.fillMaxWidth(),
            )

            is PreviewImage.Failed -> PreviewMessage(
                text = FailedText,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        PreviewPendingBadge(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = Space.sm),
        )
    }
}

/** The decoded photo, fitted inside the available box without cropping it. */
@Composable
private fun PreviewBitmap(
    bitmap: Bitmap,
    modifier: Modifier = Modifier,
) {
    val imageBitmap = remember(bitmap) { bitmap.asImageBitmap() }
    Image(
        bitmap = imageBitmap,
        contentDescription = PhotoDescription,
        contentScale = ContentScale.Fit,
        modifier = modifier,
    )
}

/** One line of secondary text for the loading and failure states. */
@Composable
private fun PreviewMessage(
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = SightlineColors.TextSecondary,
        textAlign = TextAlign.Center,
        modifier = modifier,
    )
}

/**
 * The "preview pending" affordance.
 *
 * WHY A BADGE AND NOT A SILENT PHOTO: a slider that moves and changes nothing is indistinguishable
 * from a bug, and the user would reasonably conclude the app is broken rather than unfinished. The
 * badge is styled like a control and reports `disabled()` semantics, following the scan-slot
 * precedent on the viewfinder: an affordance that admits it is inert is honest, one that pretends
 * is not. It is not `clickable`, so a tap does nothing and TalkBack announces it as disabled.
 */
@Composable
private fun PreviewPendingBadge(modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(Radius.md)
    Column(
        modifier = modifier
            .widthIn(max = 280.dp)
            .clip(shape)
            .background(SightlineColors.Surface.copy(alpha = 0.92f))
            .border(width = 1.dp, color = SightlineColors.Hairline, shape = shape)
            .semantics {
                contentDescription = PreviewPendingDescription
                disabled()
            }
            .padding(horizontal = Space.md, vertical = Space.sm),
        verticalArrangement = Arrangement.spacedBy(Space.xs),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = PreviewPendingTitle,
            style = MaterialTheme.typography.labelSmall,
            color = SightlineColors.AmberDim,
            maxLines = 1,
        )
        Text(
            text = PreviewPendingBody,
            style = MaterialTheme.typography.labelSmall,
            color = SightlineColors.TextSecondary,
            textAlign = TextAlign.Center,
        )
    }
}

/**
 * What the preview area is showing.
 *
 * A three-state value rather than a nullable bitmap plus a boolean: "still decoding" and "could not
 * decode" are different things to the user, and collapsing them into `null` would leave a failed
 * photo looking like a slow one forever.
 */
private sealed interface PreviewImage {
    object Loading : PreviewImage

    class Ready(val bitmap: Bitmap) : PreviewImage

    object Failed : PreviewImage
}

/**
 * Decodes the photo at a preview-appropriate size, off the main thread.
 *
 * Two passes over the stream: the first reads only the header to learn the dimensions, the second
 * decodes with a power-of-two [BitmapFactory.Options.inSampleSize]. That is the standard way to
 * avoid the 48 MB allocation described on [TargetLongEdgePx] without loading the whole bitmap first
 * to find out how big it is.
 *
 * Failures are reported, not swallowed: an unreadable file and a missing read permission both come
 * back as [PreviewImage.Failed], which the caller draws as a message. Both are logged because they
 * mean different things to whoever reads the log - a corrupt file versus a permission bug in the
 * host.
 */
private fun decodePreview(resolver: ContentResolver, photoUri: String): PreviewImage {
    val uri = Uri.parse(photoUri)
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    try {
        resolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, bounds)
        }
    } catch (io: IOException) {
        Log.w(TAG, "Could not read the header of the captured photo", io)
        return PreviewImage.Failed
    } catch (security: SecurityException) {
        Log.w(TAG, "No permission to read the captured photo", security)
        return PreviewImage.Failed
    }

    val width = bounds.outWidth
    val height = bounds.outHeight
    if (width <= 0 || height <= 0) {
        // A zero or negative dimension is BitmapFactory's way of saying the bytes are not an image
        // it understands. There is nothing to retry and nothing to draw.
        Log.w(TAG, "Captured photo has no readable dimensions: ${width}x$height")
        return PreviewImage.Failed
    }

    val decodeOptions = BitmapFactory.Options().apply {
        inSampleSize = sampleSizeFor(width, height)
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    return try {
        val bitmap = resolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, decodeOptions)
        }
        if (bitmap == null) {
            Log.w(TAG, "Second decode of the captured photo returned no bitmap")
            PreviewImage.Failed
        } else {
            PreviewImage.Ready(bitmap)
        }
    } catch (io: IOException) {
        Log.w(TAG, "Could not decode the captured photo", io)
        PreviewImage.Failed
    } catch (security: SecurityException) {
        Log.w(TAG, "No permission to read the captured photo", security)
        PreviewImage.Failed
    }
}

/**
 * The largest power of two that still leaves the long edge at or above [TargetLongEdgePx].
 *
 * `inSampleSize` only takes powers of two in practice (other values are rounded down by the
 * decoder on most devices), so this counts up rather than computing a ratio. The loop is bounded by
 * the image size and terminates: each step doubles the divisor.
 */
private fun sampleSizeFor(width: Int, height: Int): Int {
    var sample = 1
    while (max(width, height) / (sample * 2) >= TargetLongEdgePx) {
        sample *= 2
    }
    return sample
}
