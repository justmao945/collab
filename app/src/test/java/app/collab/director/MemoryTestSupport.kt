package app.collab.director

import app.collab.FakeMemoryDao
import app.collab.data.MemoryStore
import app.collab.data.SettingsStore

internal fun testMemoryStore(settings: SettingsStore, clock: () -> Long): MemoryStore =
    MemoryStore(FakeMemoryDao(), settings, clock)
