package com.nuvio.tv.ui.screens.profile

import com.nuvio.tv.MainDispatcherRule
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.sync.ProfileSettingsSyncService
import com.nuvio.tv.core.sync.ProfileSyncService
import com.nuvio.tv.data.local.ProfileLockStateDataStore
import com.nuvio.tv.data.local.ThemeDataStore
import com.nuvio.tv.data.remote.supabase.AvatarRepository
import com.nuvio.tv.data.remote.supabase.ProfileBackgroundRepository
import com.nuvio.tv.data.repository.MemberAccessRepository
import com.nuvio.tv.domain.model.MemberAccess
import com.nuvio.tv.domain.model.UserProfile
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

/**
 * The kids lock follows the profile the editor is opened FROM, never the last-active profile.
 * The startup / Switch-profile picker is "nobody inside a profile", so a parent there can change
 * the flag even when a kids profile was the last one used. A backstop that read last-active state
 * would silently keep the old value — these tests fail on that.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ProfileKidsLockContextTest {
    @get:Rule val main = MainDispatcherRule()

    private val adult = UserProfile(1, "Parent", "#1E88E5")
    private val kid = UserProfile(2, "Kid", "#00FF00", isKids = true)
    private val profiles = MutableStateFlow(listOf(adult, kid))
    private val activeId = MutableStateFlow(kid.id) // a kids profile was the last one active
    private val saved = slot<UserProfile>()

    private fun vm(): ProfileSelectionViewModel {
        val manager = mockk<ProfileManager>(relaxed = true) {
            every { profiles } returns this@ProfileKidsLockContextTest.profiles
            every { activeProfileId } returns activeId
            coEvery { updateProfile(capture(saved)) } returns true
        }
        val sync = mockk<ProfileSyncService> {
            coEvery { pushToRemote() } returns Result.success(Unit)
            coEvery { pullProfileLockStates() } returns Result.success(emptyMap())
        }
        val memberAccess = mockk<MemberAccessRepository> { every { access } returns MutableStateFlow(MemberAccess.None) }
        val backgrounds = mockk<ProfileBackgroundRepository>(relaxed = true) {
            every { catalog } returns MutableStateFlow(emptyList())
        }
        val avatars = mockk<AvatarRepository>(relaxed = true) { coEvery { getAvatarCatalog(any()) } returns emptyList() }
        val locks = mockk<ProfileLockStateDataStore>(relaxed = true) { every { pinEnabled } returns flowOf(emptyMap()) }
        val themes = mockk<ThemeDataStore> { every { observeThemeForProfile(any()) } returns flowOf(null) }
        return ProfileSelectionViewModel(
            manager, sync, mockk<ProfileSettingsSyncService>(relaxed = true), avatars, backgrounds, memberAccess, locks, themes
        )
    }

    @Test
    fun `the picker is nobody's session even when a kids profile was last active`() {
        assertNull(
            "Selection mode -> no session profile",
            kidsEditorOpenedFrom(ProfileSelectionMode.Selection, profiles.value, activeProfileId = kid.id)
        )
        assertEquals(
            "Management mode -> the session's profile",
            kid,
            kidsEditorOpenedFrom(ProfileSelectionMode.Management, profiles.value, activeProfileId = kid.id)
        )
    }

    @Test
    fun `a save from the picker after a kids profile was last active applies the requested flag`() = runTest(main.dispatcher) {
        val vm = vm()
        runCurrent()
        val openedFrom = kidsEditorOpenedFrom(ProfileSelectionMode.Selection, profiles.value, activeId.value)

        vm.updateProfile(kid.copy(isKids = false), openedFrom)
        runCurrent()

        assertEquals("the parent's change is applied, not silently reverted", false, saved.captured.isKids)
    }

    @Test
    fun `a save from inside a kids session keeps the stored flag`() = runTest(main.dispatcher) {
        val vm = vm()
        runCurrent()
        val openedFrom = kidsEditorOpenedFrom(ProfileSelectionMode.Management, profiles.value, activeId.value)

        vm.updateProfile(kid.copy(isKids = false, name = "Renamed"), openedFrom)
        runCurrent()

        assertEquals("backstop keeps the stored flag", true, saved.captured.isKids)
        assertEquals("the rest of the edit still saves", "Renamed", saved.captured.name)
    }

    @Test
    fun `an adult session can mark a profile as kids`() = runTest(main.dispatcher) {
        activeId.value = adult.id
        val vm = vm()
        runCurrent()
        val openedFrom = kidsEditorOpenedFrom(ProfileSelectionMode.Management, profiles.value, activeId.value)

        vm.updateProfile(adult.copy(isKids = true), openedFrom)
        runCurrent()

        assertEquals("adult session -> requested flag applied", true, saved.captured.isKids)
    }
}
