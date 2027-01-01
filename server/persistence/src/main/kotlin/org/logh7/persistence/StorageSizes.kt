package org.logh7.persistence

import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.Path

/**
 * Current store sizes and their limits for the ops metrics, so operators are warned before a store refuses
 * to save. Reads file sizes only and never takes a store's lock; a file that is absent or being replaced is left out.
 */
object StorageSizes {
    fun metrics(session: Path?, world: Path?, navigation: Path?, stocks: Path?): Map<String, Long> =
        metrics(session, world, navigation, stocks, FileSessionStore::journalBytes)
    internal fun metrics(session: Path?, world: Path?, navigation: Path?, stocks: Path?, journalBytes: (Path) -> Long): Map<String, Long> = buildMap {
        if (session != null) try {
            put("session_journal_bytes", journalBytes(session))
            put("session_journal_limit_bytes", FileSessionStore.JOURNAL_LIMIT_BYTES)
        } catch (_: IOException) { } catch (_: DirectoryIteratorException) { }
        // With a world directory only the slot named by CURRENT is live; the two files are its import sources.
        val slot = world?.let(::activeSlot)
        measure("navigation_file", slot?.resolve("navigation.tsv") ?: navigation, FileNavigationStore.MAX_BYTES)
        measure("planet_stock_file", slot?.resolve("stocks.tsv") ?: stocks, FilePlanetStockStore.MAX_BYTES)
    }
    private fun activeSlot(world: Path): Path? = try {
        Files.readString(world.resolve("CURRENT")).split('\t').getOrNull(1)?.takeIf { it == "0" || it == "1" }?.let { world.resolve("slot-$it") }
    } catch (_: IOException) { null }
    private fun MutableMap<String, Long>.measure(name: String, path: Path?, limit: Int) {
        if (path == null) return
        val size = try { Files.size(path) } catch (_: IOException) { return }
        put("${name}_bytes", size); put("${name}_limit_bytes", limit.toLong())
    }
}
