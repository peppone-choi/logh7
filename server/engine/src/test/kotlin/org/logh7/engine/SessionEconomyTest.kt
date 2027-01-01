package org.logh7.engine

import org.junit.jupiter.api.Test
import org.logh7.engine.worldseed.AutomaticProductionSeedLoader
import org.logh7.engine.worldseed.SeedFaction
import kotlin.test.*

/**
 * Whole-session settlement and initial deployment audit over every place in the committed manual tables
 * (213 bases, 58 systems). The reviewed world file stays outside Git: grids are synthetic, and the first planet
 * of each system is habitable like prepare_world.py's design fallback. Nobody plays, fights or moves supplies.
 * Author: Peppone Choi.
 */
class SessionEconomyTest {
    private val rules = SessionRules.load()
    private val start = rules.startSeconds
    private val sessionDays = (rules.endSeconds - start) / 86_400
    private val galaxy = manualGalaxy()

    private fun manualGalaxy(): Galaxy {
        val starts = mapOf(Power.EMPIRE to 2487, Power.ALLIANCE to 2015)
        val policy = PlanetProductionPolicy()
        val empty = Galaxy(listOf(GalaxySystem(3, 2487, 4, "ヴァルハラ", 2), GalaxySystem(4, 2015, 4, "バーラト", 3)), emptyList(), starts)
        val aliases = UnitProduction(empty, policy.units, policy.economy, policy.maximumStock).names
        val fortresses = setOf("イゼルローン", "ガイエスブルク", "ガルミッシュ", "レンテンベルグ", "ダヤン・ハーン", "ルドミラ")
        val capitals = mapOf("ヴァルハラ" to (2487 to "オーディン"), "バーラト" to (2015 to "ハイネセン"))
        val systems = mutableListOf<GalaxySystem>()
        val bases = mutableListOf<GalaxyBase>()
        AutomaticProductionSeedLoader.load().entries.groupBy { it.starSystem }.entries.forEachIndexed { index, (system, rows) ->
            val capital = capitals[system]
            val grid = capital?.first ?: index
            systems += GalaxySystem(3 + index, grid, 4, system, if (rows.first().faction == SeedFaction.EMPIRE) 2 else 3)
            rows.map { aliases[it.planet] ?: it.planet }.distinct().forEachIndexed { ordinal, name ->
                val fortress = name in fortresses
                val habitable = if (capital != null) name == capital.second else ordinal == 0 && !fortress
                bases += GalaxyBase(1000 + bases.size, grid, if (fortress) 110 else if (habitable) 60 else 0,
                    if (fortress) 1 else 0, name, 0, 12f + 8 * ordinal, 86400, 0, 0f, 2f)
            }
        }
        return Galaxy(systems, bases, starts)
    }

    private fun required(kind: Int) = UnitSpecifications.ships.single { it.kind == kind }
        .number("必要乗組員ユニット数:必要乗組員ユニット数")

    @Test fun everyInitialOutfitHasWholeHullsRequiredCrewAndCarriedSupplies() {
        assertEquals(213, galaxy.bases.size)
        assertEquals(emptyList(), InitialOutfitDeployment(galaxy).unmapped)
        val stocks = PlanetProduction(galaxy, null, start, PlanetProductionPolicy()).settle(1, start)
        assertEquals(264, stocks.outfits.size)
        assertEquals(58, stocks.warehouses.size)
        for (country in listOf(CountryId(2), CountryId(3))) assertEquals(
            mapOf(OutfitKind.FLEET to 12, OutfitKind.PATROL to 60, OutfitKind.GROUND to 60),
            stocks.outfits.values.filter { it.country == country }.groupingBy { it.kind }.eachCount())
        val problems = mutableListOf<String>()
        for (outfit in stocks.outfits.values) {
            fun check(ok: Boolean, what: String) { if (!ok) problems += "${outfit.country.value}/${outfit.kind}/${outfit.number}: $what" }
            val ships = assertNotNull(outfit.activeShips).values
            val ground = outfit.activeGround?.values.orEmpty()
            check(stocks.bases.getValue(outfit.baseId).belongsTo(outfit.country), "foreign base")
            check(outfit.supplies > 0, "no supplies")
            if (outfit.kind == OutfitKind.GROUND) {
                check(ships.isEmpty() && ground.size == 5, "ground roster ${ground.size}")
                check(ground.all { it.strength == 1000 && it.base == outfit.baseId }, "weakened or misplaced troops")
                continue
            }
            check(ships.size == if (outfit.kind == OutfitKind.FLEET) 40 else 2, "ships ${ships.size}")
            check(ships.all { it.boats == 300 && it.damaged == 0 && it.unavailable == 0 }, "lost or damaged boats")
            check(ships.all { (it.supplies ?: 0) in 1..OutfitSupplies.unitCapacity(it) }, "unit without supplies")
            check(ships.sumOf { it.supplies ?: 0 } == outfit.supplies, "supply total")
            check(ships.all { required(it.stack.kind) > 0 }, "hull without a crew requirement")
            val crew = outfit.units.troops.filterKeys { !GroundUnits.isGround(it.kind) }.values.sum()
            check(crew == ships.sumOf { required(it.stack.kind) }, "crew $crew")
            // Craft belong to their carrier's specification; no separate craft stock exists to leave empty.
            if (outfit.kind == OutfitKind.FLEET) check(ships.any { StrategicAirTactics.carrier(it.stack.kind) }, "no embarked craft")
        }
        assertEquals(emptyList(), problems)
    }

    @Test fun aWholeSessionNeitherStarvesBasesNorOverflowsStocks() {
        val production = PlanetProduction(galaxy, null, start, PlanetProductionPolicy())
        val initial = production.settle(1, start)
        val capitals = CapitalProvisioning.capitals(galaxy, initial).values
        assertEquals(2, capitals.size)
        var previous = initial
        for (day in listOf(1L, 30L, 75L, 365L, sessionDays)) {
            val now = production.settle(1, start + day * 86_400)
            val (inhabited, outposts) = now.bases.values.partition { galaxy.conditions.getValue(it.baseId).habitability != 0 }
            fun people(stock: PlanetStock) = assertNotNull(stock.economy)
            val report = "day $day: outposts at the recruiting floor ${outposts.count { people(it).adults < 31_000 }}/${outposts.size}, " +
                "supplies inhabited ${inhabited.sumOf { it.supplies.toLong() }} outposts ${outposts.sumOf { it.supplies.toLong() }} " +
                "min ${now.bases.values.minOf { it.supplies }}, mineral min ${now.bases.values.minOf { it.mineral }}, " +
                "ships ${now.bases.values.sumOf { it.units.ships.values.sum() }} troops ${now.bases.values.sumOf { it.units.troops.values.sum() }}, " +
                "population ${now.bases.values.sumOf { people(it).population.toLong() }}, national ${now.nationalTreasuries}, " +
                "local max ${now.bases.values.maxOf { it.treasury }}, capital food ${capitals.map { now.bases.getValue(it).food }}"
            println(report)
            // evidence:guess — our own rule: automatic recruiting stops at 30,000 adults, so outposts keep producing.
            assertTrue(outposts.all { people(it).adults >= 30_000 }, report)
            // planet-economy.md reports these numbers; update both together.
            if (day == sessionDays) assertEquals(listOf(134_148_300L, 23_190L, 152_392L), listOf(outposts.sumOf { it.supplies.toLong() },
                now.bases.values.sumOf { it.units.ships.values.sum().toLong() },
                now.bases.values.sumOf { it.units.troops.values.sum().toLong() }), report)
            assertEquals(day, now.producedDays, report)
            for (stock in now.bases.values) {
                val base = galaxy.conditions.getValue(stock.baseId)
                val economy = people(stock)
                val recruited = stock.units.troops.values.sumOf { it.toLong() } * 1000
                // Hunger is the only settlement that lowers sentiment below the seed.
                assertEquals(base.approval to base.peace, economy.approval to economy.peace, "${stock.baseId} starved; $report")
                if (base.habitability == 0) assertEquals(base.population.toLong(), economy.population + recruited,
                    "${stock.baseId} lost people who were not recruited; $report")
                else assertTrue(economy.population + recruited > base.population, "${stock.baseId} shrank; $report")
                assertTrue(stock.supplies > 0, "${stock.baseId} has no supplies; $report")
                assertTrue(maxOf(stock.food, stock.mineral, stock.supplies) < Int.MAX_VALUE, "${stock.baseId} hit the stock limit; $report")
                assertTrue(stock.units.ships.values.all { it <= 218 }, "${stock.baseId} exceeds the warehouse row; $report")
            }
            for (id in capitals) assertTrue(now.bases.getValue(id).food > previous.bases.getValue(id).food, "capital food fell; $report")
            for (country in listOf(CountryId(2), CountryId(3))) assertTrue(now.nationalTreasuries.getValue(country) >
                (previous.nationalTreasuries[country] ?: 0), "upkeep outran income; $report")
            assertEquals(initial.outfits, now.outfits, "idle outfits changed; $report")
            previous = now
        }
    }
}
