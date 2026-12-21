package app.sightline.camera.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The permission rule that decides whether an Android 9 gallery publish can happen.
 *
 * Every test here is a pure function call: no `Build`, no `Context`, no `ContentResolver`. That is
 * the point of [LegacyWritePermission] - the rule that was missing from the shipped app is now
 * something a plain JVM can hold to account, instead of a comment in the manifest.
 */
class LegacyWritePermissionTest {

    @Test
    fun api27IsNotNeededBecauseTheAppCannotRunThere() {
        // minSdk is 28. Asking on 27 would prompt a device that cannot install Sightline, and a
        // "refused" answer there would be a message about a capability the app never needs.
        assertEquals(
            LegacyWritePermission.Decision.NOT_NEEDED,
            LegacyWritePermission.decide(27, false),
        )
        assertEquals(
            LegacyWritePermission.Decision.NOT_NEEDED,
            LegacyWritePermission.decide(27, null),
        )
        assertFalse(LegacyWritePermission.requiresGrant(27))
    }

    @Test
    fun api28WithoutTheGrantAsksForIt() {
        // This is the defect: before the fix nothing ever asked, so this returned "carry on and
        // fail" and every save on Android 9 landed in app storage only.
        assertEquals(
            LegacyWritePermission.Decision.REQUEST,
            LegacyWritePermission.decide(28, false),
        )
        assertTrue(LegacyWritePermission.requiresGrant(28))
    }

    @Test
    fun api28WithTheGrantProceedsWithoutAPrompt() {
        assertEquals(
            LegacyWritePermission.Decision.PROCEED,
            LegacyWritePermission.decide(28, true),
        )
    }

    @Test
    fun api29AndAboveNeverNeedThePermissionWhateverTheFlagSays() {
        for (apiLevel in 29..36) {
            for (granted in listOf(true, false, null)) {
                assertEquals(
                    "API $apiLevel granted=$granted must not need WRITE_EXTERNAL_STORAGE",
                    LegacyWritePermission.Decision.NOT_NEEDED,
                    LegacyWritePermission.decide(apiLevel, granted),
                )
                assertFalse(LegacyWritePermission.requiresGrant(apiLevel))
                assertEquals(
                    "API $apiLevel granted=$granted must not be refused after a request",
                    LegacyWritePermission.Decision.NOT_NEEDED,
                    LegacyWritePermission.afterRequest(apiLevel, granted),
                )
            }
        }
    }

    @Test
    fun anUnknownApiLevelDecidesInsteadOfCrashing() {
        // A permission probe is not allowed to take the shutter down, so "unknown" is a decision.
        // Unknown cannot mean "Android 9": the legacy branch is only entered with a concrete level.
        assertEquals(
            LegacyWritePermission.Decision.NOT_NEEDED,
            LegacyWritePermission.decide(null, false),
        )
        assertEquals(
            LegacyWritePermission.Decision.NOT_NEEDED,
            LegacyWritePermission.decide(null, true),
        )
        assertEquals(
            LegacyWritePermission.Decision.NOT_NEEDED,
            LegacyWritePermission.afterRequest(null, null),
        )
        assertFalse(LegacyWritePermission.requiresGrant(null))
    }

    @Test
    fun anUnknownGrantOnALegacyLevelAsksRatherThanAssuming() {
        // Requesting an already-granted permission is a no-op on Android; assuming a grant that is
        // not there is a SecurityException inside the write. Ask.
        assertEquals(
            LegacyWritePermission.Decision.REQUEST,
            LegacyWritePermission.decide(28, null),
        )
    }

    @Test
    fun aRefusedRequestIsRefusedAndNotRetried() {
        assertEquals(
            LegacyWritePermission.Decision.REFUSED,
            LegacyWritePermission.afterRequest(28, false),
        )
        // A request that finished without reporting the grant state (dialog dismissed, Activity
        // gone, timeout) is a refusal: publishing on that assumption loses the gallery copy.
        assertEquals(
            LegacyWritePermission.Decision.REFUSED,
            LegacyWritePermission.afterRequest(28, null),
        )
        assertEquals(
            LegacyWritePermission.Decision.PROCEED,
            LegacyWritePermission.afterRequest(28, true),
        )
    }

    @Test
    fun theRefusalIsExplainedInWordsTheUserCanActOn() {
        val message = LegacyWritePermission.refusalMessage()
        assertTrue("the message must say where the photo went", message.contains("app only"))
        assertTrue("the message must name the capability", message.contains("storage access"))
        assertFalse(
            "a refused grant is not a publish failure and must not be worded as one",
            message.contains("failed", ignoreCase = true),
        )
        // The technical detail is separate and may say whatever the log needs.
        assertNotEquals(message, LegacyWritePermission.refusalDetail(28))
    }

    @Test
    fun thePromptIsOnlyEverAskedForWhenTheRuleSaysSo() {
        // decide() must never produce REFUSED: a refusal only exists after somebody asked, and a
        // decision that pre-emptively refuses would hide the prompt behind itself.
        for (apiLevel in listOf(null, 26, 27, 28, 29, 30, 34)) {
            for (granted in listOf(true, false, null)) {
                assertNotEquals(
                    "API $apiLevel granted=$granted must not decide REFUSED before asking",
                    LegacyWritePermission.Decision.REFUSED,
                    LegacyWritePermission.decide(apiLevel, granted),
                )
            }
        }
    }
}
