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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.sightline.core_ui.theme.Radius
import app.sightline.core_ui.theme.SightlineColors
import app.sightline.core_ui.theme.Space
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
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

/**
 * Clearance kept under the failure text so the "preview pending" badge cannot cover the reason.
 * The badge is two short lines plus its own padding, which is about 44 dp on a 1.0 font scale.
 */
private val FailureBottomInset = 56.dp

// region Pure preview policy (Android-free, executed by PreviewLoadPolicyTest)
//
// WHY THIS REGION IS FREE OF ANDROID TYPES: the two decisions that made the Develop screen show a
// blank rectangle - which scheme a photo address uses, and how far to subsample it - are ordinary
// arithmetic and string matching. Keeping them out of the decode means a JVM unit test can execute
// the real code (not a copy of it) on a build machine with no device and no Android SDK, which is
// the only way this class of bug stays fixed. The region is delimited so the test harness can lift
// these declarations verbatim out of this file.

/** The longest edge, in pixels, the preview is decoded to. */
internal const val TargetLongEdgePx = 1080

/**
 * The smallest target the sample-size maths accepts.
 *
 * WHY A FLOOR AND NOT A GUARD: a caller passing 0 (a half-initialised config, a future preview
 * size that was not set) would divide by zero in the ratio and, with a naive loop, never terminate.
 * Clamping to one pixel keeps the function total: it always returns a usable power of two.
 */
private const val MinTargetLongEdgePx = 1

private const val ContentScheme = "content://"
private const val FileScheme = "file://"

/**
 * How the bytes behind a photo address must be opened.
 *
 * WHY THIS IS A VALUE AND NOT AN `if` INSIDE THE DECODE: a `content://` URI is an opaque handle
 * into a `ContentProvider`. Its `path` is an identifier inside the provider, *not* a filesystem
 * path, so `File(uri.path)` opens nothing and returns null - which the UI draws as an empty box.
 * The scheme decision is the single point where that mistake can be made, so it is made once, in
 * one pure function, and tested for every scheme the app can actually be handed.
 */
enum class LoadStrategy {
    /** `content://`, a `MediaStore` row: must go through [ContentResolver.openInputStream]. */
    CONTENT,

    /** `file://`, the private master in `filesDir/originals`: must be opened as a file. */
    FILE,

    /** Anything else (`http://`, an empty string, a bare path): nothing this screen can open. */
    UNSUPPORTED,
}

/**
 * Chooses how [photoUri] should be opened.
 *
 * Case-insensitive because the scheme is defined that way and a hand-edited address or a provider
 * that upper-cases it must not silently fall through to [LoadStrategy.UNSUPPORTED]. A leading or
 * trailing space is not trimmed: an address with whitespace in it is broken, and quietly repairing
 * it here would hide the caller's bug.
 */
fun loadStrategyFor(photoUri: String): LoadStrategy = when {
    photoUri.startsWith(ContentScheme, ignoreCase = true) -> LoadStrategy.CONTENT
    photoUri.startsWith(FileScheme, ignoreCase = true) -> LoadStrategy.FILE
    else -> LoadStrategy.UNSUPPORTED
}

/**
 * The subsampling factor to decode a [width] x [height] photo with for a preview whose long edge
 * should be about [targetLongEdge] pixels.
 *
 * WHY THIS FORMULA: `BitmapFactory` honours only powers of two in practice, so the factor is the
 * smallest power of two that brings the long edge down to at most the target. That is the smallest
 * decode that still fills the preview - 4000 px down to 1080 subsamples by 4, giving 1000 px, which
 * is still more pixels than the preview box can show. The previous loop used the opposite rule (the
 * largest power of two that stayed *above* the target), so a 12 MP shot was decoded at 2000 px:
 * four times the pixels and memory for nothing visible.
 *
 * WHY THE GUARDS: a bounds decode that failed reports `outWidth = -1`, and a caller can pass 0 for
 * a target that was never set. Neither may reach a division or a loop that assumes a positive
 * number: a zero or negative source dimension returns 1 (nothing to subsample, and no divide by
 * zero), and the target is clamped to at least [MinTargetLongEdgePx]. The loop also refuses to
 * sample past the source itself, so the result can never be so large that the decoder is asked for
 * a zero-pixel image.
 */
fun sampleSizeFor(
    width: Int,
    height: Int,
    targetLongEdge: Int = TargetLongEdgePx,
): Int {
    if (width <= 0 || height <= 0) return 1
    val target = targetLongEdge.coerceAtLeast(MinTargetLongEdgePx)
    val longEdge = max(width, height)
    val ratio = longEdge.toDouble() / target.toDouble()
    var sample = 1
    while (sample.toLong() * 2L <= longEdge.toLong() && sample.toDouble() < ratio) {
        sample *= 2
    }
    return sample
}

// endregion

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
 * WHY THE PHOTO IS LOADED THROUGH [loadStrategyFor] AND NOT ONE HARD-WIRED PATH: the shell hands
 * this screen `galleryUri ?: uri`, so on a device where publishing worked the address is a
 * `content://media/...` row and on a device where it did not it is a `file://` path in app storage.
 * One of those two is not a file. Guessing wrong produces exactly the bug the user reported: the
 * editor opens, the sliders work, and the photo area is blank with no explanation.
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
    val preview by produceState<PreviewState>(
        initialValue = PreviewState.Loading,
        key1 = photoUri,
    ) {
        value = PreviewState.Loading
        value = withContext(Dispatchers.IO) { decodePreview(resolver, photoUri) }
    }

    Box(
        modifier = modifier
            .background(SightlineColors.InkElevated)
            .padding(Space.sm),
        contentAlignment = Alignment.Center,
    ) {
        when (val state = preview) {
            is PreviewState.Loaded -> PreviewBitmap(
                bitmap = state.bitmap,
                modifier = Modifier.fillMaxSize(),
            )

            is PreviewState.Loading -> PreviewMessage(
                text = LoadingText,
                modifier = Modifier.fillMaxWidth(),
            )

            is PreviewState.Failed -> PreviewFailure(
                state = state,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = FailureBottomInset),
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

/** One line of secondary text for the loading state. */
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
 * What the user sees when the photo could not be shown.
 *
 * WHY THIS EXISTS AT ALL: the first version of this screen drew nothing on failure. A blank
 * rectangle is indistinguishable from a layout bug, so the report that came back from the device was
 * "the preview is not showing" and named no cause. This state says what failed, in words, and
 * carries the address and - when the header was readable - the pixel dimensions, so the next report
 * from a real phone contains the facts needed to fix it. It is also the documented fallback for "the
 * preview cannot be shown at all": the dimensions and the address stand in for the picture.
 */
@Composable
private fun PreviewFailure(
    state: PreviewState.Failed,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(Space.xs),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = state.reason,
            style = MaterialTheme.typography.bodyMedium,
            color = SightlineColors.Amber,
            textAlign = TextAlign.Center,
        )
        if (state.sourceWidth > 0 && state.sourceHeight > 0) {
            Text(
                text = "${state.sourceWidth} x ${state.sourceHeight} px",
                style = MaterialTheme.typography.labelSmall,
                color = SightlineColors.TextSecondary,
                textAlign = TextAlign.Center,
            )
        }
        Text(
            text = state.address,
            style = MaterialTheme.typography.labelSmall,
            color = SightlineColors.TextDisabled,
            textAlign = TextAlign.Center,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
    }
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
private sealed interface PreviewState {
    data object Loading : PreviewState

    /** A decoded bitmap plus the dimensions of the file it came from, for the failure fallback. */
    class Loaded(
        val bitmap: Bitmap,
        val sourceWidth: Int,
        val sourceHeight: Int,
    ) : PreviewState

    /**
     * The photo could not be shown.
     *
     * @param reason the cause, in the form the screen shows: a short phrase plus the exception class
     *   name, for example "Could not open the photo: SecurityException". Never empty - an unknown
     *   cause is reported as such rather than as nothing.
     * @param address the photo address that was attempted, shown so a bug report identifies the URI.
     * @param sourceWidth the file's pixel width when the header could be read, else 0.
     * @param sourceHeight the file's pixel height when the header could be read, else 0.
     */
    class Failed(
        val reason: String,
        val address: String,
        val sourceWidth: Int = 0,
        val sourceHeight: Int = 0,
    ) : PreviewState
}

/**
 * Opens the stream behind [uri] using the strategy [loadStrategyFor] chose.
 *
 * A `content://` address goes through the [ContentResolver] because only the provider knows where
 * the bytes are. A `file://` address is opened as a file, which is both cheaper than a resolver
 * round trip and the only correct reading of the private master. Both throw [IOException] when the
 * bytes cannot be reached, so the caller has one failure path rather than two.
 */
@Throws(IOException::class)
private fun openPhotoStream(
    resolver: ContentResolver,
    uri: Uri,
    strategy: LoadStrategy,
): InputStream = when (strategy) {
    LoadStrategy.CONTENT ->
        resolver.openInputStream(uri)
            ?: throw IOException("ContentResolver returned no stream for ${uri.scheme}")

    LoadStrategy.FILE -> {
        val path = uri.path
        if (path.isNullOrEmpty()) throw IOException("file URI has no path")
        FileInputStream(File(path))
    }

    // Unreachable: decodePreview rejects UNSUPPORTED before it opens anything. Thrown rather than
    // silently returning an empty stream so a future caller that skips that check fails loudly.
    LoadStrategy.UNSUPPORTED -> throw IOException("unsupported photo address scheme")
}

/**
 * Decodes the photo at a preview-appropriate size, off the main thread.
 *
 * Two passes over the stream: the first reads only the header to learn the dimensions, the second
 * decodes with a power-of-two [BitmapFactory.Options.inSampleSize]. That is the standard way to
 * avoid the 48 MB allocation described on [TargetLongEdgePx] without loading the whole bitmap first
 * to find out how big it is.
 *
 * Every failure comes back as [PreviewState.Failed] carrying its cause and the address, and is
 * logged: an unreadable file and a missing read permission mean different things to whoever reads
 * the log (a corrupt file versus a permission bug in the host), and both must reach the screen
 * because a blank rectangle tells the user and the bug report nothing.
 */
private fun decodePreview(resolver: ContentResolver, photoUri: String): PreviewState {
    val uri = Uri.parse(photoUri)
    val strategy = loadStrategyFor(photoUri)
    if (strategy == LoadStrategy.UNSUPPORTED) {
        Log.w(TAG, "Unsupported photo address scheme: ${uri.scheme ?: "none"}")
        return PreviewState.Failed(
            reason = "Could not open the photo: unsupported address " +
                "(${uri.scheme ?: "no scheme"})",
            address = photoUri,
        )
    }

    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    try {
        openPhotoStream(resolver, uri, strategy).use { stream ->
            BitmapFactory.decodeStream(stream, null, bounds)
        }
    } catch (io: IOException) {
        return failure("Could not open the photo", io, photoUri)
    } catch (security: SecurityException) {
        return failure("Could not open the photo", security, photoUri)
    }

    val sourceWidth = bounds.outWidth
    val sourceHeight = bounds.outHeight
    if (sourceWidth <= 0 || sourceHeight <= 0) {
        // A zero or negative dimension is BitmapFactory's way of saying the bytes are not an image
        // it understands. There is nothing to retry and nothing to draw, so say so on screen.
        Log.w(TAG, "Photo has no readable dimensions: ${sourceWidth}x$sourceHeight for $photoUri")
        return PreviewState.Failed(
            reason = "Could not read the photo: the file is not an image it could read",
            address = photoUri,
        )
    }

    val decodeOptions = BitmapFactory.Options().apply {
        inSampleSize = sampleSizeFor(sourceWidth, sourceHeight)
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    return try {
        val bitmap = openPhotoStream(resolver, uri, strategy).use { stream ->
            BitmapFactory.decodeStream(stream, null, decodeOptions)
        }
        if (bitmap == null) {
            Log.w(
                TAG,
                "Second decode returned no bitmap for $photoUri at sample " +
                    "${decodeOptions.inSampleSize}",
            )
            PreviewState.Failed(
                reason = "Could not decode the photo: the decoder returned no image",
                address = photoUri,
                sourceWidth = sourceWidth,
                sourceHeight = sourceHeight,
            )
        } else {
            PreviewState.Loaded(
                bitmap = bitmap,
                sourceWidth = sourceWidth,
                sourceHeight = sourceHeight,
            )
        }
    } catch (io: IOException) {
        failure("Could not decode the photo", io, photoUri, sourceWidth, sourceHeight)
    } catch (security: SecurityException) {
        failure("Could not decode the photo", security, photoUri, sourceWidth, sourceHeight)
    }
}

/**
 * Builds the failed state for a thrown cause, naming the exception class on screen.
 *
 * WHY THE CLASS NAME AND NOT JUST A PHRASE: the user's report could only say "the preview is not
 * showing". A message that reads "Could not open the photo: SecurityException" tells the next
 * reader that the problem is permissions rather than pixels, which is the whole difference between
 * a five-minute fix and a week of guessing.
 */
private fun failure(
    headline: String,
    cause: Throwable,
    photoUri: String,
    sourceWidth: Int = 0,
    sourceHeight: Int = 0,
): PreviewState.Failed {
    val causeName = cause.javaClass.simpleName
    Log.w(TAG, "$headline ($causeName) for $photoUri", cause)
    return PreviewState.Failed(
        reason = "$headline: $causeName",
        address = photoUri,
        sourceWidth = sourceWidth,
        sourceHeight = sourceHeight,
    )
}
