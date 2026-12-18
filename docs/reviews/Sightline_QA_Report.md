# Sightline `:edit` recipe codec — independent QA report

**Subject:** `EditRecipe.kt`, `Json.kt`, `RecipeCodec.kt`, `RecipeCodecTest.kt` (`app.sightline.edit.recipe`)
**Reviewer:** independent QA (did not write this code)
**Date:** 18 Dec 2026
**Toolchain actually used:** Temurin **JDK 17.0.13+11**, **kotlinc-jvm 2.5.0** (JRE 17.0.13+11) — the project's stated target, not a substitute. JUnit **4.13.2** (sha1 `8ac9e16d933b6fb43bc7f576336b8f4d7eb5ba12`) + hamcrest-core **1.3** (sha1 `42a25dc3219429f0e5d060061f71acb49bf010a0`), both from repo1.maven.org. Nothing was stubbed; the sources were not modified.

## VERDICT: **FAIL**

Not BLOCKED — the module compiles cleanly and its own 25-test suite passes 25/25 against real JUnit. It fails on three contract violations found by adversarial testing: the version gate silently downgrades an unreadable `version` instead of rejecting it, a lone surrogate survives in memory but is destroyed by the documented UTF-8 persistence path, and `encode → decode` is not a fixed point for an empty curve list (which also breaks the documented byte-stability property). None of these stop the module compiling or shipping; all three are silent-data-change bugs, which is the class the module's own doc comments promise never to produce.

---

## Step 1 — Compile (the main event): **clean**

```
$ kotlinc -jvm-target 17 -d out src/EditRecipe.kt src/Json.kt src/RecipeCodec.kt
[exit code: 0]   (no output: zero errors, zero warnings)
```

All three main files compile together with no diagnostics at all under Kotlin 2.5.0 / JVM 17. The hand-written parser's manual index arithmetic, the `sealed class`/`object JsonNull` `when` exhaustiveness, the top-level private extensions in `RecipeCodec.kt`, and the `const val` inside `object RecipeCodec` all compile as written. **No compile blocker.**

Test source compiles against real JUnit with one benign warning:

```
$ kotlinc -jvm-target 17 -cp out:junit.jar:hamcrest.jar -d outtest src/RecipeCodecTest.kt
src/RecipeCodecTest.kt:377:13: warning: unused return value of 'invoke'.
            call(json)
            ^^^^
[exit code: 0]
```

## Step 2 — Suite on genuine JUnit 4: **25 tests, 25 pass**

```
$ java -cp out:outtest:junit.jar:hamcrest.jar:kotlin-stdlib.jar \
    org.junit.runner.JUnitCore app.sightline.edit.recipe.RecipeCodecTest
JUnit version 4.13.2
.........................
Time: 0.108
OK (25 tests)
```

`grep -c '@Test'` = 25. The claimed count is accurate and every test passes. (Note: the JVM needs `kotlin-stdlib.jar` on the runtime classpath; without it JUnit reports `initializationError … NoClassDefFoundError: kotlin/jvm/functions/Function1` — a harness detail, not a defect.)

The suite's blind spots, which is where the findings below live: no test covers a non-integer `version`, a lone surrogate through the persistence path, an empty curve list, non-finite floats, or duplicate keys.

---

## Findings

### F1 — HIGH: the version gate silently downgrades an unreadable `version` (the one field the codec says must be fatal)

`RecipeCodec.kt:237` — `val version = root.intOr("version", 1)`, using `intOr` at `RecipeCodec.kt:540`, which returns the fallback for *anything* that is not an in-range integral `JsonNumber`. The code therefore cannot tell "key absent" (legitimately v1) from "key present but unreadable" (a newer or corrupt format).

Observed (each line is actual output):

| document | behaviour |
|---|---|
| `{"version":99}` | throws `RecipeFormatException: Recipe version 99 is newer than this build supports (highest supported version is 1)` ✅ |
| `{"version":2}` | throws, names 2 ✅ |
| `{"version":2.0}` | throws ✅ (integral literal → 2) |
| `{}` | decodes to defaults, version 1 ✅ |
| `{"version":1}` | version 1 ✅ |
| `{"version":0}` | throws `… version 0 is invalid; the lowest supported version is 1` ✅ |
| `{"version":-1}` | throws ✅ |
| **`{"version":1.5}`** | **decodes silently as version 1** ❌ |
| **`{"version":"2"}`** | **decodes silently as version 1** ❌ |
| **`{"version":"99"}`** | **decodes silently as version 1** ❌ |
| **`{"version":null}`** | **decodes silently as version 1** ❌ |
| **`{"version":2147483648}`** | **decodes silently as version 1** ❌ |
| **`{"version":1e400}`** | **decodes silently as version 1** ❌ |
| **`{"version":true}` / `{"version":[2]}`** | **decode silently as version 1** ❌ |

Reproduction of the data-loss path:

```kotlin
val r = RecipeCodec.decode("""{"version":"2","light":{"exposure":0.5}}""")   // OK, version=1, exposure=0.5
RecipeCodec.encode(r).take(30)   // "{\"version\":1,\"crop\":{\"x\":0,\"y\""  <-- v2 file rewritten as v1
```

This is precisely the scenario `RecipeCodec.kt:225-228` says the fatal version check exists to prevent: "decoding would silently discard a newer build's edits and then re-encode the lossy result over the user's file". The tolerance policy ("wrong type falls back to default") and the version policy contradict each other here, and the code silently chose tolerance for the one field documented as intolerant.

Honest scope: a well-behaved future build writes `"version":2` as an int, and that is correctly rejected — so this is not a "will corrupt users tomorrow" bug. It is a contract hole that fires on a hand-edited, migrated, or foreign-written file, and it fires silently, which is the property the doc rules out.

**Correct behaviour:** read `version` with a strict reader — if the key is present, the value must be a `JsonNumber` whose literal is integral and inside `Int` range, otherwise throw `RecipeFormatException` naming the offending literal. Only an *absent* key may default to 1.

### F2 — MEDIUM: a lone surrogate is accepted by the parser and destroyed on the UTF-8 persistence path

`Json.kt:384-391` (`parseUnicodeEscape` returns `code.toChar()` with no pairing check) and `Json.kt:207` (`writeString` appends the char raw because it is ≥ 0x20). The parser is strict about raw control characters (`Json.kt:355`) but does not validate surrogate pairing.

```kotlin
val v = (Json.parse("\"\\uD83D\"") as JsonString).value   // accepted: length 1, char 0xD83D
v.toByteArray(Charsets.UTF_8)                             // [0x3F]  -- '?'
String(thoseBytes, Charsets.UTF_8) == v                   // false
```

Full file-path reproduction, exactly as the app persists (`Json.kt:188-189`: "the whole document is written as UTF-8 by the caller"):

```kotlin
val r = EditRecipe(meta = ShotMeta(device = "\uD83D"))
val text = RecipeCodec.encode(r)
RecipeCodec.decode(text) == r                                            // true  (in-memory round-trip)
RecipeCodec.decode(String(text.toByteArray(UTF_8), UTF_8)) == r          // FALSE (device becomes "?")
```

So: legal for the parser, produces a one-code-unit String holding an unpaired high surrogate, and the recipe silently changes on the first real save/load cycle. The well-formed pair `"\uD83D\uDCF7"` (📷) is fine — length 2, one code point U+1F4F7, and it survives the UTF-8 byte round-trip.

**Correct behaviour:** reject unpaired surrogates at parse time (RFC 8259 §8.2 warns such text is unpredictable), or escape surrogate code units as `\uXXXX` on write so the emitted bytes are always valid UTF-8.

### F3 — MEDIUM: an empty curve list does not round-trip; `encode∘decode` is not a fixed point

`RecipeCodec.kt:376` — `return if (points.isEmpty()) fallback else points`. The model permits `CurveSet(rgb = emptyList())` and the encoder dutifully writes `"rgb":[]` (`RecipeCodec.kt:119`), but the decoder turns the empty list back into the two-point identity diagonal.

```
empty-curve-list-roundtrips | rgb size in=0 out=2; encoded rgb=[]
empty-curve-reencode-drift  | encode(decode(encode)) == encode ? false
fuzz-200-with-empty-curves  | mismatches=119 of which non-curve=0
```

All 119 mismatches in that fuzz run were `color.curves` only — the rest of the model is exact. Impact: the doc at `RecipeCodec.kt:28-32` promises the text is "byte-identical for equal recipes (so it can be hashed or diffed)"; a save→reload→save cycle rewrites `"rgb":[]` as `"rgb":[{"x":0,"y":0},{"x":1,"y":1}]`, so a hash-based change detector sees a change the user did not make.

**Correct behaviour:** make the encoded form a fixed point — either normalise empty lists to the identity curve *on encode* (so `[]` is never written), or reject empty lists in the model so the state cannot be represented.

### F4 — MEDIUM-LOW: non-finite floats are silently replaced by `0` on encode

`Json.kt:138` — `if (!value.isFinite()) return "0"`. `NaN`, `+Infinity` and `-Infinity` in any `Float` field encode as `0` and decode as `0f`; no exception, no signal.

```
nonfinite-NaN  | decoded=0.0 equalToOriginal=false recipeEqual=false
nonfinite-+Inf | decoded=0.0 equalToOriginal=false recipeEqual=false
nonfinite--Inf | decoded=0.0 equalToOriginal=false recipeEqual=false
```

The model's stated position (`EditRecipe.kt:19-20`) is that it does not clamp because "clamping here would silently destroy values". This silently destroys values, and worse, persists the destroyed value. A `NaN` reaching a slider from an upstream computation becomes "no adjustment" on disk forever.

**Correct behaviour:** pick one and document it — reject non-finite values at model construction, or throw `RecipeFormatException` on encode, or clamp to a documented sentinel *and* log. Silent substitution is the one option the surrounding design argues against.

### F5 — LOW-MEDIUM: duplicate keys are last-wins, silently, including whole sub-objects

`Json.kt:288` — `fields[key] = parseValue(depth + 1)` on a plain `LinkedHashMap`.

```
{"a":1,"a":2}                                   -> a = "2", fieldCount = 1   (no error)
{"light":{"exposure":0.5},"light":{"contrast":0.7}} -> exposure = 0.0 (0.5 silently dropped), contrast = 0.7
100,000 duplicate "a" keys                      -> 1 field, last value 99999, 15 ms
{"version":1,"version":99}                      -> throws naming 99 (last wins, so here it is safe)
```

The duplicate-`version` case happens to fail safe. The duplicate-block case does not: a truncated write followed by an append (the exact corruption the module's doc worries about) keeps the newer half and reports nothing. RFC 8259 leaves duplicates "unpredictable", and the codec owns its format, so this should be decided rather than inherited.

**Correct behaviour:** reject duplicate keys with `RecipeFormatException` (consistent with "syntax is strict"), or document last-wins explicitly and test it.

### F6 — LOW: a UTF-8 BOM rejects the entire recipe

```
decode("\uFEFF{}") -> RecipeFormatException: Unexpected character '﻿' at index 0
```

`Json.kt:263`. Because `decode` is all-or-nothing, a BOM (Windows editor, a hand-edited file, an external tool) costs the user every edit in the recipe rather than one field. The writer never emits a BOM, so this only bites foreign input — but that is exactly the case the tolerance policy exists for.

**Correct behaviour:** skip a single leading U+FEFF before parsing (what most JSON readers do), or state in the format doc that the file must be BOM-free.

### F7 — LOW: underflow is silent zero, overflow falls back to default — asymmetric and undocumented

`Json.kt:55-58`.

```
{"look":{"strength":1e400}}   -> 1.0   (falls back to the model default)
{"look":{"strength":-1e400}}  -> 1.0   (falls back)
{"look":{"strength":1e-400}}  -> 0.0   (silently underflows to zero; NOT the default)
```

Both outcomes are "harmless wrong", but the codec has two different policies for the two ends of the range. Worth one sentence of doc or one consistent rule.

### F8 — LOW (latent): `Json.write` recursion is unbounded

`Json.kt:153/163/174` — `writeValue` recurses with no depth counter.

```
Json.write(50,000-deep hand-built JsonArray) -> java.lang.StackOverflowError
```

Not reachable from `decode` (the reader caps at 64, so any decoded tree is safe to write), so this is not an attack surface today. It is a trap for the first future code that builds a `JsonValue` from untrusted input and writes it. Note also that `write` is `public` on `object Json`.

**Correct behaviour:** mirror the reader's depth budget in the writer, or make `writeValue` iterative.

---

## What held up under attack (verified, with assertions — not "looks good")

**Depth guard fires before the stack does.** 63 and 64 nested arrays parse; the 65th container throws `RecipeFormatException: Nesting deeper than 64 levels at index 65`. 100, 1 000 and 100 000 levels all produce that same exception — **no `StackOverflowError`**, so the guard at `Json.kt:237` is genuinely in front of the stack. Same result for nested objects (64 OK, 65 throws) and for deep nesting smuggled inside a known block (`{"light":[[[…]]]}` → guard, not a crash).

**Malformed input: exactly one exception type, 31/31.** Every one of these threw `app.sightline.edit.recipe.RecipeFormatException` and nothing else — no `IndexOutOfBounds`, no `NumberFormatException`, no `StackOverflowError`, no `IllegalStateException`: unterminated string; unterminated object (with and without a colon); `\q` invalid escape; raw control character and raw newline inside a string; trailing comma in object and in array; bare `-`; `1.`; `.5`; `1e`; `+1`; `01`; `tru`; `nulll`; missing colon; unquoted key; `\u12`; `\uZZZZ`; extra closing brace; unterminated array; NUL document; empty document; single-quoted keys; `NaN`; `Infinity`; `0x10`; `[,]`; `{,}`; escape at EOF. Offsets in the messages are accurate and useful.

**Structural edges.** `{}` → 0 fields, `[]` → 0 items, both decode/encode correctly. Whitespace-only → `Document is empty at index 6`. `{"a":1}{}` → `Unexpected trailing content at index 7`. Trailing whitespace → accepted. Trailing NUL and trailing vertical tab → rejected (correct: JSON whitespace is only space/tab/LF/CR).

**Escapes and Unicode.** A string containing every escape (`\" \\ \/ \b \f \n \r \t \u0041 \u0000 \u001F`) parses to exactly the 11 expected code units `[34, 92, 47, 8, 12, 10, 13, 9, 65, 0, 31]`, and survives a full recipe encode/decode. `"\uD83D\uDCF7"` → 2 chars, one code point (U+1F4F7), exact through both in-memory and UTF-8-byte round-trips. A key containing `\u0000` parses, is preserved as a distinct map key, and re-encodes as `{"\u0000":1}`. A key `"version\u0000"` is correctly treated as unknown and ignored (no prefix confusion).

**Numbers.** `1e400` in a Float slot → falls back to default; in an Int slot → default. `-0` → `-0.0f` with the sign intact (`1f/x = -Infinity`). `0.1` → exactly `0.1f`. `1.4E-45` (`Float.MIN_VALUE`) exact. 40-digit integer in an Int slot → default, no truncation, no `NumberFormatException`; in a Float slot → default (it overflows Float). `2147483647` → accepted; `2147483648` → default (not clamped); `-2147483648` → `Int.MIN_VALUE`. `1e10` → default; `1e3` → 1000; `1000.0` → 1000; `1.5` → default; `1e-5` → default; `-1.0` → -1; `-0` → 0. All as the doc comments claim.

**Round-trip fuzz: 300 random recipes, 0 mismatches.** Field values drawn from a pool including `Float.MIN_VALUE`, `Float.MAX_VALUE`, `MIN_NORMAL`, `-0.0f`, `9999999f`, `1e7f`, `16777216f`, `0.30000001f`, `0.33333334f`, plus `Int.MIN_VALUE`/`MAX_VALUE` and strings containing quotes, newlines, tabs, control characters, CJK, emoji and a backslash — all sections compared individually (`crop`, `look`, `light`, `color.hsl`, `color.curves`, `color.grading`, `color.calibration`, `effects`, `frame`, `meta`): **0 field failures, 0 re-encode byte instabilities**. Adding empty curve lists to the fuzz produced 119/200 mismatches, all of them `color.curves` only — i.e. F3 is the single round-trip defect in an otherwise exact codec.

**Float fidelity through the writer, sampled:** `0.1 → "0.1" → 0.1 exact`; `-0.0 → "-0" → -0.0 exact`; `1.4E-45`, `3.4028235E38`, `9999999.0 → "9999999"`, `1.0E7`, `1.6777216E7`, `3.4E38` — all exact. The `Float.toString()`-based strategy in `floatLiteral` (`Json.kt:135-149`) is sound.

**Large input is linear, not quadratic.** 200 000-element array (1.29 MB) parses in 89 ms; 100 000 distinct keys in 161 ms; 100 000 duplicate keys in 15 ms; a 1 MB ASCII string and a 1 MB multi-byte string (é … 📷, 1 001 341 UTF-8 bytes) both round-trip through encode → UTF-8 bytes → decode exactly. No memory blow-up observed under a 900 MB heap.

**Contract, the three stated clauses, each with a concrete case.** Unknown keys ignored: `{"wat":{"x":1},"zzz":[1,2]}` → `EditRecipe()`. Missing keys default: `{"version":1}` → `EditRecipe()`. Wrong type → default, no throw: `{"light":{"exposure":"bright"}}` → 0f; `{"look":{"strength":[1]}}` → 1f, no exception; `{"crop":"none"}` → `CropRecipe()`; `{"light":{"exposure":null,"contrast":0.5}}` → 0f / 0.5f. One bad field costs one field, never the document — as designed.

**Code quality is genuinely clean.** Zero `!!`. Zero `import` statements in all three main files — therefore no `android.*`, no `org.json`, no `kotlinx.*`, no wildcard imports. No `println`/`System.out`. No `catch (Exception)`, no empty catch, no swallowed throwable anywhere in the main sources (the only catch is a typed `catch (caught: RecipeFormatException)` in the test helper, which is correct). No reflection. The only unbounded recursion is the writer (F8).

**One thing the suite relies on that is worth knowing:** Kotlin's data-class equality *does* distinguish `-0.0f` from `0.0f` here (`equals=false`, different hashCodes), and treats `NaN == NaN` as true. So `negativeZeroDoesNotBecomePositiveZero` is a meaningful test, and the `NaN` round-trip failure in F4 is a real mismatch rather than an equality artefact.

---

## Severity summary

| # | Severity | Where | One line |
|---|---|---|---|
| F1 | High | `RecipeCodec.kt:237` | non-integer `version` silently decodes as v1 and is re-encoded over the file |
| F2 | Medium | `Json.kt:384-391`, `Json.kt:207` | lone surrogate accepted, destroyed (→ `?`) by the UTF-8 save path |
| F3 | Medium | `RecipeCodec.kt:376` | `"rgb":[]` reloads as the 2-point identity; encode is not a fixed point |
| F4 | Medium-Low | `Json.kt:138` | `NaN`/`±Inf` silently become `0` on encode and are persisted |
| F5 | Low-Med | `Json.kt:288` | duplicate keys last-wins silently; a duplicate block drops the first block's fields |
| F6 | Low | `Json.kt:263` | a leading BOM loses the whole recipe |
| F7 | Low | `Json.kt:55-58` | `1e-400` → `0.0` silently, while `1e400` → default; asymmetric |
| F8 | Low (latent) | `Json.kt:153` | `Json.write` recursion unbounded → `StackOverflowError` on a 50k-deep tree |

Bugs were reported, not fixed; the files under test were not modified. Harness sources and full logs are attached so every number above can be reproduced.
