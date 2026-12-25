package app.collab

import androidx.lifecycle.SavedStateHandle
import app.collab.data.CollabRepository
import app.collab.data.CollabStateController
import app.collab.storage.CollabStorageException
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CollabStateControllerTest {
    @Test
    fun initialLoadSortsOpenedByLastOpenedThenUnopenedByCreatedOrSeen() = runTest {
        val openedOld = entry(
            id = "opened-old",
            createdAt = 100L,
            lastOpenedAt = 150L,
            lastSeenAt = 150L,
        )
        val openedNew = entry(
            id = "opened-new",
            createdAt = 100L,
            lastOpenedAt = 300L,
            lastSeenAt = 300L,
        )
        val unopenedNewest = entry(id = "unopened-newest", createdAt = 500L, lastSeenAt = 500L)
        val unopenedSeen = entry(id = "unopened-seen", createdAt = 200L, lastSeenAt = 400L)
        val unopenedOld = entry(id = "unopened-old", createdAt = 100L, lastSeenAt = 100L)
        val repository = FakeRepository(
            listOf(unopenedOld, openedOld, unopenedSeen, unopenedNewest, openedNew),
        )
        val controller = CollabStateController(repository, SavedStateHandle(), this, clock = { 1_000L })

        assertTrue(controller.uiState.value.loading)
        advanceUntilIdle()

        val state = controller.uiState.value
        assertFalse(state.loading)
        assertEquals(AppScreen.LIST, state.screen)
        assertNull(state.currentEntryId)
        assertEquals(
            listOf("opened-new", "opened-old", "unopened-newest", "unopened-seen", "unopened-old"),
            state.entries.map { it.id },
        )
    }

    @Test
    fun scanningValidUrlStoresExactRawUrlAndOpensWeb() = runTest {
        val repository = FakeRepository()
        val handle = SavedStateHandle()
        var now = 1_000L
        val controller = CollabStateController(repository, handle, this, clock = { now })
        advanceUntilIdle()

        controller.showScanner()
        advanceUntilIdle()
        assertEquals(AppScreen.SCANNER, controller.uiState.value.screen)

        val raw = "https://example.com/session/a%2Fb?q=1&q=2&q=1"
        now = 2_000L
        controller.onScanned(raw)
        advanceUntilIdle()

        val state = controller.uiState.value
        assertEquals(AppScreen.WEB, state.screen)
        assertEquals(AppScreen.WEB.name, handle.get<String>("screen"))
        val entry = requireNotNull(state.currentEntry)
        assertEquals(raw, entry.url)
        assertEquals(raw, repository.stored.single().url)
        assertEquals(entry.id, state.currentEntryId)
        assertEquals(entry.id, handle.get<String>("currentEntryId"))
        UUID.fromString(entry.id)
        assertEquals(2_000L, entry.createdAt)
        assertEquals(2_000L, entry.lastOpenedAt)
        assertEquals(2_000L, entry.lastSeenAt)
        assertNull(state.message)
        assertNull(state.storageError)
        assertOnlyNavigationKeys(handle)
    }

    @Test
    fun scanningPreservesRawUnicodeAndSecondFragmentHashByteForByte() = runTest {
        val repository = FakeRepository()
        val handle = SavedStateHandle()
        val controller = CollabStateController(repository, handle, this, clock = { 5_000L })
        advanceUntilIdle()

        val raw = "https://example.com/\u8def\u5f84/\u4f1a\u8bdd?\u952e=\u4e00&\u952e=\u4e8c#\u623f\u95f4%2F\u7532#\u4e59"
        controller.onScanned(raw)
        advanceUntilIdle()

        val entry = controller.uiState.value.currentEntry!!
        assertEquals(raw, entry.url)
        assertEquals(raw, repository.stored.single().url)
        assertEquals(AppScreen.WEB, controller.uiState.value.screen)
        assertOnlyNavigationKeys(handle)
        assertFalse(handle.valuesForTest().any { it.contains("example.com") || it.contains("\u623f\u95f4") })
    }

    @Test
    fun invalidScanStaysInScannerWithMessageAndDoesNotSave() = runTest {
        val repository = FakeRepository()
        val handle = SavedStateHandle()
        val controller = CollabStateController(repository, handle, this, clock = { 100L })
        advanceUntilIdle()

        controller.showScanner()
        advanceUntilIdle()

        val invalidUrls = listOf(
            "http://example.com/session#room",
            "https://user@example.com/session#room",
            "https://example.com/session path",
            "https:///session",
            "not a url",
        )
        for (bad in invalidUrls) {
            controller.onScanned(bad)
            advanceUntilIdle()
            val state = controller.uiState.value
            assertEquals(AppScreen.SCANNER, state.screen)
            assertNull(state.currentEntryId)
            assertEquals(UiText(R.string.error_invalid_url), state.message)
            assertTrue(state.entries.isEmpty())
        }
        assertTrue(repository.saveCalls.isEmpty())

        controller.consumeMessage()
        advanceUntilIdle()
        assertNull(controller.uiState.value.message)
        assertOnlyNavigationKeys(handle)
    }

    @Test
    fun duplicateScanSelectsExistingEntryWhileDistinctRawStringsStaySeparate() = runTest {
        val repository = FakeRepository()
        var now = 1_000L
        val controller = CollabStateController(repository, SavedStateHandle(), this, clock = { now })
        advanceUntilIdle()

        val raw = "https://example.com/session/a%2Fb?q=1#room"
        controller.onScanned(raw)
        advanceUntilIdle()
        val firstId = controller.uiState.value.currentEntryId!!
        assertEquals(1, repository.stored.size)

        now = 2_000L
        controller.showScanner()
        advanceUntilIdle()
        controller.onScanned(raw)
        advanceUntilIdle()

        var state = controller.uiState.value
        assertEquals(AppScreen.WEB, state.screen)
        assertEquals(1, state.entries.size)
        assertEquals(1, repository.stored.size)
        assertEquals(firstId, state.currentEntryId)
        assertEquals(1_000L, state.currentEntry!!.createdAt)
        assertEquals(2_000L, state.currentEntry!!.lastOpenedAt)
        assertEquals(2_000L, state.currentEntry!!.lastSeenAt)
        assertEquals(2, repository.saveCalls.size)

        val decodedVariant = "https://example.com/session/a/b?q=1#room"
        now = 3_000L
        controller.showScanner()
        advanceUntilIdle()
        controller.onScanned(decodedVariant)
        advanceUntilIdle()

        state = controller.uiState.value
        assertEquals(2, state.entries.size)
        assertEquals(setOf(raw, decodedVariant), state.entries.map { it.url }.toSet())
        assertEquals(decodedVariant, state.currentEntry!!.url)
        assertNotEquals(firstId, state.currentEntryId)
    }

    @Test
    fun openEntryUpdatesLastOpenedAndEntersWebAndUnknownIdIsIgnored() = runTest {
        val repository = FakeRepository(listOf(entry(id = "a", createdAt = 10L), entry(id = "b", createdAt = 20L)))
        var now = 100L
        val controller = CollabStateController(repository, SavedStateHandle(), this, clock = { now })
        advanceUntilIdle()

        controller.openEntry("missing")
        advanceUntilIdle()
        assertEquals(AppScreen.LIST, controller.uiState.value.screen)
        assertTrue(repository.saveCalls.isEmpty())

        now = 700L
        controller.openEntry("a")
        advanceUntilIdle()
        val state = controller.uiState.value
        assertEquals(AppScreen.WEB, state.screen)
        assertEquals("a", state.currentEntryId)
        assertEquals("a", state.currentEntry!!.id)
        assertEquals(700L, state.currentEntry!!.lastOpenedAt)
        assertEquals(700L, state.currentEntry!!.lastSeenAt)
        assertEquals(10L, state.currentEntry!!.createdAt)
        assertEquals(listOf("a", "b"), state.entries.map { it.id })
    }

    @Test
    fun renameAndPageTitleRespectDisplayPriorityAndNeverOverwriteCustomName() = runTest {
        val repository = FakeRepository(
            listOf(entry(id = "room", createdAt = 100L)),
        )
        var now = 1_000L
        val controller = CollabStateController(repository, SavedStateHandle(), this, clock = { now })
        advanceUntilIdle()

        controller.openEntry("room")
        advanceUntilIdle()
        controller.updatePageTitle("Standup Notes \u00B7 Example Site")
        advanceUntilIdle()

        var current = controller.uiState.value.currentEntry!!
        assertEquals("Standup Notes \u00B7 Example Site", current.pageTitle)
        assertNull(current.customName)
        assertEquals("Standup Notes \u00B7 Example Site", current.displayName)
        assertEquals("Standup Notes \u00B7 Example Site", repository.stored.single().pageTitle)

        controller.renameEntry("room", "  Design Sync  ")
        advanceUntilIdle()
        current = controller.uiState.value.currentEntry!!
        assertEquals("Design Sync", current.customName)
        assertEquals("Standup Notes \u00B7 Example Site", current.pageTitle)
        assertEquals("Design Sync", current.displayName)

        controller.updatePageTitle("Retro - Example Site")
        advanceUntilIdle()
        current = controller.uiState.value.currentEntry!!
        assertEquals("Design Sync", current.customName)
        assertEquals("Retro - Example Site", current.pageTitle)
        assertEquals("Design Sync", current.displayName)
        assertEquals("Retro - Example Site", repository.stored.single().pageTitle)

        controller.renameEntry("room", "   ")
        advanceUntilIdle()
        current = controller.uiState.value.currentEntry!!
        assertNull(current.customName)
        assertEquals("Retro - Example Site", current.pageTitle)
        assertEquals("Retro - Example Site", current.displayName)
        assertNull(repository.stored.single().customName)
    }

    @Test
    fun updatePageTitleOnlyAppliesToCurrentWebEntryAndIgnoresPlaceholderTitles() = runTest {
        val repository = FakeRepository(
            listOf(entry(id = "a", createdAt = 1L), entry(id = "b", createdAt = 2L)),
        )
        val controller = CollabStateController(repository, SavedStateHandle(), this, clock = { 500L })
        advanceUntilIdle()

        controller.updatePageTitle("Early - Example Site")
        advanceUntilIdle()
        assertNull(controller.uiState.value.entries.first { it.id == "a" }.pageTitle)
        assertTrue(repository.saveCalls.isEmpty())

        controller.openEntry("a")
        advanceUntilIdle()
        val ignored = listOf(
            "",
            "   ",
            "collab",
            "Collab",
            "WebView",
            "about:blank",
        )
        for (title in ignored) {
            controller.updatePageTitle(title)
            advanceUntilIdle()
        }
        assertNull(controller.uiState.value.entries.first { it.id == "a" }.pageTitle)
        assertNull(controller.uiState.value.entries.first { it.id == "b" }.pageTitle) // non-current
        assertEquals(1, repository.saveCalls.size) // only the openEntry save

        controller.updatePageTitle("Room A \u00B7 Example Site")
        advanceUntilIdle()
        assertEquals("Room A \u00B7 Example Site", controller.uiState.value.entries.first { it.id == "a" }.pageTitle)
        assertNull(controller.uiState.value.entries.first { it.id == "b" }.pageTitle)

        controller.showList()
        advanceUntilIdle()
        controller.updatePageTitle("After list \u00B7 Example Site")
        advanceUntilIdle()
        assertEquals("Room A \u00B7 Example Site", controller.uiState.value.entries.first { it.id == "a" }.pageTitle)

        controller.showScanner()
        advanceUntilIdle()
        controller.updatePageTitle("After scanner \u00B7 Example Site")
        advanceUntilIdle()
        assertEquals("Room A \u00B7 Example Site", controller.uiState.value.entries.first { it.id == "a" }.pageTitle)
    }

    @Test
    fun deletingCurrentEntryReturnsToListWhileDeletingOtherKeepsWebOpen() = runTest {
        val repository = FakeRepository(
            listOf(
                entry(id = "a", createdAt = 1L),
                entry(id = "b", createdAt = 2L),
                entry(id = "c", createdAt = 3L),
            ),
        )
        val handle = SavedStateHandle()
        val controller = CollabStateController(repository, handle, this, clock = { 100L })
        advanceUntilIdle()

        controller.openEntry("b")
        advanceUntilIdle()
        assertEquals(AppScreen.WEB, controller.uiState.value.screen)
        assertEquals("b", handle.get<String>("currentEntryId"))

        controller.deleteEntry("a")
        advanceUntilIdle()
        var state = controller.uiState.value
        assertEquals(AppScreen.WEB, state.screen)
        assertEquals("b", state.currentEntryId)
        assertEquals(listOf("b", "c"), state.entries.map { it.id })
        assertEquals(listOf("b", "c"), repository.stored.map { it.id })

        controller.deleteEntry("b")
        advanceUntilIdle()
        state = controller.uiState.value
        assertEquals(AppScreen.LIST, state.screen)
        assertNull(state.currentEntryId)
        assertNull(state.currentEntry)
        assertEquals(listOf("c"), state.entries.map { it.id })
        assertEquals(listOf("c"), repository.stored.map { it.id })
        assertEquals(AppScreen.LIST.name, handle.get<String>("screen"))
        assertNull(handle.get<String>("currentEntryId"))
        assertOnlyNavigationKeys(handle)
    }

    @Test
    fun savedStateRestoresWebOnlyWhenEntryExistsAndNeverRestoresScanner() = runTest {
        val existingId = UUID.randomUUID().toString()
        val existing = entry(id = existingId, createdAt = 10L)
        val repository = FakeRepository(listOf(existing))
        val webHandle = SavedStateHandle(
            mapOf("screen" to AppScreen.WEB.name, "currentEntryId" to existingId),
        )
        val webController = CollabStateController(repository, webHandle, this, clock = { 100L })
        advanceUntilIdle()
        var state = webController.uiState.value
        assertEquals(AppScreen.WEB, state.screen)
        assertEquals(existingId, state.currentEntryId)
        assertEquals(existing, state.currentEntry)
        assertOnlyNavigationKeys(webHandle)

        val missingId = UUID.randomUUID().toString()
        val missingHandle = SavedStateHandle(
            mapOf("screen" to AppScreen.WEB.name, "currentEntryId" to missingId),
        )
        val missingController = CollabStateController(repository, missingHandle, this, clock = { 100L })
        advanceUntilIdle()
        state = missingController.uiState.value
        assertEquals(AppScreen.LIST, state.screen)
        assertNull(state.currentEntryId)
        assertEquals(AppScreen.LIST.name, missingHandle.get<String>("screen"))
        assertNull(missingHandle.get<String>("currentEntryId"))
        assertOnlyNavigationKeys(missingHandle)

        val scannerHandle = SavedStateHandle(mapOf("screen" to AppScreen.SCANNER.name))
        val scannerController = CollabStateController(repository, scannerHandle, this, clock = { 100L })
        advanceUntilIdle()
        state = scannerController.uiState.value
        assertEquals(AppScreen.LIST, state.screen)
        assertNull(state.currentEntryId)
        assertFalse(state.loading)
        assertOnlyNavigationKeys(scannerHandle)
        assertEquals(AppScreen.LIST.name, scannerHandle.get<String>("screen"))
    }

    @Test
    fun savedStateHandleOnlyEverContainsScreenAndCurrentEntryId() = runTest {
        val repository = FakeRepository()
        val handle = SavedStateHandle()
        val controller = CollabStateController(repository, handle, this, clock = { 123L })
        advanceUntilIdle()

        val raw = "https://example.com/session/secret-token%2F1?token=secret#room-secret"
        controller.showScanner()
        advanceUntilIdle()
        controller.onScanned(raw)
        advanceUntilIdle()

        val id = controller.uiState.value.currentEntryId!!
        UUID.fromString(id)
        assertEquals(id, handle.get<String>("currentEntryId"))
        assertOnlyNavigationKeys(handle)

        controller.updatePageTitle("Secret Room \u00B7 Example Site")
        advanceUntilIdle()
        controller.renameEntry(id, "My Secret")
        advanceUntilIdle()
        assertOnlyNavigationKeys(handle)

        for (key in handle.keys()) {
            val value = handle.get<Any?>(key)?.toString() ?: continue
            assertFalse("SavedStateHandle leaked URL for key $key", value.contains("https://"))
            assertFalse("SavedStateHandle leaked URL for key $key", value.contains("secret"))
            assertFalse("SavedStateHandle leaked URL for key $key", value.contains("example.com"))
        }
    }

    @Test
    fun writeFailureKeepsStateReportsStorageErrorAndRetryClearsIt() = runTest {
        val repository = FakeRepository()
        repository.saveFailure = CollabStorageException(R.string.error_save_links_failed)
        val handle = SavedStateHandle()
        val controller = CollabStateController(repository, handle, this, clock = { 100L })
        advanceUntilIdle()

        controller.showScanner()
        advanceUntilIdle()
        val raw = "https://example.com/session#room"
        controller.onScanned(raw)
        advanceUntilIdle()

        var state = controller.uiState.value
        assertEquals(AppScreen.SCANNER, state.screen)
        assertNull(state.currentEntryId)
        assertTrue(state.entries.isEmpty())
        assertEquals(UiText(R.string.error_save_links_failed), state.storageError)
        assertTrue(repository.stored.isEmpty())

        repository.saveFailure = null
        controller.onScanned(raw)
        advanceUntilIdle()
        state = controller.uiState.value
        assertEquals(AppScreen.WEB, state.screen)
        assertNull(state.storageError)
        assertEquals(raw, state.currentEntry!!.url)
        assertEquals(raw, repository.stored.single().url)
    }

    @Test
    fun loadFailureReportsReadableErrorAndFallsBackToList() = runTest {
        val repository = FakeRepository(listOf(entry(id = "a")))
        repository.loadFailure = CollabStorageException(R.string.error_decrypt_links_failed)
        val handle = SavedStateHandle(
            mapOf("screen" to AppScreen.WEB.name, "currentEntryId" to "a"),
        )
        val controller = CollabStateController(repository, handle, this, clock = { 100L })
        advanceUntilIdle()

        val state = controller.uiState.value
        assertFalse(state.loading)
        assertEquals(AppScreen.LIST, state.screen)
        assertNull(state.currentEntryId)
        assertTrue(state.entries.isEmpty())
        assertEquals(UiText(R.string.error_decrypt_links_failed), state.storageError)
        assertEquals(AppScreen.LIST.name, handle.get<String>("screen"))
        assertNull(handle.get<String>("currentEntryId"))
        assertOnlyNavigationKeys(handle)
    }

    @Test
    fun concurrentDeleteAndScanAreSerializedWithoutLostWrites() = runTest {
        val seedA = entry(id = "a", url = "https://example.com/#a", createdAt = 1L)
        val seedB = entry(id = "b", url = "https://example.com/#b", createdAt = 2L)
        val repository = FakeRepository(listOf(seedA, seedB))
        val firstSaveStarted = CompletableDeferred<Unit>()
        val releaseFirstSave = CompletableDeferred<Unit>()
        repository.firstSaveStarted = firstSaveStarted
        repository.blockFirstSave = releaseFirstSave
        val controller = CollabStateController(repository, SavedStateHandle(), this, clock = { 1_000L })
        advanceUntilIdle()

        controller.deleteEntry("a")
        runCurrent()
        assertTrue(firstSaveStarted.isCompleted)

        val urlC = "https://example.com/#c"
        controller.onScanned(urlC)
        runCurrent()
        // The scan is queued behind the in-flight delete/save, not applied from stale state.
        assertFalse(controller.uiState.value.entries.any { it.url == urlC })

        releaseFirstSave.complete(Unit)
        advanceUntilIdle()

        val state = controller.uiState.value
        assertEquals(2, state.entries.size)
        assertEquals(setOf(seedB.id, state.currentEntryId), state.entries.map { it.id }.toSet())
        assertEquals(setOf(seedB.url, urlC), state.entries.map { it.url }.toSet())
        assertEquals(state.entries.map { it.id }.toSet(), repository.stored.map { it.id }.toSet())
        assertEquals(2, repository.saveCalls.size)
        assertEquals(listOf(seedB.id), repository.saveCalls[0].map { it.id })
        assertEquals(setOf(seedB.id, state.currentEntryId), repository.saveCalls[1].map { it.id }.toSet())
    }

    private fun entry(
        id: String,
        url: String = "https://example.com/#$id",
        createdAt: Long = 100L,
        lastOpenedAt: Long = 0L,
        lastSeenAt: Long = createdAt,
    ) = CollabEntry(
        id = id,
        url = url,
        createdAt = createdAt,
        lastOpenedAt = lastOpenedAt,
        lastSeenAt = lastSeenAt,
    )

    private fun assertOnlyNavigationKeys(handle: SavedStateHandle) {
        val allowed = setOf("screen", "currentEntryId")
        assertTrue("Unexpected SavedStateHandle keys: ${handle.keys()}", handle.keys().all { it in allowed })
    }

    private fun SavedStateHandle.valuesForTest(): List<String> =
        keys().mapNotNull { get<Any?>(it)?.toString() }

    private class FakeRepository(
        initial: List<CollabEntry> = emptyList(),
    ) : CollabRepository {
        var stored: List<CollabEntry> = initial.toList()
        var loadFailure: Throwable? = null
        var saveFailure: Throwable? = null
        var firstSaveStarted: CompletableDeferred<Unit>? = null
        var blockFirstSave: CompletableDeferred<Unit>? = null
        val saveCalls = mutableListOf<List<CollabEntry>>()
        private var saveIndex = 0

        override suspend fun load(): List<CollabEntry> {
            loadFailure?.let { throw it }
            return stored.toList()
        }

        override suspend fun save(entries: List<CollabEntry>) {
            val index = saveIndex++
            if (index == 0) {
                firstSaveStarted?.complete(Unit)
                blockFirstSave?.await()
            }
            saveFailure?.let { throw it }
            stored = entries.toList()
            saveCalls += entries.toList()
        }
    }
}
