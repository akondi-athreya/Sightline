# Sightline QA fixes — verification log

Everything below was run, not reasoned about. Toolchain: **Temurin JDK 17.0.13+11**,
**kotlinc 2.0.21**, **JUnit 4.13.2** (with hamcrest 1.3), on a plain JVM with no Android
runtime and no Gradle. Every module is pure Kotlin with no Android dependency, which is why this
is possible.

Support types that were **not** in the hand-off bundle (`DetectRect`, `PreviewScaleType`,
`ShotIndex`, `ShotEntry`, `ShotFormatException`) were reconstructed faithfully from their usage
in the delivered sources and in the QA report, and compiled alongside. They are test scaffolding
only and are not part of this change.

## 1. The suites, on the fixed sources

| Suite | Result |
|---|---|
| `FrameMapperTest` (26 tests) | OK (26 tests) |
| `TargetTrackerTest` (14 tests) | OK (14 tests) |
| `ShotStoreTest` (16 tests) | OK (16 tests) |
| all three together | OK (56 tests) |

## 2. Revert proofs

Each fix was reverted in a copy under `/tmp` (the source file replaced with the shipped
version, or the one line put back), recompiled, and the same test file run unchanged.

### FIX 1 — `FrameMapper` (sign reverted to `(sensor + display)` for both facings)

`Tests run: 26, Failures: 6`

| Test that fails on the reverted code | Failure |
|---|---|
| `regressionM1_backCameraInLandscapeKeepsTheGuidanceBoxInTheTopLeftQuadrant` | java.lang.AssertionError: left must stay in the left half, was 1.0 |
| `backCameraSubtractsTheDisplayRotationAndFrontCameraAddsIt` | java.lang.AssertionError: back sensor=0 display=90 must equal 270 turns left expected:<0.125> but was:<0.375> |
| `everyCombinationMatchesExactlyWhenAspectsAreSquare` | java.lang.AssertionError: sensor=0 display=90 front=false scale=FILL_CENTER left expected:<0.125> but was:<0.375> |
| `onlyBackCameraLandscapeCasesChangedUnderTheFix` | java.lang.AssertionError: back sensor=0 display=90 left expected:<0.125> but was:<0.625> |
| `everyCombinationMatchesTheReferenceTable` | java.lang.AssertionError: sensor=0 display=90 front=false scale=FILL_CENTER left expected:<0.0> but was:<0.33333334> |
| `regressionM1_backCameraInLandscapeMustNotRotateATopLeftRect` | java.lang.AssertionError: back, sensor 90, display 90 (0 turns) left expected:<0.0625> but was:<0.75> |

`regressionM1_companionBackCameraSensor90Display0StillTurnsClockwiseOnce` passes on **both**
versions, which is the point of it: the fix changed the back-landscape case and nothing else.

### FIX 2 — `ShotStore` (shipped `ShotStore.kt` restored)

`Tests run: 16, Failures: 9`

| Test that fails on the reverted code | Failure |
|---|---|
| `deleteShotRefusesAParentTraversalInTheOriginalPath` | java.lang.AssertionError: a file outside originalsDir must never be deleted expected:<not the library's file> but was:<null> |
| `aTwoHundredThousandDeepDocumentBlocksTheStoreAndLeavesTheFileUntouched` | java.lang.StackOverflowError |
| `deleteShotRefusesAnEncodedTraversal` | java.lang.AssertionError: no file was deleted at all |
| `theQuarantinedCopyHoldsEveryByteOfTheCorruptIndex` | java.lang.StackOverflowError |
| `deleteShotRefusesASiblingDirectoryWithASharedPrefix` | java.lang.AssertionError: nor is it reachable through .. expected:<sibling library> but was:<null> |
| `deleteShotRefusesTheDirectoryItself` | java.lang.AssertionError: the directory must never be handed to delete |
| `aReadFailureOnFirstRunBlocksRatherThanLoadingAnEmptyLibrary` | java.io.IOException: EIO: simulated read failure |
| `twoCorruptionsInTheSameMillisecondKeepTwoQuarantineCopies` | java.lang.AssertionError: two corruptions must produce two distinct copies |
| `anIoErrorOnTheInitialReadBlocksTheStore` | java.io.IOException: EIO: simulated read failure |

### FIX 3 — `TargetTracker` / `TrackedTarget` (shipped versions restored)

`Tests run: 14, Failures: 6`

| Test that fails on the reverted code | Failure |
|---|---|
| `iouReturnsZeroRatherThanNanWhenTheAreaOverflows` | java.lang.AssertionError: iou must not be NaN, was NaN |
| `crossingSubjectsKeepOneIdentityToTheEnd` | java.lang.AssertionError: the identity token must not reset at frame 7 (age=0, source=DETECTED) expected:<7> but was:<0> |
| `theCrossingEstimateNeverDriftsOntoTheOtherSubject` | java.lang.AssertionError: frame 4: the estimate trailed the subject by 0.037753165, which is more than the 0.03 that keeps association off the neighbour |
| `theEstimateNeverTrailsTheSubjectByMoreThanHalfABoxHalfWidth` | java.lang.AssertionError: worst lag 0.050188005 exceeds the 0.03 bound |
| `sustainedMotionAtThreePercentPerFrameForFortyFramesNeverRestarts` | java.lang.AssertionError: v=0.03 frame=2: steady motion must be a clean detection expected:<DETECTED> but was:<PREDICTED> |
| `theBandChangesConfidenceButNotTheStepSize` | java.lang.AssertionError: left moves a full alpha step expected:<0.454> but was:<0.427> |

### The two halves of FIX 3, isolated

Each half of the tracker fix was reverted on its own, leaving the other in place, to show that
each one is necessary and that a distinct test pins each one.

| Mutant | Result | Failure |
|---|---|---|
| band weight halved again (`alpha * 0.5`), raw anchor kept | 14 run, 1 failure | `java.lang.AssertionError: left moves a full alpha step expected:<0.454> but was:<0.427>` |
| raw anchor dropped (`current.iou(measured)` only), band fix kept | 14 run, 1 failure | `java.lang.AssertionError: v=0.03 frame=2: steady motion must be a clean detection expected:<DETECTED> but was:<PREDICTED>` |

## 3. The shipped test file, for the record

`FrameMapperTest.kt` as delivered (22 tests, old reference tables):

| Run against | Result |
|---|---|
| the shipped `FrameMapper.kt` (the bug) | **OK (22 tests)** |
| the fixed `FrameMapper.kt` | **Tests run: 22, Failures: 3** |

The shipped suite passes on the buggy code and fails on the correct code. That is the whole
diagnosis of M-1 in one line: the tests were written against the same wrong docstring as the
implementation, so they agreed with it.
