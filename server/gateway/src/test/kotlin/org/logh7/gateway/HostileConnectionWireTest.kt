package org.logh7.gateway

import java.io.IOException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.logh7.engine.*
import org.logh7.gateway.load.*
import kotlin.test.*

/** One connection that competes, floods or stops reading must not harm the world or its neighbours. Author: Peppone Choi. */
class HostileConnectionWireTest {
    @TempDir lateinit var directory: Path
    private val galaxy = Galaxy(listOf(GalaxySystem(3, 2487, 4, "Here", 2)), listOf(
        GalaxyBase(SOURCE, 2487, 80, 0, Capital.EMPIRE.baseName, 0, 20f, 86400, 0, 0f, 2f),
        GalaxyBase(PROVINCE, 2487, 80, 0, "Province", 0, 20f, 86400, 0, 0f, 2f)), Power.entries.associateWith { 2487 })

    private inner class State : WorldStateCommitter {
        @Volatile var players = (0..1).associate { "load-%03d".format(it) to Navigator(1, 10000 + it, Power.EMPIRE, 2487, 1000, 1000, 1000,
            baseId = SOURCE, mode = 4, cpRecoveryAt = SessionRules.load().startSeconds) }
        private val hull = UnitStack(ProductionUnits.definitions.first { it.ship && it.power == 2 && it.name.startsWith("輸送艦") }.kind)
        private fun transport(index: Int) = ActiveShipUnits(listOf(ActiveShipUnit(1 + index, hull))).let { ships ->
            OutfitStock(200 + index, 2, OutfitKind.TRANSPORT, SOURCE, 300 + index, 10000 + index,
                UnitInventory(ships = ships.quantities()), activeShips = ships)
        }
        @Volatile var stocks = PlanetStocks(1, 0, mapOf(SOURCE to PlanetStock(SOURCE, 2, 0, 5000, 200, 300, treasury = 1000),
            PROVINCE to PlanetStock(PROVINCE, 2, 0, 100, 200, 300, treasury = 1000)),
            (0..1).associate { 200 + it to transport(it) },
            (0..1).associate { 300 + it to OutfitWarehouse(300 + it, 2, OutfitKind.TRANSPORT, SOURCE, 200 + it) },
            deploymentInitialized = true, nextShipId = 3,
            strategic = StrategicState(people = mapOf(10000 to StrategicPerson(rank = 5, money = 1000)),
                offices = listOf(OfficeHolding(54, PROVINCE, 10000)),
                transports = (1..ROUNDS).map { TransportPackage(it, CountryId(2), SOURCE, PROVINCE, 10) }, lastTransportId = ROUNDS))
        val navigation = object : NavigationStore {
            override fun load() = players
            override fun save(players: Map<String, Navigator>) { this@State.players = players }
        }
        val inventory = object : PlanetStockStore {
            override fun load() = stocks
            override fun save(stocks: PlanetStocks) { this@State.stocks = stocks }
        }
        override fun saveWorld(navigation: Map<String, Navigator>, inventory: PlanetStocks?) {
            players = navigation; stocks = checkNotNull(inventory)
        }
    }
    private fun world(state: State, block: (LoadFixture) -> Unit) = LoadFixture(directory.resolve("world"), 2, LoadMetrics(), galaxy,
        ticking = false, navigationStore = state.navigation, stockStore = state.inventory, worldStateCommitter = state).use(block)
    private fun until(client: SyntheticClient, opcode: Int): ByteBuffer {
        repeat(5000) {
            val packet = ByteBuffer.wrap(client.receive())
            if (packet.getShort(4).toInt() and 0xffff == opcode) return packet
        }
        error("Missing 0x%04x".format(opcode))
    }
    private fun enter(f: LoadFixture, index: Int) = f.join(f.account(index), create = false, initialize = false).client.also {
        it.send(SyntheticClient.opcode(0x0f00)); until(it, 0x0f01)
    }
    private fun clock(client: SyntheticClient) { client.send(SyntheticClient.opcode(0x0300)); until(client, 0x0301) }
    private fun command(character: Int, command: Int, card: Int, value: Int, target: Int, argument: Int, amount: Int, base: Int) =
        ByteBuffer.allocate(31).putShort(0x1200).putInt(character).putShort(0x7f00).putShort(command.toShort()).putShort(card.toShort())
            .putShort(value.toShort()).putInt(target).put(0).putInt(argument).putShort(amount.toShort()).putInt(base).putShort(0).array()

    @Test fun twoConnectionsClaimingTheSameCargoAtOnceHaveOneWinnerAndOneExplainedRefusal() {
        val state = State()
        world(state) { f ->
            val clients = (0..1).map { enter(f, it) }
            for (pack in 1..ROUNDS) {
                val barrier = CyclicBarrier(2)
                val before = state.players.values.sumOf { it.pcp + it.mcp }
                val statuses = clients.mapIndexed { index, client -> CompletableFuture.supplyAsync {
                    barrier.await(5, TimeUnit.SECONDS)
                    client.send(command(10000 + index, TransportActions.LOAD, 44, 1, pack, 200 + index, 0, 0))
                    until(client, 0x1200).getShort(16).toInt().also { until(client, 0x1201); until(client, 0x0356) }
                } }.map { it.get(20, TimeUnit.SECONDS) }
                assertEquals(setOf(0, StrategyActionRejection.QUOTE_CHANGED.ordinal + 1), statuses.toSet(), "package $pack")
                val winner = statuses.indexOf(0)
                assertEquals(200 + winner, state.stocks.strategic.transports.single { it.id == pack }.carrier)
                assertEquals(160, before - state.players.values.sumOf { it.pcp + it.mcp }, "only the winner pays")
            }
            clients.forEach(::clock)
        }
    }

    @Test fun aReceiverThatStopsReadingIsDroppedWhileItsNeighbourAndTheWorldContinue() {
        world(State()) { f ->
            val reader = enter(f, 0)
            enter(f, 1)
            val text = "가".repeat(60)
            var bursts = 0
            while (f.account(1) in f.gateway.playerConnections().values) {
                assertTrue(bursts++ < 4000, "the blocked connection was never closed")
                repeat(50) { f.gateway.operatorNotice(text) }
                clock(reader)
            }
            assertEquals(1, f.gateway.counters.notificationOverflow.get())
            f.await("the dropped player is offline") { f.engine.snapshot().session!!.online == 1 }
            runBlocking { f.engine.submit(WorldCommand.AdvanceTo(1000)) }
            f.await("the world clock advanced") { f.engine.snapshot().session!!.gameSeconds > SessionRules.load().startSeconds }
            assertEquals(EngineHealth.RUNNING, f.engine.health())
            clock(reader)
            clock(enter(f, 1))
        }
    }

    @Test fun malformedOversizedAndUnauthorizedRequestsNeverChangeOrStopTheWorld() {
        val state = State()
        world(state) { f ->
            val owner = enter(f, 0)
            clock(owner)
            val player = state.players.getValue(f.account(0))
            val stocks = state.stocks
            var intruder = enter(f, 1)
            var refused = 0; var closed = 0
            fun attack(name: String, body: ByteArray) {
                val kept = try {
                    intruder.send(body, SyntheticClient.opcode(0x0300)); until(intruder, 0x0301); true
                } catch (failure: SocketTimeoutException) { throw AssertionError("$name left the connection hanging", failure) }
                catch (_: IOException) { false }
                if (kept) refused++ else {
                    closed++
                    intruder.close()
                    f.await("$name closed only its own connection") { f.engine.snapshot().session!!.online == 1 }
                    intruder = enter(f, 1)
                }
                assertEquals(EngineHealth.RUNNING, f.engine.health(), name)
                val after = state.stocks
                assertEquals(stocks.bases, after.bases, name); assertEquals(stocks.outfits, after.outfits, name)
                assertEquals(stocks.warehouses, after.warehouses, name)
                assertEquals(stocks.strategic.offices, after.strategic.offices, name)
                assertEquals(stocks.strategic.transports, after.strategic.transports, name)
                assertEquals(stocks.strategic.people[10000], after.strategic.people[10000], name)
                assertEquals(player, state.players.getValue(f.account(0)), name)
            }
            for (opcode in OPCODES) {
                val head = SyntheticClient.opcode(opcode)
                attack("empty 0x%04x".format(opcode), head)
                attack("all ones 0x%04x".format(opcode), head + ByteArray(62) { -1 })
                attack("long 0x%04x".format(opcode), head + ByteArray(8000) { 0x7f })
            }
            for (number in 0..100) {
                attack("extreme command $number", command(10001, number, -1, -1, Int.MAX_VALUE, Int.MIN_VALUE, -1, -1))
                // The intruder names the owner's office card, outfit, package and base.
                attack("borrowed command $number", command(10001, number, 54, 0, if (number == TransportActions.LOAD) 1 else 200, 200, 1, PROVINCE))
            }
            attack("loading onto another commander's outfit", command(10001, TransportActions.LOAD, 44, 1, 1, 200, 0, 0))
            for (number in listOf(ProductionActions.SHIP, TransportActions.LOAD, ProposalActions.OPEN))
                attack("another character's command $number", command(10000, number, 54, 0, 1, 200, 1, PROVINCE))
            assertTrue(refused > 0 && closed > 0, "refused=$refused closed=$closed")
            clock(owner); clock(intruder)
        }
    }

    private companion object {
        const val SOURCE = 1049
        const val PROVINCE = 1050
        const val ROUNDS = 6
        val OPCODES = listOf(0x0000, 0x0200, 0x0203, 0x0205, 0x031e, 0x0320, 0x0322, 0x0326, 0x032a, 0x032c, 0x032e, 0x0330, 0x0336,
            0x033a, 0x033e, 0x0344, 0x0348, 0x034a, 0x034e, 0x0354) + (0x0400..0x0422) + listOf(0x0707, 0x0708, 0x0709, 0x0a00,
            0x0b00, 0x0b01, 0x0b02, 0x0b03, 0x0b04, 0x0b05, 0x0b06, 0x0c01, 0x0c02, 0x0c05, 0x0c0b, 0x0e00, 0x0f00, 0x0f02, 0x0f04,
            0x0f06, 0x0f08, 0x0f0b, 0x0f0c, 0x0f0d, 0x0f0e, 0x0f0f, 0x0f10, 0x0f11, 0x0f12, 0x0f13, 0x0f14, 0x0f18, 0x0f1a, 0x0f1c,
            0x0f1d, 0x1000, 0x1004, 0x1006, 0x1008, 0x1200, 0x2003, 0x2009, 0xffff)
    }
}
