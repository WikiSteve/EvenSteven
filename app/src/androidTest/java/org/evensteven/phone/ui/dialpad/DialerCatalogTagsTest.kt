package org.evensteven.phone.ui.dialpad

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.evensteven.phone.model.DialpadSkin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * #489 real-UI layer: prove the catalog ids exist on the REAL dialpad components.
 *
 * The production keypad (DialpadKeypad.kt) tags every key with
 * `Modifier.testTag(dialpadKeyTag(key.digit))`, where the private helper maps
 * `*` -> `dialpad_key_star`, `#` -> `dialpad_key_pound`, digits ->
 * `dialpad_key_<digit>`. The 12 resulting ids are the `dialer-shell` catalog
 * entries `dialpad_key_0..9`, `dialpad_key_star`, `dialpad_key_pound`
 * (ui-catalog-mvp.json, parent `dialpad_sheet`).
 *
 * This test drives the actual composable with `composeTestRule` (first-class
 * per Steve 22:25Z: the catalog API does not replace real view touches):
 *  - one @Test per skin asserts all 12 tags exist on real nodes;
 *  - real-touch proofs: performClick() on dialpad_key_5 / dialpad_key_star
 *    records the tapped digit through the production onKeyTap callback, and
 *    performTouchInput { longClick() } on dialpad_key_0 records the
 *    long-pressed digit through the production onKeyLongPress callback
 *    (injected touch events, not semantics-action shortcuts);
 *  - catalog parity: the hard-coded catalog id set equals the tags derived
 *    from the production DIAL_KEY_ROWS, and every id exists on the live tree.
 *
 * Notes for the runner:
 *  - `dialpadKeyTag()` in production is `private`, so the tag strings are
 *    hard-coded here (the parity test catches any divergence: if production
 *    renames a tag, the onNodeWithTag assertions fail).
 *  - Package choice: `org.evensteven.phone.ui.dialpad`, colocated with the
 *    code under test. Kotlin `internal` visibility is module-scoped, not
 *    package-scoped: `DialpadKeypadRows` is `internal` in the :app main
 *    source set, and AGP compiles `src/androidTest` as a friend module of
 *    main, so internal access works regardless of this package. There is no
 *    `org.evensteven.phone.remote` package in the repo; nothing here is
 *    remote/API-driven, so `.remote` would be misleading.
 *  - Requires (app/build.gradle.kts, as of the #489 baseline):
 *      debugImplementation("androidx.compose.ui:ui-test-manifest")
 *      androidTestImplementation("androidx.compose.ui:ui-test-junit4")
 *    (versions via `androidTestImplementation(platform(libs.androidx.compose.bom))`;
 *    the existing implementation-only BOM platform does not cover androidTest).
 *  - Run on VM136 with:
 *      ./gradlew :app:connectedDebugAndroidTest \
 *        -Pandroid.testInstrumentationRunnerArguments.class=org.evensteven.phone.ui.dialpad.DialerCatalogTagsTest
 *    or assemble + adb am instrument (see FINDINGS.md).
 */
@RunWith(AndroidJUnit4::class)
class DialerCatalogTagsTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    /** Digits recorded through the production `onKeyTap` callback. */
    private val tappedDigits = mutableListOf<String>()

    /** Digits recorded through the production `onKeyLongPress` callback. */
    private val longPressedDigits = mutableListOf<String>()

    /**
     * The 12 `dialpad_key_*` ids from ui-catalog-mvp.json (dialer-shell area,
     * parent `dialpad_sheet`), hard-coded as the parity reference set.
     *
     * Deliberately NOT covered here: `dialpad_keyboard_mode_toggle` — it is a
     * DialpadSheet.kt control (keyboard/dialpad mode switch), not a keypad key,
     * and carries no dialpad_key_* testTag in DialpadKeypad.kt.
     */
    private val catalogKeyIds: Set<String> = setOf(
        "dialpad_key_0",
        "dialpad_key_1",
        "dialpad_key_2",
        "dialpad_key_3",
        "dialpad_key_4",
        "dialpad_key_5",
        "dialpad_key_6",
        "dialpad_key_7",
        "dialpad_key_8",
        "dialpad_key_9",
        "dialpad_key_star",
        "dialpad_key_pound"
    )

    /**
     * Local copy of the production tag mapping. The production helper
     * `dialpadKeyTag()` is `private` to DialpadKeypad.kt and therefore not
     * callable from the test; this duplication is intentional and guarded by
     * the live onNodeWithTag assertions (a renamed production tag fails them).
     */
    private fun expectedTagFor(digit: String): String = when (digit) {
        "*" -> "dialpad_key_star"
        "#" -> "dialpad_key_pound"
        else -> "dialpad_key_$digit"
    }

    /** Renders the real keypad with the given skin, recording key events. */
    private fun setKeypad(skin: DialpadSkin) {
        tappedDigits.clear()
        longPressedDigits.clear()
        composeTestRule.setContent {
            MaterialTheme {
                Surface {
                    DialpadKeypadRows(
                        skin = skin,
                        onKeyTap = { spec -> tappedDigits += spec.digit },
                        onKeyLongPress = { spec -> longPressedDigits += spec.digit }
                    )
                }
            }
        }
    }

    /** Asserts all 12 catalog key ids exist as real, hittable nodes. */
    private fun assertAllTwelveCatalogTagsExist() {
        for (tag in catalogKeyIds.sorted()) {
            composeTestRule.onNodeWithTag(tag).assertExists()
        }
    }

    // ---------------------------------------------------------------------
    // Skin loop: one @Test per skin (fresh rule per test, single setContent,
    // no recomposition-across-skins issues).
    // ---------------------------------------------------------------------

    @Test
    fun materialPills_exposesAllTwelveCatalogTags() {
        setKeypad(DialpadSkin.MATERIAL_PILLS)
        assertAllTwelveCatalogTagsExist()
    }

    @Test
    fun minimalFlat_exposesAllTwelveCatalogTags() {
        setKeypad(DialpadSkin.MINIMAL_FLAT)
        assertAllTwelveCatalogTagsExist()
    }

    @Test
    fun classicCircles_exposesAllTwelveCatalogTags() {
        setKeypad(DialpadSkin.CLASSIC_CIRCLES)
        assertAllTwelveCatalogTagsExist()
    }

    @Test
    fun outlineOled_exposesAllTwelveCatalogTags() {
        setKeypad(DialpadSkin.OUTLINE_OLED)
        assertAllTwelveCatalogTagsExist()
    }

    // ---------------------------------------------------------------------
    // Real-touch proofs (MATERIAL_PILLS skin; tag+clickable share one node in
    // every skin branch, so the default merged-tree lookup finds them).
    // ---------------------------------------------------------------------

    @Test
    fun keyFive_tapRecordsDigitThroughProductionCallback() {
        setKeypad(DialpadSkin.MATERIAL_PILLS)
        composeTestRule.onNodeWithTag("dialpad_key_5").performClick()
        assertEquals(
            "tapping dialpad_key_5 must report digit 5 via onKeyTap",
            listOf("5"),
            tappedDigits
        )
        assertTrue(
            "a plain tap must not trigger onKeyLongPress",
            longPressedDigits.isEmpty()
        )
    }

    @Test
    fun keyStar_tapRecordsStarThroughProductionCallback() {
        setKeypad(DialpadSkin.MATERIAL_PILLS)
        composeTestRule.onNodeWithTag("dialpad_key_star").performClick()
        assertEquals(
            "tapping dialpad_key_star must report * via onKeyTap",
            listOf("*"),
            tappedDigits
        )
    }

    @Test
    fun keyZero_longPressRecordsZeroThroughProductionCallback() {
        setKeypad(DialpadSkin.MATERIAL_PILLS)
        // Injected touch long-press (down, hold >= longPressTimeout, up) —
        // real pointer events through combinedClickable's onLongClick, not a
        // semantics-action invocation.
        composeTestRule.onNodeWithTag("dialpad_key_0").performTouchInput { longClick() }
        assertEquals(
            "long-pressing dialpad_key_0 must report digit 0 via onKeyLongPress",
            listOf("0"),
            longPressedDigits
        )
        assertTrue(
            "a long-press must not also fire onKeyTap",
            tappedDigits.isEmpty()
        )
    }

    // ---------------------------------------------------------------------
    // Catalog parity (dialer-shell area of ui-catalog-mvp.json).
    // ---------------------------------------------------------------------

    @Test
    fun catalogParity_allTwelveIdsMatchProductionRowsAndLiveTree() {
        setKeypad(DialpadSkin.MATERIAL_PILLS)

        // (a) Hard-coded catalog set == tags derived from the production
        //     DIAL_KEY_ROWS via the (duplicated) tag mapping: no missing ids,
        //     no extra keys rendered.
        val tagsFromProductionRows =
            DIAL_KEY_ROWS.flatten().map { expectedTagFor(it.digit) }.toSet()
        assertEquals(
            "catalog dialpad_key_* ids must equal the tags derived from DIAL_KEY_ROWS",
            catalogKeyIds,
            tagsFromProductionRows
        )

        // (b) Every catalog id exists on the live composited tree.
        assertAllTwelveCatalogTagsExist()
    }
}
