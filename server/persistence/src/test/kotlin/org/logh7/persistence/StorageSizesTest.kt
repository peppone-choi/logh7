package org.logh7.persistence

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.logh7.engine.*
import java.io.IOException
import java.nio.file.*
import kotlin.test.*

class StorageSizesTest {
    @TempDir lateinit var directory: Path
    private val stocks = PlanetStocks(1, 0, mapOf(1000 to PlanetStock(1000, 2, 0, 100, 200, 300)))

    @Test fun onlyTheLiveWorldSlotIsMeasured() {
        val world = directory.resolve("world"); val legacy = Files.writeString(directory.resolve("legacy"), "old")
        FileWorldStateStore(world).use { store ->
            store.saveWorld(emptyMap(), stocks)
            store.saveWorld(mapOf("pilot" to Navigator(1, 10000, Power.EMPIRE, 2487, 1, 1, 1)), stocks)
        }
        val slot = world.resolve("slot-" + Files.readString(world.resolve("CURRENT")).split('\t')[1])
        val sizes = StorageSizes.metrics(null, world, legacy, legacy)
        assertEquals(mapOf("navigation_file_bytes" to Files.size(slot.resolve("navigation.tsv")), "navigation_file_limit_bytes" to 32_000_000L,
            "planet_stock_file_bytes" to Files.size(slot.resolve("stocks.tsv")), "planet_stock_file_limit_bytes" to 32_000_000L), sizes)
        assertEquals(3L, StorageSizes.metrics(null, null, legacy, null).getValue("navigation_file_bytes"))
    }
    @Test fun missingStoresAreLeftOutAndAnEmptySessionHasNoJournal() {
        assertEquals(emptyMap(), StorageSizes.metrics(directory.resolve("none"), directory.resolve("none"), null, directory.resolve("none")))
        assertEquals(mapOf("session_journal_bytes" to 0L, "session_journal_limit_bytes" to FileSessionStore.JOURNAL_LIMIT_BYTES),
            StorageSizes.metrics(directory, null, null, null))
    }
    @Test fun aSessionFolderThatFailsWhileItIsListedIsLeftOut() {
        for (failure in listOf(DirectoryIteratorException(IOException("gone")), NoSuchFileException("gone")))
            assertEquals(emptyMap(), StorageSizes.metrics(directory, null, null, null) { throw failure })
    }
    @Test fun aNavigationFileThatCouldNotBeReadAgainIsRefusedWithoutReplacingTheLastOne() {
        val path = directory.resolve("navigation")
        val player = Navigator(1, 10000, Power.EMPIRE, 2487, 1, 1, 1)
        FileNavigationStore(path).use { store ->
            store.save(mapOf("pilot" to player))
            val course = TacticalMotion(2487, 100, TacticalPose(TacticalPoint(0f, 0f), 0f), 0f, 0f, List(32) { TacticalPoint(0f, 0f) })
            assertFailsWith<IllegalArgumentException> { store.save((1..90_000).associate { "pilot$it" to player.copy(characterId = it, motion = course) }) }
            assertEquals(mapOf("pilot" to player), store.load())
        }
    }
}
