package app.sightline.camera.session

import java.io.File
import java.util.Locale
import java.util.TimeZone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The naming and path rules of a gallery publish, checked as pure logic.
 *
 * Why this file exists and why it has no Android on it: these rules are the part of the publish
 * that a device cannot verify cheaply. A duplicate display name silently makes MediaStore append a
 * suffix and hand back a URI whose file name differs from the one the app thinks it wrote; a `:` in
 * a name makes the copy fail the moment the album is pulled onto an exFAT card or a Windows
 * machine; a name formatted with the default locale renders its date in Devanagari digits on a
 * Hindi phone. None of that needs a `ContentResolver` to catch, so all of it is a JVM test.
 *
 * The `IS_PENDING` rule is checked here too, because it is the same shape of decision - a function
 * of the API level - and the consequence of getting it wrong is a permanently invisible photo.
 *
 * What is deliberately *not* here: the actual `ContentResolver.insert` / `IS_PENDING` /
 * `EXIF` behaviour. That needs a device or a Robolectric `ContentResolver` and is out of scope for
 * this test; [MediaStoreWriter] is documented with what must be verified on hardware.
 */
class MediaStoreNamingTest {

    /** Restores the default locale, which one test changes to prove `Locale.ROOT` is used. */
    private val originalDefault: Locale = Locale.getDefault()

    @After
    fun restoreDefaultLocale() {
        Locale.setDefault(originalDefault)
    }

    // -------------------------------------------------------------------------------------------
    // Display name: uniqueness
    // -------------------------------------------------------------------------------------------

    @Test
    fun twoCapturesInTheSameMillisecondGetDifferentDisplayNames() {
        val capturedAt = 1_797_585_330_412L

        val first = MediaStoreNaming.buildDisplayName(capturedAt = capturedAt, sequence = 1)
        val second = MediaStoreNaming.buildDisplayName(capturedAt = capturedAt, sequence = 2)

        assertNotEquals(
            "Two captures in the same millisecond must not propose the same name; the timestamp " +
                "alone collides and MediaStore would silently rename the second one",
            first,
            second,
        )
    }

    @Test
    fun aBurstInOneMillisecondProducesOneThousandDistinctNames() {
        val capturedAt = 1_797_585_330_412L

        val names = (0 until 1_000).map { sequence ->
            MediaStoreNaming.buildDisplayName(capturedAt = capturedAt, sequence = sequence)
        }

        assertEquals("Every name in the burst must be distinct", 1_000, names.toSet().size)
    }

    @Test
    fun theNameIsReproducibleFromTheTimestampAndTheSequence() {
        // 2026-12-18T09:15:30.412Z. Rendered in UTC so the name depends on nothing but the epoch
        // value: no device zone, no default locale, no wall clock.
        val capturedAt = 1_797_585_330_412L

        val name = MediaStoreNaming.buildDisplayName(capturedAt = capturedAt, sequence = 7)

        assertEquals("IMG_20261218_091530_412_0007.jpg", name)
    }

    @Test
    fun aNegativeSequenceIsClampedRatherThanSigningTheName() {
        val capturedAt = 1_797_585_330_412L

        val name = MediaStoreNaming.buildDisplayName(capturedAt = capturedAt, sequence = -4)

        assertEquals("IMG_20261218_091530_412_0000.jpg", name)
        assertFalse("A clamped sequence must not leave a minus sign in the name", name.contains('-'))
    }

    @Test
    fun aLargeSequenceStillProducesAUsableName() {
        val name = MediaStoreNaming.buildDisplayName(capturedAt = 1_797_585_330_412L, sequence = 123_456)

        assertEquals("IMG_20261218_091530_412_123456.jpg", name)
    }

    // -------------------------------------------------------------------------------------------
    // Display name: filesystem safety
    // -------------------------------------------------------------------------------------------

    @Test
    fun theDisplayNameIsFilesystemSafe() {
        val capturedAt = 1_797_585_330_412L

        for (sequence in listOf(0, 1, 42, 999)) {
            val name = MediaStoreNaming.buildDisplayName(capturedAt = capturedAt, sequence = sequence)

            assertFalse("No path separator in $name", name.contains('/'))
            assertFalse("No backslash in $name", name.contains('\\'))
            assertFalse("No colon in $name - it is illegal on FAT/exFAT and on Windows", name.contains(':'))
            assertFalse("No spaces in $name", name.contains(' '))
            assertTrue("No leading or trailing whitespace in $name", name == name.trim())
            assertFalse("No '..' path traversal in $name", name.contains(".."))
            assertFalse("No NUL in $name", name.contains('\u0000'))
        }
    }

    @Test
    fun theDisplayNameUsesOnlyASafeAsciiAlphabet() {
        val name = MediaStoreNaming.buildDisplayName(capturedAt = 1_797_585_330_412L, sequence = 3)

        // Letters, digits, underscore and the .jpg suffix. Nothing else survives every filesystem
        // the album can end up on.
        assertTrue(
            "Unexpected characters in $name",
            name.matches(Regex("[A-Za-z0-9_]+\\.[A-Za-z0-9]+")),
        )
    }

    @Test
    fun theDisplayNameCarriesAJpgSuffix() {
        val name = MediaStoreNaming.buildDisplayName(capturedAt = 1_797_585_330_412L, sequence = 1)

        assertTrue("The name must end in .jpg but was $name", name.endsWith(".jpg"))
        assertEquals(
            "Exactly one extension separator",
            1,
            name.count { it == '.' },
        )
        assertEquals(
            "The suffix must be the shared constant",
            MediaStoreNaming.JPEG_SUFFIX,
            name.substringAfterLast('.', "").let { ".$it" },
        )
    }

    @Test
    fun theDisplayNameIsNotHiddenAndNotReserved() {
        val name = MediaStoreNaming.buildDisplayName(capturedAt = 1_797_585_330_412L, sequence = 1)

        assertFalse("A leading dot would make the file hidden", name.startsWith('.'))
        assertTrue("The name should be identifiable as a Sightline capture", name.startsWith("IMG_"))
    }

    // -------------------------------------------------------------------------------------------
    // Display name: locale independence
    // -------------------------------------------------------------------------------------------

    @Test
    fun theDisplayNameUsesRootLocaleWhateverTheDeviceLocaleIs() {
        val capturedAt = 1_797_585_330_412L
        val expected = "IMG_20261218_091530_412_0001.jpg"

        // A device set to Arabic (Egypt) renders Western digits as Eastern Arabic numerals if the
        // formatter is built with the default locale. The name must not change.
        Locale.setDefault(Locale("ar", "EG"))
        val arabicDefault = MediaStoreNaming.buildDisplayName(capturedAt = capturedAt, sequence = 1)

        Locale.setDefault(Locale("hi", "IN"))
        val hindiDefault = MediaStoreNaming.buildDisplayName(capturedAt = capturedAt, sequence = 1)

        Locale.setDefault(Locale.US)
        val usDefault = MediaStoreNaming.buildDisplayName(capturedAt = capturedAt, sequence = 1)

        assertEquals(expected, arabicDefault)
        assertEquals(expected, hindiDefault)
        assertEquals(expected, usDefault)
    }

    @Test
    fun theDisplayNameFollowsTheTimeZoneItIsGivenAndDefaultsToUtc() {
        val capturedAt = 1_797_585_330_412L

        val utc = MediaStoreNaming.buildDisplayName(capturedAt = capturedAt, sequence = 1)
        val kolkata = MediaStoreNaming.buildDisplayName(
            capturedAt = capturedAt,
            sequence = 1,
            timeZone = TimeZone.getTimeZone("Asia/Kolkata"),
        )

        assertEquals("IMG_20261218_091530_412_0001.jpg", utc)
        // 09:15:30.412Z is 14:45:30.412 in IST (+05:30).
        assertEquals("IMG_20261218_144530_412_0001.jpg", kolkata)
        assertNotEquals("The zone argument must actually be applied", utc, kolkata)
    }

    // -------------------------------------------------------------------------------------------
    // Relative path
    // -------------------------------------------------------------------------------------------

    @Test
    fun theRelativePathIsPicturesSightlineOnQAndAbove() {
        for (apiLevel in listOf(29, 30, 31, 33, 34, 35, 36)) {
            assertEquals(
                "API $apiLevel must publish into the shared Pictures/Sightline album",
                "Pictures/Sightline",
                MediaStoreNaming.relativePathFor(apiLevel),
            )
        }
    }

    @Test
    fun theRelativePathIsTheSameAlbumBelowQBecauseOnlyTheMechanismDiffers() {
        // Below Q there is no RELATIVE_PATH; the album is reached through DATA built from the
        // external storage root. The location is identical, so the string is identical and there is
        // exactly one answer to "where does a Sightline photo live".
        for (apiLevel in listOf(26, 27, 28)) {
            assertEquals("Pictures/Sightline", MediaStoreNaming.relativePathFor(apiLevel))
        }
    }

    @Test
    fun theRelativePathHasNoLeadingTrailingOrDoubledSeparator() {
        val path = MediaStoreNaming.relativePathFor(29)

        assertFalse("A leading separator makes RELATIVE_PATH absolute and it is rejected", path.startsWith('/'))
        assertFalse("A trailing separator makes RELATIVE_PATH a directory", path.endsWith('/'))
        assertFalse("No doubled separator in $path", path.contains("//"))
        assertEquals("Exactly two segments: volume root, then album", 2, path.split('/').size)
    }

    @Test
    fun theRelativePathIsBuiltFromTheSharedDirectoryConstants() {
        assertEquals(
            "${MediaStoreNaming.PICTURES_DIRECTORY}/${MediaStoreNaming.ALBUM_DIRECTORY}",
            MediaStoreNaming.RELATIVE_PATH,
        )
        assertEquals("Pictures", MediaStoreNaming.PICTURES_DIRECTORY)
        assertEquals("Sightline", MediaStoreNaming.ALBUM_DIRECTORY)
    }

    // -------------------------------------------------------------------------------------------
    // Legacy (pre-Q) path rules
    // -------------------------------------------------------------------------------------------

    @Test
    fun theLegacyAlbumIsPicturesSightlineUnderTheExternalStorageRoot() {
        val picturesRoot = File("/storage/emulated/0/Pictures")

        val album = MediaStoreNaming.legacyAlbumDirectory(picturesRoot)

        assertEquals("/storage/emulated/0/Pictures/Sightline", album.path)
        assertEquals("Sightline", album.name)
    }

    @Test
    fun theLegacyDataPathIsTheAlbumPlusTheSameDisplayName() {
        val picturesRoot = File("/storage/emulated/0/Pictures")
        val name = MediaStoreNaming.buildDisplayName(capturedAt = 1_797_585_330_412L, sequence = 2)

        val data = MediaStoreNaming.legacyDataPath(picturesRoot, name)

        assertEquals("/storage/emulated/0/Pictures/Sightline/$name", data)
        assertTrue("The DATA column must end with the published name", data.endsWith(name))
        assertFalse("DATA must not contain a doubled separator", data.contains("//"))
        assertEquals(
            "The DATA path must live inside the album RELATIVE_PATH names",
            MediaStoreNaming.RELATIVE_PATH,
            data.removePrefix("/storage/emulated/0/").substringBeforeLast('/'),
        )
    }

    @Test
    fun theLegacyDataPathDoesNotDoubleASeparatorOnTheRoot() {
        // A pictures root given without a trailing separator is the normal case; a trailing one
        // would otherwise produce "//" inside DATA, which some MediaStore implementations store
        // verbatim and then fail to open.
        val withSeparator = File("/storage/emulated/0/Pictures/")
        val name = "IMG_20261218_091530_412_0001.jpg"

        val data = MediaStoreNaming.legacyDataPath(withSeparator, name)

        assertFalse("No doubled separator in $data", data.contains("//"))
        assertTrue(data.endsWith("/Sightline/$name"))
    }

    // -------------------------------------------------------------------------------------------
    // IS_PENDING protocol rule
    // -------------------------------------------------------------------------------------------

    @Test
    fun isPendingIsUsedOnlyFromQ() {
        for (apiLevel in listOf(26, 27, 28)) {
            assertFalse(
                "API $apiLevel has no IS_PENDING column; setting it would fail the insert",
                MediaStoreNaming.isPendingSupported(apiLevel),
            )
        }
        for (apiLevel in listOf(29, 30, 31, 33, 34, 36)) {
            assertTrue(
                "API $apiLevel must insert with IS_PENDING = 1 so no half-written file is visible",
                MediaStoreNaming.isPendingSupported(apiLevel),
            )
        }
    }

    @Test
    fun isPendingStartsExactlyAtApi29() {
        assertFalse(MediaStoreNaming.isPendingSupported(28))
        assertTrue(MediaStoreNaming.isPendingSupported(29))
        assertEquals(29, MediaStoreNaming.MIN_PENDING_API)
    }

    @Test
    fun theLegacyWritePermissionIsNeededExactlyWhenIsPendingIsNotAvailable() {
        for (apiLevel in listOf(26, 27, 28, 29, 30, 33, 36)) {
            assertEquals(
                "API $apiLevel: the two rules must be exact inverses, or a device either asks for " +
                    "a permission it does not need or misses one it does",
                !MediaStoreNaming.isPendingSupported(apiLevel),
                MediaStoreNaming.needsLegacyWritePermission(apiLevel),
            )
        }
    }

    // -------------------------------------------------------------------------------------------
    // The two rules together: the same photo lands in the same album on every supported API level
    // -------------------------------------------------------------------------------------------

    @Test
    fun everySupportedApiLevelResolvesToTheSameAlbumAndTheSameName() {
        val picturesRoot = File("/storage/emulated/0/Pictures")
        val capturedAt = 1_797_585_330_412L
        val name = MediaStoreNaming.buildDisplayName(capturedAt = capturedAt, sequence = 1)

        for (apiLevel in listOf(26, 28, 29, 34, 36)) {
            assertEquals("Pictures/Sightline", MediaStoreNaming.relativePathFor(apiLevel))
            assertTrue(
                "API $apiLevel must place $name inside the album",
                MediaStoreNaming.legacyDataPath(picturesRoot, name)
                    .endsWith("/${MediaStoreNaming.relativePathFor(apiLevel)}/$name"),
            )
        }
    }

    // -------------------------------------------------------------------------------------------
    // The publish fallback chain, described as pure data
    // -------------------------------------------------------------------------------------------

    @Test
    fun theFallbackChainIsTwoAttemptsInAFixedOrder() {
        // The order is the contract: the MediaStore protocol first, the file-plus-scan fallback
        // second. If these ever swap, a device with a working MediaStore would be pushed onto the
        // cruder path, and the log would no longer explain which mechanism produced a photo.
        for (apiLevel in listOf(26, 28, 29, 33, 34, 36)) {
            assertEquals(
                "API $apiLevel must try the MediaStore insert first and the file+scan fallback second",
                listOf(PublishAttempt.MediaStoreInsert, PublishAttempt.DirectFileWithMediaScan),
                PublishPolicy.fallbackChain(apiLevel),
            )
        }
    }

    @Test
    fun theFallbackChainNeverDependsOnTheApiLevelForItsLength() {
        // Both attempts exist on every supported level. Below Q the *mechanism* of each attempt
        // differs (no IS_PENDING, a direct File write instead of a DATA insert), but a pre-Q device
        // must not be left without the fallback: that is exactly the device slice nobody tests.
        for (apiLevel in listOf(26, 27, 28, 29, 30, 31, 33, 34, 35, 36)) {
            assertEquals(
                "API $apiLevel must have the same two-step chain",
                2,
                PublishPolicy.fallbackChain(apiLevel).size,
            )
        }
    }

    @Test
    fun attemptTwoIsReachedWhenAttemptOneFails() {
        // The vivo report is the case where attempt 1 fails on hardware. The fallback must be the
        // next thing that runs, not a dead branch that only exists in the documentation.
        assertEquals(
            PublishAttempt.DirectFileWithMediaScan,
            PublishPolicy.nextAttemptAfter(PublishAttempt.MediaStoreInsert),
        )
    }

    @Test
    fun theChainEndsAfterTheSecondAttempt() {
        assertNull(
            "A third attempt does not exist; a failure at attempt 2 must end the publish",
            PublishPolicy.nextAttemptAfter(PublishAttempt.DirectFileWithMediaScan),
        )
        assertFalse(PublishPolicy.isLastAttempt(PublishAttempt.MediaStoreInsert))
        assertTrue(PublishPolicy.isLastAttempt(PublishAttempt.DirectFileWithMediaScan))
    }

    @Test
    fun walkingTheChainFromAFailedFirstAttemptVisitsBothAttemptsExactlyOnce() {
        val visited = ArrayList<PublishAttempt>()
        var current: PublishAttempt? = PublishPolicy.fallbackChain(34).first()
        while (current != null) {
            visited.add(current)
            current = PublishPolicy.nextAttemptAfter(current)
        }

        assertEquals(
            "A failed attempt 1 must lead to attempt 2 and then stop",
            PublishPolicy.fallbackChain(34),
            visited,
        )
        assertEquals(2, visited.size)
    }

    @Test
    fun everyAttemptHasADistinctLogName() {
        // The log name is what `adb logcat -s SightlineCapture` is read for, so two attempts that
        // log the same token would make the log ambiguous about which mechanism produced a photo.
        val names = PublishAttempt.values().map { attempt -> attempt.logName }
        assertEquals("Each attempt needs its own log token", names.size, names.toSet().size)
        for (name in names) {
            assertFalse("No spaces in a log token: $name", name.contains(' '))
            assertTrue("A log token must name its position: $name", name.startsWith("attempt"))
        }
    }

    @Test
    fun eachAttemptIsDescribedDifferentlyPerApiLevel() {
        val pendingDescription = PublishPolicy.describeAttempt(PublishAttempt.MediaStoreInsert, 34)
        val legacyDescription = PublishPolicy.describeAttempt(PublishAttempt.MediaStoreInsert, 28)

        assertNotEquals(
            "The log line must say which mechanism ran, and it differs across Q",
            pendingDescription,
            legacyDescription,
        )
        assertTrue(
            "On API 29+ the first attempt is the pending-flag protocol: $pendingDescription",
            pendingDescription.contains("IS_PENDING"),
        )
        assertTrue(
            "Below Q the first attempt is the DATA column: $legacyDescription",
            legacyDescription.contains("DATA"),
        )
    }

    // -------------------------------------------------------------------------------------------
    // Severity: an EXIF failure is a warning, a write failure is fatal
    // -------------------------------------------------------------------------------------------

    @Test
    fun anExifFailureIsAWarningAndNeverFatal() {
        // This is the bug: the previous writer threw on any EXIF problem, which aborted the publish
        // and cost the user the photograph. A metadata problem must not be able to do that.
        val severity = PublishPolicy.classifyExifOutcome(threw = true)

        assertEquals(PublishSeverity.WARNING, severity)
        assertNotEquals(
            "An EXIF failure must never be classified as fatal: that is what lost the photo",
            PublishSeverity.FATAL,
            severity,
        )
    }

    @Test
    fun aSuccessfulExifCopyIsNotAProblem() {
        assertEquals(PublishSeverity.OK, PublishPolicy.classifyExifOutcome(threw = false))
    }

    @Test
    fun aWriteFailureIsFatal() {
        // The strictness that belongs to the write stays on the write: bytes that did not land
        // cannot be downgraded, or a publish would report success with no photo behind it.
        assertEquals(PublishSeverity.FATAL, PublishPolicy.classifyWriteOutcome(threw = true))
        assertEquals(PublishSeverity.OK, PublishPolicy.classifyWriteOutcome(threw = false))
    }

    @Test
    fun theTwoClassificationsAreNeverTheSameSeverityForTheSameOutcome() {
        assertNotEquals(
            "A failed metadata copy and a failed write must not be treated alike",
            PublishPolicy.classifyExifOutcome(threw = true),
            PublishPolicy.classifyWriteOutcome(threw = true),
        )
    }

    // -------------------------------------------------------------------------------------------
    // Confirmation: three states, three honest messages
    // -------------------------------------------------------------------------------------------

    @Test
    fun theConfirmationDistinguishesTheThreeOutcomes() {
        assertEquals(
            CaptureConfirmation.SavedToGallery,
            PublishPolicy.confirmationFor(published = true, exifCopied = true),
        )
        assertEquals(
            CaptureConfirmation.SavedToGalleryMetadataIncomplete,
            PublishPolicy.confirmationFor(published = true, exifCopied = false),
        )
        assertEquals(
            CaptureConfirmation.SavedToAppOnly,
            PublishPolicy.confirmationFor(published = false, exifCopied = false),
        )
    }

    @Test
    fun aPublishThatNeverHappenedIsNeverDescribedAsPublished() {
        // exifCopied is meaningless when nothing was published: an unpublished capture is "saved to
        // app only" whether or not the metadata could have been copied.
        assertEquals(
            CaptureConfirmation.SavedToAppOnly,
            PublishPolicy.confirmationFor(published = false, exifCopied = true),
        )
    }

    @Test
    fun theThreeMessagesAreDistinctAndSaySomethingTruthful() {
        val messages = CaptureConfirmation.values().map { confirmation -> confirmation.message }

        assertEquals("Each state needs its own message", messages.size, messages.toSet().size)
        assertTrue(
            "The gallery messages must name the gallery: $messages",
            CaptureConfirmation.SavedToGallery.message.contains("gallery"),
        )
        assertTrue(
            "The degraded gallery state must say the metadata is incomplete: $messages",
            CaptureConfirmation.SavedToGalleryMetadataIncomplete.message.contains("metadata"),
        )
        assertTrue(
            "The app-only state must not claim the gallery: $messages",
            CaptureConfirmation.SavedToAppOnly.message.contains("app only"),
        )
    }
}
