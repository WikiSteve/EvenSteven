package org.evensteven.phone.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * regression tests for main-screen navigation state, derived independently
 * from the original MainActivity Compose state handling:
 *  - tabs are indices 0..3 (Favorites, Recents, Contacts, Messages) and the initial
 *    tab is Recents (index 1); unknown indices fall back to Recents;
 *  - a fresh start shows the dialpad only when the openDialpadOnStart setting is on
 *    AND there is no incoming event. Recreation is a separate concern: in the
 *    original, showDialpad/dialpadNumber are rememberSaveable, so a recreated
 *    activity restores saved values instead of recomputing these fresh defaults —
 *    here we pin only the fresh-start defaults;
 *  - incoming events have three branches (message thread > line picker > dial),
 *    each touching only its own fields;
 *  - leaving Recents (or changing the recents filter) clears multi-selection,
 *    while staying on Recents preserves it;
 *  - the FAB composes a new message on Messages and opens the dialpad elsewhere
 *    (clearing any dialpad number), matching the original Scaffold FAB.
 */
class MainNavigationStateTest {

    private val existingPick = PendingLinePick(number = "111", displayName = "Alice")

    /** A state with every field set to a non-default value, so "preserves X" assertions bite. */
    private fun richState(
        tab: MainTab = MainTab.RECENTS,
        showDialpad: Boolean = true,
        dialpadNumber: String = "555",
        activeMessageThreadKey: String? = "thread-active",
        pendingLinePick: PendingLinePick? = existingPick,
        recentsFilter: RecentsFilter = RecentsFilter.SIP,
        selectedRecentKeys: Set<String> = setOf("k1", "k2")
    ): MainNavigationState = MainNavigationState(
        tab = tab,
        showDialpad = showDialpad,
        dialpadNumber = dialpadNumber,
        activeMessageThreadKey = activeMessageThreadKey,
        pendingLinePick = pendingLinePick,
        recentsFilter = recentsFilter,
        selectedRecentKeys = selectedRecentKeys
    )

    // ---------- defaults / recreation fresh-start semantics ----------

    @Test
    fun defaultState_isRecentsWithEmptyFields() {
        val state = MainNavigationState()
        assertEquals(MainTab.RECENTS, state.tab)
        assertEquals(false, state.showDialpad)
        assertEquals("", state.dialpadNumber)
        assertNull(state.activeMessageThreadKey)
        assertNull(state.pendingLinePick)
        assertEquals(RecentsFilter.ALL, state.recentsFilter)
        assertEquals(emptySet<String>(), state.selectedRecentKeys)
    }

    @Test
    fun defaultTab_constant_isRecents() {
        assertEquals(MainTab.RECENTS, MainNavigationDefaults.DEFAULT_TAB)
        assertEquals(MainNavigationDefaults.DEFAULT_TAB, MainNavigationState().tab)
    }

    @Test
    fun initialShowDialpad_truthTable() {
        // Fresh start: settings.openDialpadOnStart && incomingEvent == null.
        assertEquals(true, MainNavigationDefaults.initialShowDialpad(openDialpadOnStart = true, hasIncomingEvent = false))
        assertEquals(false, MainNavigationDefaults.initialShowDialpad(openDialpadOnStart = true, hasIncomingEvent = true))
        assertEquals(false, MainNavigationDefaults.initialShowDialpad(openDialpadOnStart = false, hasIncomingEvent = false))
        assertEquals(false, MainNavigationDefaults.initialShowDialpad(openDialpadOnStart = false, hasIncomingEvent = true))
    }

    // ---------- MainTab.fromIndex ----------

    @Test
    fun fromIndex_mapsValidIndices() {
        assertEquals(MainTab.FAVORITES, MainTab.fromIndex(0))
        assertEquals(MainTab.RECENTS, MainTab.fromIndex(1))
        assertEquals(MainTab.CONTACTS, MainTab.fromIndex(2))
        assertEquals(MainTab.MESSAGES, MainTab.fromIndex(3))
    }

    @Test
    fun fromIndex_roundTripsThroughIndexProperty() {
        for (tab in MainTab.entries) {
            assertEquals("index round-trip for $tab", tab, MainTab.fromIndex(tab.index))
        }
    }

    @Test
    fun fromIndex_negativeIndices_fallBackToRecents() {
        assertEquals(MainTab.RECENTS, MainTab.fromIndex(-1))
        assertEquals(MainTab.RECENTS, MainTab.fromIndex(-99))
        assertEquals(MainTab.RECENTS, MainTab.fromIndex(Int.MIN_VALUE))
    }

    @Test
    fun fromIndex_tooLargeIndices_fallBackToRecents() {
        assertEquals(MainTab.RECENTS, MainTab.fromIndex(4))
        assertEquals(MainTab.RECENTS, MainTab.fromIndex(99))
        assertEquals(MainTab.RECENTS, MainTab.fromIndex(Int.MAX_VALUE))
    }

    // ---------- applyIncomingEvent: three branches ----------

    @Test
    fun incomingThread_jumpsToMessagesHidesDialpadSetsActive_preservesEverythingElse() {
        val before = richState(showDialpad = true)
        val after = before.applyIncomingEvent(
            IncomingIntentEvent(openMessageThreadKey = "thread-incoming")
        )
        assertEquals(MainTab.MESSAGES, after.tab)
        assertEquals(false, after.showDialpad)
        assertEquals("thread-incoming", after.activeMessageThreadKey)
        // Preserved (original branch touches only the three fields above):
        assertEquals("555", after.dialpadNumber)
        assertEquals(existingPick, after.pendingLinePick)
        assertEquals(RecentsFilter.SIP, after.recentsFilter)
        assertEquals(setOf("k1", "k2"), after.selectedRecentKeys)
    }

    @Test
    fun incomingThread_takesPrecedenceOverPickerFlag() {
        val before = richState()
        val after = before.applyIncomingEvent(
            IncomingIntentEvent(
                dialNumber = "999",
                openLinePicker = true,
                openMessageThreadKey = "thread-wins"
            )
        )
        assertEquals(MainTab.MESSAGES, after.tab)
        assertEquals("thread-wins", after.activeMessageThreadKey)
        // Picker branch must not run: the pre-existing pending pick is untouched.
        assertEquals(existingPick, after.pendingLinePick)
        assertEquals("555", after.dialpadNumber)
    }

    @Test
    fun incomingBlankThreadKey_fallsThroughToDialBranch() {
        val before = richState(tab = MainTab.CONTACTS, showDialpad = false)
        val after = before.applyIncomingEvent(
            IncomingIntentEvent(dialNumber = "123", openMessageThreadKey = "   ")
        )
        assertEquals("123", after.dialpadNumber)
        assertEquals(true, after.showDialpad)
        assertEquals(MainTab.CONTACTS, after.tab)
        assertEquals("thread-active", after.activeMessageThreadKey)
    }

    @Test
    fun incomingPicker_setsPendingLinePick_preservesTabAndDialpadVisibility() {
        val hiddenDialpad = richState(tab = MainTab.FAVORITES, showDialpad = false).applyIncomingEvent(
            IncomingIntentEvent(dialNumber = "222", openLinePicker = true)
        )
        assertEquals(PendingLinePick(number = "222", displayName = "222"), hiddenDialpad.pendingLinePick)
        assertEquals(MainTab.FAVORITES, hiddenDialpad.tab)
        assertEquals(false, hiddenDialpad.showDialpad)
        assertEquals("555", hiddenDialpad.dialpadNumber)
        assertEquals("thread-active", hiddenDialpad.activeMessageThreadKey)

        val shownDialpad = richState(tab = MainTab.RECENTS, showDialpad = true).applyIncomingEvent(
            IncomingIntentEvent(dialNumber = "333", openLinePicker = true)
        )
        assertEquals(PendingLinePick(number = "333", displayName = "333"), shownDialpad.pendingLinePick)
        assertEquals(MainTab.RECENTS, shownDialpad.tab)
        assertEquals(true, shownDialpad.showDialpad)
        assertEquals("555", shownDialpad.dialpadNumber)
    }

    @Test
    fun incomingPickerWithBlankNumber_stillReplacesPendingPickWithBlankStrings() {
        // Original branch is unconditional once openLinePicker is set.
        val after = richState().applyIncomingEvent(
            IncomingIntentEvent(dialNumber = "", openLinePicker = true)
        )
        assertEquals(PendingLinePick(number = "", displayName = ""), after.pendingLinePick)
        assertEquals("555", after.dialpadNumber)
    }

    @Test
    fun incomingDial_setsNumberAndShowsDialpad_preservesTabActiveAndPendingPick() {
        val before = richState(tab = MainTab.CONTACTS, showDialpad = false)
        val after = before.applyIncomingEvent(IncomingIntentEvent(dialNumber = "777"))
        assertEquals("777", after.dialpadNumber)
        assertEquals(true, after.showDialpad)
        assertEquals(MainTab.CONTACTS, after.tab)
        assertEquals("thread-active", after.activeMessageThreadKey)
        assertEquals(existingPick, after.pendingLinePick)
        assertEquals(RecentsFilter.SIP, after.recentsFilter)
        assertEquals(setOf("k1", "k2"), after.selectedRecentKeys)
    }

    @Test
    fun incomingDialBlankNumber_clearsNumberAndStillShowsDialpad() {
        // The else-branch is unconditional in the original LaunchedEffect.
        val after = richState(showDialpad = false).applyIncomingEvent(IncomingIntentEvent())
        assertEquals("", after.dialpadNumber)
        assertEquals(true, after.showDialpad)
    }

    @Test
    fun applyIncomingEvent_doesNotMutateTheOriginalState() {
        val before = richState()
        before.applyIncomingEvent(IncomingIntentEvent(openMessageThreadKey = "t"))
        before.applyIncomingEvent(IncomingIntentEvent(dialNumber = "9", openLinePicker = true))
        assertEquals(MainTab.RECENTS, before.tab)
        assertEquals(true, before.showDialpad)
        assertEquals("555", before.dialpadNumber)
        assertEquals("thread-active", before.activeMessageThreadKey)
        assertEquals(existingPick, before.pendingLinePick)
    }

    // ---------- selectTab ----------

    @Test
    fun selectTab_nonRecents_clearsRecentSelection() {
        val before = richState(tab = MainTab.RECENTS)
        for (target in listOf(MainTab.FAVORITES, MainTab.CONTACTS, MainTab.MESSAGES)) {
            val after = before.selectTab(target)
            assertEquals("tab=$target", target, after.tab)
            assertEquals("selection must clear leaving Recents (tab=$target)", emptySet<String>(), after.selectedRecentKeys)
        }
    }

    @Test
    fun selectTab_recents_preservesRecentSelection() {
        val before = richState(tab = MainTab.CONTACTS)
        val after = before.selectTab(MainTab.RECENTS)
        assertEquals(MainTab.RECENTS, after.tab)
        assertEquals(setOf("k1", "k2"), after.selectedRecentKeys)
    }

    @Test
    fun selectTab_preservesAllOtherFields() {
        val before = richState(tab = MainTab.RECENTS, showDialpad = true)
        val after = before.selectTab(MainTab.FAVORITES)
        assertEquals(true, after.showDialpad)
        assertEquals("555", after.dialpadNumber)
        assertEquals("thread-active", after.activeMessageThreadKey)
        assertEquals(existingPick, after.pendingLinePick)
        assertEquals(RecentsFilter.SIP, after.recentsFilter)
    }

    // ---------- recents filter & selection ----------

    @Test
    fun changeRecentsFilter_setsFilterAndClearsSelection() {
        val after = richState(recentsFilter = RecentsFilter.ALL).changeRecentsFilter(RecentsFilter.SIM)
        assertEquals(RecentsFilter.SIM, after.recentsFilter)
        assertEquals(emptySet<String>(), after.selectedRecentKeys)
    }

    @Test
    fun changeRecentsFilter_toSameFilter_stillClearsSelection() {
        // Original onFilterChange cleared unconditionally on every chip tap.
        val after = richState(recentsFilter = RecentsFilter.SIP).changeRecentsFilter(RecentsFilter.SIP)
        assertEquals(RecentsFilter.SIP, after.recentsFilter)
        assertEquals(emptySet<String>(), after.selectedRecentKeys)
    }

    @Test
    fun changeRecentsFilter_preservesOtherFields() {
        val before = richState(tab = MainTab.RECENTS)
        val after = before.changeRecentsFilter(RecentsFilter.ALL)
        assertEquals(MainTab.RECENTS, after.tab)
        assertEquals(true, after.showDialpad)
        assertEquals("555", after.dialpadNumber)
        assertEquals("thread-active", after.activeMessageThreadKey)
        assertEquals(existingPick, after.pendingLinePick)
    }

    @Test
    fun toggleRecentSelection_addsAbsentKey() {
        val after = richState(selectedRecentKeys = setOf("k1")).toggleRecentSelection("k3")
        assertEquals(setOf("k1", "k3"), after.selectedRecentKeys)
    }

    @Test
    fun toggleRecentSelection_removesPresentKey() {
        val after = richState(selectedRecentKeys = setOf("k1", "k2")).toggleRecentSelection("k1")
        assertEquals(setOf("k2"), after.selectedRecentKeys)
    }

    @Test
    fun toggleRecentSelection_twiceReturnsToOriginalSelection() {
        val before = richState(selectedRecentKeys = setOf("k1"))
        val after = before.toggleRecentSelection("k9").toggleRecentSelection("k9")
        assertEquals(setOf("k1"), after.selectedRecentKeys)
    }

    @Test
    fun toggleRecentSelection_onEmptySelection_addsKey_preservesOtherFields() {
        val before = richState(selectedRecentKeys = emptySet())
        val after = before.toggleRecentSelection("only")
        assertEquals(setOf("only"), after.selectedRecentKeys)
        assertEquals(MainTab.RECENTS, after.tab)
        assertEquals("555", after.dialpadNumber)
        assertEquals(RecentsFilter.SIP, after.recentsFilter)
    }

    @Test
    fun selectVisibleRecents_replacesSelectionExactly_notUnioned() {
        val after = richState(selectedRecentKeys = setOf("k1", "k2")).selectVisibleRecents(setOf("k3"))
        assertEquals(setOf("k3"), after.selectedRecentKeys)
    }

    @Test
    fun selectVisibleRecents_withAllVisibleKeys_selectsThemAll() {
        val after = richState(selectedRecentKeys = emptySet())
            .selectVisibleRecents(setOf("a", "b", "c"))
        assertEquals(setOf("a", "b", "c"), after.selectedRecentKeys)
    }

    @Test
    fun selectVisibleRecents_emptyVisibleSet_clearsSelection() {
        val after = richState().selectVisibleRecents(emptySet())
        assertEquals(emptySet<String>(), after.selectedRecentKeys)
    }

    @Test
    fun clearRecentSelection_clearsOnlySelection() {
        val before = richState()
        val after = before.clearRecentSelection()
        assertEquals(emptySet<String>(), after.selectedRecentKeys)
        assertEquals(MainTab.RECENTS, after.tab)
        assertEquals(true, after.showDialpad)
        assertEquals("555", after.dialpadNumber)
        assertEquals("thread-active", after.activeMessageThreadKey)
        assertEquals(existingPick, after.pendingLinePick)
        assertEquals(RecentsFilter.SIP, after.recentsFilter)
    }

    @Test
    fun clearRecentSelection_whenAlreadyEmpty_isNoOp() {
        val before = richState(selectedRecentKeys = emptySet())
        assertEquals(before, before.clearRecentSelection())
    }

    // ---------- dialpad open/close ----------

    @Test
    fun openDialpad_noNumber_clearsNumberAndShows() {
        // FAB semantics in the original: dialpadNumber = ""; showDialpad = true.
        val after = richState(showDialpad = false).openDialpad()
        assertEquals("", after.dialpadNumber)
        assertEquals(true, after.showDialpad)
    }

    @Test
    fun openDialpad_withNumber_setsNumberAndShows() {
        // Contact-card "open in dialpad" semantics in the original.
        val after = richState(showDialpad = false).openDialpad(number = "100")
        assertEquals("100", after.dialpadNumber)
        assertEquals(true, after.showDialpad)
    }

    @Test
    fun openDialpad_preservesTabThreadPendingFilterAndSelection() {
        val before = richState(tab = MainTab.CONTACTS, showDialpad = false)
        val after = before.openDialpad(number = "42")
        assertEquals(MainTab.CONTACTS, after.tab)
        assertEquals("thread-active", after.activeMessageThreadKey)
        assertEquals(existingPick, after.pendingLinePick)
        assertEquals(RecentsFilter.SIP, after.recentsFilter)
        assertEquals(setOf("k1", "k2"), after.selectedRecentKeys)
    }

    @Test
    fun closeDialpad_hidesDialpad_butPreservesNumber() {
        // Original onDismiss only set showDialpad = false; dialpadNumber survives
        // (it is rememberSaveable, so it also survives recreation).
        val after = richState(showDialpad = true).closeDialpad()
        assertEquals(false, after.showDialpad)
        assertEquals("555", after.dialpadNumber)
    }

    // ---------- message thread open/close/delete ----------

    @Test
    fun openMessageThread_setsActiveKey_only() {
        val before = richState(tab = MainTab.RECENTS, activeMessageThreadKey = null, showDialpad = true)
        val after = before.openMessageThread("thread-new")
        assertEquals("thread-new", after.activeMessageThreadKey)
        // Unlike an incoming thread event, tapping a conversation does not switch tabs.
        assertEquals(MainTab.RECENTS, after.tab)
        assertEquals(true, after.showDialpad)
        assertEquals("555", after.dialpadNumber)
    }

    @Test
    fun openMessageThread_replacesPreviousActiveKey() {
        val after = richState(activeMessageThreadKey = "thread-old").openMessageThread("thread-new")
        assertEquals("thread-new", after.activeMessageThreadKey)
    }

    @Test
    fun closeMessageThread_clearsActiveKey_preservesOthers() {
        val before = richState(tab = MainTab.MESSAGES)
        val after = before.closeMessageThread()
        assertNull(after.activeMessageThreadKey)
        assertEquals(MainTab.MESSAGES, after.tab)
        assertEquals("555", after.dialpadNumber)
        assertEquals(existingPick, after.pendingLinePick)
    }

    @Test
    fun closeMessageThread_whenNoneActive_staysNull() {
        val after = richState(activeMessageThreadKey = null).closeMessageThread()
        assertNull(after.activeMessageThreadKey)
    }

    @Test
    fun onConversationDeleted_matchingActiveKey_clearsActive() {
        val after = richState(activeMessageThreadKey = "thread-1").onConversationDeleted("thread-1")
        assertNull(after.activeMessageThreadKey)
    }

    @Test
    fun onConversationDeleted_nonMatchingKey_preservesActive() {
        val after = richState(activeMessageThreadKey = "thread-1").onConversationDeleted("thread-2")
        assertEquals("thread-1", after.activeMessageThreadKey)
    }

    @Test
    fun onConversationDeleted_keyComparisonIsExact_caseSensitive() {
        val after = richState(activeMessageThreadKey = "Thread-1").onConversationDeleted("thread-1")
        assertEquals("Thread-1", after.activeMessageThreadKey)
    }

    @Test
    fun onConversationDeleted_whenNoActiveThread_staysNull() {
        val after = richState(activeMessageThreadKey = null).onConversationDeleted("thread-1")
        assertNull(after.activeMessageThreadKey)
    }

    @Test
    fun onConversationDeleted_preservesTabDialpadFilterAndSelection() {
        val before = richState(tab = MainTab.MESSAGES, activeMessageThreadKey = "thread-1")
        val after = before.onConversationDeleted("thread-1")
        assertEquals(MainTab.MESSAGES, after.tab)
        assertEquals(true, after.showDialpad)
        assertEquals("555", after.dialpadNumber)
        assertEquals(RecentsFilter.SIP, after.recentsFilter)
        assertEquals(setOf("k1", "k2"), after.selectedRecentKeys)
    }

    // ---------- FAB action per tab ----------

    @Test
    fun fabAction_onMessagesTab_isComposeNewMessage() {
        assertEquals(MainFabAction.COMPOSE_NEW_MESSAGE, richState(tab = MainTab.MESSAGES).fabAction())
        assertEquals(
            MainFabAction.COMPOSE_NEW_MESSAGE,
            MainNavigationState(tab = MainTab.MESSAGES).fabAction()
        )
    }

    @Test
    fun fabAction_onEveryOtherTab_isOpenDialpad() {
        for (tab in listOf(MainTab.FAVORITES, MainTab.RECENTS, MainTab.CONTACTS)) {
            assertEquals("tab=$tab", MainFabAction.OPEN_DIALPAD, richState(tab = tab).fabAction())
        }
    }
}

/**
 * regression tests for shell feature boundaries, from the original
 * conditional rendering in MainActivity:
 *  - MessageThreadSheet shows only when a thread key is active AND that
 *    conversation actually exists;
 *  - the favorite editor shows when adding (showAddFavoriteDialog) OR editing
 *    (editingFavorite != null);
 *  - the line picker shows iff a pending pick exists; the dialpad sheet mirrors
 *    showDialpad; the FAB action derives from the current tab.
 */
class MainShellBoundariesTest {

    private fun plan(
        state: MainNavigationState = MainNavigationState(),
        showSettingsSheet: Boolean = false,
        hasSelectedContact: Boolean = false,
        hasConversationForActiveThread: Boolean = false,
        showNewMessageDialog: Boolean = false,
        showAddFavoriteDialog: Boolean = false,
        hasEditingFavorite: Boolean = false,
        strictErrorPresent: Boolean = false,
        videoUpgradeErrorPresent: Boolean = false
    ): MainShellPlan = MainShellFeatureBoundaries.plan(
        state = state,
        showSettingsSheet = showSettingsSheet,
        hasSelectedContact = hasSelectedContact,
        hasConversationForActiveThread = hasConversationForActiveThread,
        showNewMessageDialog = showNewMessageDialog,
        showAddFavoriteDialog = showAddFavoriteDialog,
        hasEditingFavorite = hasEditingFavorite,
        strictErrorPresent = strictErrorPresent,
        videoUpgradeErrorPresent = videoUpgradeErrorPresent
    )

    // ---------- message thread requires conversation present ----------

    @Test
    fun messageThread_shownWhenActiveKeyAndConversationPresent() {
        val state = MainNavigationState(activeMessageThreadKey = "thread-1")
        assertTrue(plan(state = state, hasConversationForActiveThread = true).showMessageThread)
    }

    @Test
    fun messageThread_hiddenWhenActiveKeyButConversationMissing() {
        val state = MainNavigationState(activeMessageThreadKey = "thread-1")
        assertEquals(false, plan(state = state, hasConversationForActiveThread = false).showMessageThread)
    }

    @Test
    fun messageThread_hiddenWhenNoActiveKey_evenIfConversationFlagSet() {
        // Both conditions are required; a present conversation alone is not enough.
        val state = MainNavigationState(activeMessageThreadKey = null)
        assertEquals(false, plan(state = state, hasConversationForActiveThread = true).showMessageThread)
    }

    @Test
    fun messageThread_hiddenWhenNeitherActiveNorConversation() {
        assertEquals(false, plan().showMessageThread)
    }

    // ---------- favorite editor OR logic ----------

    @Test
    fun favoriteEditor_shownWhenAdding() {
        assertTrue(plan(showAddFavoriteDialog = true, hasEditingFavorite = false).showFavoriteEditor)
    }

    @Test
    fun favoriteEditor_shownWhenEditing() {
        assertTrue(plan(showAddFavoriteDialog = false, hasEditingFavorite = true).showFavoriteEditor)
    }

    @Test
    fun favoriteEditor_shownWhenBothAddingAndEditing() {
        assertTrue(plan(showAddFavoriteDialog = true, hasEditingFavorite = true).showFavoriteEditor)
    }

    @Test
    fun favoriteEditor_hiddenWhenNeitherAddingNorEditing() {
        assertEquals(false, plan(showAddFavoriteDialog = false, hasEditingFavorite = false).showFavoriteEditor)
    }

    // ---------- passthroughs & derived fields ----------

    @Test
    fun plan_passthroughFlagsAreMirroredWhenAllTrue() {
        val state = MainNavigationState(
            tab = MainTab.MESSAGES,
            showDialpad = true,
            activeMessageThreadKey = "thread-1",
            pendingLinePick = PendingLinePick(number = "222", displayName = "Bob")
        )
        val result = plan(
            state = state,
            showSettingsSheet = true,
            hasSelectedContact = true,
            hasConversationForActiveThread = true,
            showNewMessageDialog = true,
            showAddFavoriteDialog = true,
            hasEditingFavorite = false,
            strictErrorPresent = true,
            videoUpgradeErrorPresent = true
        )
        assertEquals(MainTab.MESSAGES, result.tab)
        assertEquals(MainFabAction.COMPOSE_NEW_MESSAGE, result.fabAction)
        assertTrue(result.showDialpadSheet)
        assertTrue(result.showSettingsSheet)
        assertTrue(result.showContactCard)
        assertTrue(result.showLinePicker)
        assertTrue(result.showMessageThread)
        assertTrue(result.showNewMessageDialog)
        assertTrue(result.showFavoriteEditor)
        assertTrue(result.showStrictError)
        assertTrue(result.showVideoUpgradeError)
    }

    @Test
    fun plan_defaultsHideEverything_andDeriveFabFromDefaultTab() {
        val result = plan()
        assertEquals(MainTab.RECENTS, result.tab)
        assertEquals(MainFabAction.OPEN_DIALPAD, result.fabAction)
        assertEquals(false, result.showDialpadSheet)
        assertEquals(false, result.showSettingsSheet)
        assertEquals(false, result.showContactCard)
        assertEquals(false, result.showLinePicker)
        assertEquals(false, result.showMessageThread)
        assertEquals(false, result.showNewMessageDialog)
        assertEquals(false, result.showFavoriteEditor)
        assertEquals(false, result.showStrictError)
        assertEquals(false, result.showVideoUpgradeError)
    }

    @Test
    fun plan_linePickerShownIffPendingPickPresent() {
        val withPick = MainNavigationState(
            pendingLinePick = PendingLinePick(number = "1", displayName = "A")
        )
        assertTrue(plan(state = withPick).showLinePicker)
        assertEquals(false, plan(state = MainNavigationState()).showLinePicker)
    }

    @Test
    fun plan_dialpadSheetMirrorsShowDialpad_andFabMirrorsTab() {
        val shown = plan(state = MainNavigationState(tab = MainTab.CONTACTS, showDialpad = true))
        assertTrue(shown.showDialpadSheet)
        assertEquals(MainFabAction.OPEN_DIALPAD, shown.fabAction)

        val hidden = plan(state = MainNavigationState(tab = MainTab.MESSAGES, showDialpad = false))
        assertEquals(false, hidden.showDialpadSheet)
        assertEquals(MainFabAction.COMPOSE_NEW_MESSAGE, hidden.fabAction)
    }
}
