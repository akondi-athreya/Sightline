package app.sightline.feature_camera

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.sightline.trace.Trace
import app.sightline.core_ui.theme.MinTouchTarget
import app.sightline.core_ui.theme.Radius
import app.sightline.core_ui.theme.SightlineColors
import app.sightline.core_ui.theme.Space

/**
 * Walks a (possibly wrapped) Context up to its hosting Activity.
 *
 * Compose hands composables a Context that is often a ContextThemeWrapper or a
 * ContextWrapper created by the host, so a plain cast to Activity fails on real devices even though
 * it works in a bare test harness. Returning null rather than throwing keeps the caller in control:
 * every use of this helper has a defined behaviour for "no Activity".
 */
internal fun Context.findActivity(): Activity? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return if (current is Activity) current else null
}

/** True when the CAMERA permission is currently granted. */
internal fun Context.hasCameraPermission(): Boolean =
    ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
        PackageManager.PERMISSION_GRANTED

/**
 * Camera permission state plus the two actions the UI can take about it.
 *
 * Why a state holder and not just a Boolean: the interesting question is never "is it granted" but
 * "what may I do now". After one refusal the answer is "explain, then let them try again"; after a
 * permanent refusal it is "there is no dialog left, send them to Settings". Collapsing those into a
 * single Boolean is what produces apps that re-prompt forever. The mapping itself lives in
 * [PermissionRequestPolicy], which is pure and therefore testable.
 *
 * Why [Stable] is a truthful claim here: every publicly readable property is either a constant or
 * backed by snapshot state - including [launchRequest], which is a `mutableStateOf` rather than a
 * plain field precisely so that Compose can observe it.
 *
 * @param context used to read the current grant and to launch the Settings page.
 * @param requestedOnce the "the system dialog has been shown" flag. It is injected rather than
 *   owned so the caller can back it with `rememberSaveable`: the flag has to outlive this object,
 *   because the screen that creates the object is disposed whenever the user looks at another
 *   destination in the shell.
 */
@Stable
class CameraPermissionState internal constructor(
    private val context: Context,
    private val requestedOnce: MutableState<Boolean>,
) {

    /** True once CAMERA is granted. */
    var isGranted by mutableStateOf(context.hasCameraPermission())
        private set

    /**
     * True once the system dialog has been shown at least once.
     *
     * Why this outlives the screen: it is the only thing standing between the user and an
     * unprompted permission dialog every time the viewfinder is re-entered. See
     * [PermissionRequestPolicy.shouldAutoRequest].
     */
    val hasRequestedOnce: Boolean get() = requestedOnce.value

    /**
     * True when the user has refused and the system still permits another prompt.
     * This is the "explain, offer Try again" case.
     */
    var isDeniedOnce by mutableStateOf(false)
        private set

    /**
     * True when the user has refused and the system will no longer show a dialog
     * (`shouldShowRequestPermissionRationale` is false after a refusal).
     * The only remaining route is the app's settings page.
     */
    var isPermanentlyDenied by mutableStateOf(false)
        private set

    /**
     * True when the settings intent could not be launched because no activity on the device
     * handles it. Surfaced to the user as manual instructions rather than swallowed.
     */
    var settingsLaunchFailed by mutableStateOf(false)
        private set

    /**
     * Set by [rememberCameraPermissionState] to the registered launcher.
     *
     * It is a nullable property rather than a constructor parameter because the launcher's own
     * result callback needs this object to already exist. It is assigned from a DisposableEffect,
     * never from the composition body, and it is snapshot-backed so that [isLauncherReady] is
     * observable: the automatic ask is keyed on it.
     */
    internal var launchRequest by mutableStateOf<(() -> Unit)?>(null)

    /** True once a request can actually be shown, i.e. once the launcher is registered. */
    internal val isLauncherReady: Boolean get() = launchRequest != null

    /**
     * Shows the system dialog.
     *
     * The "already asked" flag is set only on the path that actually launches the dialog. Setting
     * it first, as this used to, meant a request made before the launcher was registered was
     * swallowed: no dialog appeared, no retry was possible because the flag said one had been
     * shown, and [refresh] then reported "denied once" - so a first-time user was offered
     * "Try again" for a prompt they had never seen.
     */
    fun requestPermission() {
        val launch = launchRequest
        if (launch == null) {
            // Nothing was shown, so nothing is recorded; the caller asks again once it can.
            Trace.warn(
                Trace.AREA_UI,
                "permission.request-dropped",
                "the launcher is not registered yet, so no dialog was shown",
            )
            refresh()
            return
        }
        Trace.info(Trace.AREA_UI, "permission.requested")
        requestedOnce.value = true
        launch()
    }

    /**
     * Opens this app's detail page in system Settings, where the camera toggle lives.
     *
     * The intent is wrapped in runCatching because a device with the Settings app stripped (some
     * heavily customised builds, work profiles) throws ActivityNotFoundException, and a permission
     * screen that crashes is worse than one that tells the user to do it by hand.
     */
    fun openAppSettings() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
            // The context may not be an Activity (a themed wrapper is not one), and starting an
            // activity from a non-Activity context requires its own task.
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val opened = runCatching { context.startActivity(intent) }.isSuccess
        settingsLaunchFailed = !opened
        if (!opened) {
            // A device whose Settings app is stripped: the escape hatch is gone, and only the trace
            // can say so. The user sees a panel that offers a button that does nothing.
            Trace.warn(
                Trace.AREA_UI,
                "permission.settings-unavailable",
                "no activity handled ACTION_APPLICATION_DETAILS_SETTINGS",
            )
        }
    }

    /** Re-reads the permission and the system's willingness to ask again. */
    fun refresh() {
        val granted = context.hasCameraPermission()
        isGranted = granted
        // Without an Activity the system cannot be asked anything. Assume the dialog is still
        // available so the UI offers "Try again" rather than sending the user to Settings.
        val activity = context.findActivity()
        val shouldShowRationale = if (activity == null) {
            true
        } else {
            ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.CAMERA)
        }
        when (
            PermissionRequestPolicy.status(
                isGranted = granted,
                hasRequestedOnce = hasRequestedOnce,
                shouldShowRationale = shouldShowRationale,
            )
        ) {
            CameraPermissionStatus.Granted -> {
                isDeniedOnce = false
                isPermanentlyDenied = false
                settingsLaunchFailed = false
            }
            CameraPermissionStatus.NotYetAsked -> {
                isDeniedOnce = false
                isPermanentlyDenied = false
            }
            CameraPermissionStatus.DeniedRefusable -> {
                isDeniedOnce = true
                isPermanentlyDenied = false
            }
            CameraPermissionStatus.DeniedPermanent -> {
                // Not also "denied once": that flag means "refused, but the system still offers the
                // dialog" (see its KDoc), so setting both would report one refusal as two
                // contradictory states and the panel would have two actions to choose between.
                isDeniedOnce = false
                isPermanentlyDenied = true
            }
        }
    }

    /** Called by the launcher callback with the user's answer. */
    internal fun onPermissionResult(granted: Boolean) {
        // The answer to the dialog is the first thing a developer asks about a camera that will not
        // start, and it is not visible anywhere else in the app.
        Trace.info(
            Trace.AREA_UI,
            "permission.result",
            "granted=" + granted,
        )
        requestedOnce.value = true
        if (granted) {
            isGranted = true
            isDeniedOnce = false
            isPermanentlyDenied = false
            settingsLaunchFailed = false
            return
        }
        refresh()
        Trace.warn(
            Trace.AREA_UI,
            "permission.denied",
            "refusable=" + isDeniedOnce + " permanent=" + isPermanentlyDenied,
        )
    }
}

/**
 * Creates a [CameraPermissionState] wired to `ActivityResultContracts.RequestPermission()`.
 *
 * Behaviour:
 * - On first entry, if the permission is missing, the system dialog is requested exactly once.
 * - The permission is re-read on every ON_RESUME, which is what makes the "Open settings" escape
 *   work: the user comes back from Settings, the observer fires, and the camera starts.
 * - The dialog is never re-requested automatically after a refusal. The user has to tap again.
 * - The "already asked" flag is persisted, so leaving the viewfinder and coming back - or rotating
 *   the device, or returning after the process was killed - is not a new first launch. Without
 *   that, the shell's own navigation was enough to pop the dialog with no user action, which
 *   contradicted the promise three lines above.
 */
@Composable
fun rememberCameraPermissionState(): CameraPermissionState {
    val context = LocalContext.current

    // Why rememberSaveable rather than remember: a plain flag died with the screen. The value is
    // written through the saveable-state registry, which is what the shell's saved-state holder
    // keeps for a disposed destination, and what survives a configuration change or process death.
    val requestedOnce = rememberSaveable { mutableStateOf(false) }
    val state = remember(context, requestedOnce) { CameraPermissionState(context, requestedOnce) }

    val launcher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted: Boolean ->
        state.onPermissionResult(granted)
    }

    // Registered from an effect, not from the composition body: writing to the holder while
    // composing would be a side effect in composition and would make the launcher a snapshot
    // dependency of everything downstream.
    DisposableEffect(launcher, state) {
        state.launchRequest = { launcher.launch(Manifest.permission.CAMERA) }
        onDispose { state.launchRequest = null }
    }

    // One automatic ask, ever - not one per screen entry. Keyed on launcher readiness so that a
    // first pass running before the effect above still asks once it is ready, and keyed on nothing
    // that changes when the user answers, so a refusal cannot bounce straight back into a dialog.
    LaunchedEffect(state, state.isLauncherReady) {
        if (
            PermissionRequestPolicy.shouldAutoRequest(
                isGranted = state.isGranted,
                hasRequestedOnce = state.hasRequestedOnce,
                isLauncherReady = state.isLauncherReady,
            )
        ) {
            state.requestPermission()
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, state) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                state.refresh()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    return state
}

/**
 * The permission explanation panel.
 *
 * Two shapes, chosen by the state, because the two situations need different words and different
 * buttons: a refusable prompt ("Try again") and a permanent block ("Open settings"). Showing "Try
 * again" to a user who has permanently refused would produce a button that does nothing.
 */
@Composable
fun CameraPermissionPanel(
    state: CameraPermissionState,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(Radius.lg)
    val canAskAgain = !state.isPermanentlyDenied
    Column(
        modifier = modifier
            .clip(shape)
            .background(SightlineColors.Surface)
            .border(1.dp, SightlineColors.Hairline, shape)
            .padding(Space.xl)
            // The third shape of the viewfinder's status panel, tagged with the same key as the
            // failure and pending panels so an instrumented test that finds no shutter can read
            // the reason off the screen instead of guessing.
            .testTag(SightlineTestTags.STATUS_PANEL),
        verticalArrangement = Arrangement.spacedBy(Space.md),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = "Camera access needed",
            style = MaterialTheme.typography.headlineMedium,
            color = SightlineColors.TextPrimary,
            textAlign = TextAlign.Center,
        )
        Text(
            text = if (canAskAgain) {
                "Sightline opens straight into the viewfinder, so it needs the camera. " +
                    "Nothing is recorded or uploaded until you press the shutter."
            } else {
                "Camera access is turned off for Sightline. Android will not show the request " +
                    "again, so please allow Camera in Settings."
            },
            style = MaterialTheme.typography.bodyMedium,
            color = SightlineColors.TextSecondary,
            textAlign = TextAlign.Center,
        )
        if (canAskAgain) {
            PermissionActionButton(
                label = "Try again",
                onClick = state::requestPermission,
                modifier = Modifier.padding(top = Space.xs),
            )
        } else {
            PermissionActionButton(
                label = "Open settings",
                onClick = state::openAppSettings,
                modifier = Modifier.padding(top = Space.xs),
            )
        }
        if (state.settingsLaunchFailed) {
            Text(
                text = "Settings could not be opened on this device. Open Settings and allow " +
                    "Camera for Sightline manually.",
                style = MaterialTheme.typography.bodyMedium,
                color = SightlineColors.Danger,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/**
 * A bordered pill used for the permission actions.
 *
 * Material's Button is avoided on purpose: its ripple and container colours come from the scheme
 * and read as generic chrome on top of a black viewfinder. This keeps the surface flat and the
 * border hairline-thin, matching the rest of the camera UI.
 */
@Composable
private fun PermissionActionButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(Radius.pill)
    Box(
        modifier = modifier
            .heightIn(min = MinTouchTarget)
            .clip(shape)
            .background(SightlineColors.SurfaceHigh)
            .border(1.dp, SightlineColors.Hairline, shape)
            .clickable(role = Role.Button, onClickLabel = label) { onClick() }
            // Explicit label so TalkBack announces one stable name for the action even if the
            // button's text ever becomes two lines or gains an icon.
            .semantics { contentDescription = label }
            .padding(horizontal = Space.xl, vertical = Space.md),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.titleMedium,
            color = SightlineColors.TextPrimary,
        )
    }
}
