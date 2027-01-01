package org.logh7.gateway

import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.logh7.engine.*
import org.logh7.gateway.load.*
import org.logh7.persistence.DirectorySync
import org.logh7.persistence.FileSessionStore
import org.logh7.persistence.FileWorldStateStore
import org.logh7.persistence.LiveStateBackup
import org.logh7.protocol.CharacterMessages
import org.logh7.protocol.NavigationMessages
import org.logh7.protocol.PlaceMessages
import kotlin.test.*

/**
 * 공지→입장 차단→저장→재시작→재개를 진행 중 명령이 있는 세션에서 실행하고, 재시작하지 않은 옆 세션과
 * 저장 상태 전체를 비교한다. 작성: Peppone Choi.
 */
class MaintenanceRestartWireTest {
    @TempDir lateinit var directory: Path

    /** When the server restarts, relative to each pending command. */
    enum class Stop { ACCEPTED, BEFORE_COMPLETION, BEFORE_COMPLETION_OFFLINE, COMPLETED }

    private val rules = SessionRules.load().copy(capacity = PLAYERS)
    private val empire = Power.EMPIRE.country
    private val accounts = (0 until PLAYERS).associate { "load-%03d".format(it) to "fixture" }
    private val galaxy = Galaxy(listOf(GalaxySystem(3, 2487, 4, "Home", 2), GalaxySystem(4, 2015, 4, "Alliance", 3),
        GalaxySystem(5, 2588, 4, "Colony", 2)), listOf(
        GalaxyBase(CAPITAL, 2487, 80, 0, Capital.EMPIRE.baseName, 0, 20f, 86400, 0, 0f, 2f),
        GalaxyBase(PROVINCE, 2487, 80, 0, "Province", 0, 30f, 86400, 0, 0f, 2f),
        GalaxyBase(COLONY, 2588, 80, 0, "Colony", 0, 20f, 86400, 0, 0f, 2f),
        GalaxyBase(1177, 2015, 80, 0, "Alliance", 0, 20f, 86400, 0, 0f, 2f)),
        mapOf(Power.EMPIRE to 2487, Power.ALLIANCE to 2015))

    private fun initialPlayers() = accounts.keys.withIndex().associate { (index, account) ->
        account to Navigator(1, 10000 + index, Power.EMPIRE, 2487, 1000, 1000, 1000,
            baseId = when (index) { PILOT -> 0; GOVERNOR -> PROVINCE; else -> CAPITAL },
            mode = if (index == PILOT) 5 else 1, cpRecoveryAt = rules.startSeconds)
    }

    private fun initialStocks(): PlanetStocks {
        val hull = UnitStack(ProductionUnits.definitions.first { it.ship && it.power == 2 && it.name.startsWith("輸送艦") }.kind)
        val ships = ActiveShipUnits(listOf(ActiveShipUnit(1, hull)))
        val fleet = OutfitStock(200, 2, OutfitKind.TRANSPORT, CAPITAL, 300, 10000 + PILOT,
            UnitInventory(ships = ships.quantities()), activeShips = ships, position = OutfitPosition(2487))
        val boats = TransportActions.boats(fleet)
        return PlanetStocks(1, 0, galaxy.bases.associate { base ->
            base.id to PlanetStock(base.id, if (base.id == 1177) 3 else 2, 0, 5000, 20_000, 30_000, treasury = 1000)
        }, mapOf(200 to fleet), mapOf(300 to OutfitWarehouse(300, 2, OutfitKind.TRANSPORT, CAPITAL, 200)),
            deploymentInitialized = true, nextShipId = 2, nationalTreasuries = mapOf(empire to 4000),
            strategic = StrategicState(
                people = mapOf(10000 + PILOT to StrategicPerson(rank = 5, money = 1000),
                    10000 + GOVERNOR to StrategicPerson(rank = 5, money = 2000),
                    10000 + MINISTER to StrategicPerson(rank = 2, influence = 10, money = 3000),
                    10000 + ABSENT to StrategicPerson(rank = 9, influence = 10, money = 4000),
                    10000 + CANDIDATE to StrategicPerson(rank = 4, influence = 10, money = 5000)),
                offices = listOf(OfficeHolding(54, PROVINCE, 10000 + GOVERNOR), OfficeHolding(17, CAPITAL, 10000 + MINISTER),
                    OfficeHolding(19, CAPITAL, 10000 + ABSENT), OfficeHolding(18, CAPITAL, 10000 + CANDIDATE)),
                transports = listOf(TransportPackage(1, empire, CAPITAL, COLONY, CARGO, carrier = 200, carrierBoats = boats)),
                lastTransportId = 1))
    }

    private fun code(packet: ByteArray) = ByteBuffer.wrap(packet).getShort(4).toInt() and 0xffff
    private fun until(client: SyntheticClient, opcode: Int): ByteBuffer {
        repeat(400) { val packet = client.receive(); if (code(packet) == opcode) return ByteBuffer.wrap(packet) }
        error("Missing 0x%04x".format(opcode))
    }

    /** One persistent session: real world slots, journal, character file and maintenance marker. */
    private inner class World(val id: Int, val name: String, private val registry: GameSessionDirectory) : AutoCloseable {
        private val root = Files.createDirectories(directory.resolve(name))
        private val characters = root.resolve("characters.properties")
        private var token = 0
        private var clients = emptyMap<Int, SyntheticClient>()
        private lateinit var store: FileWorldStateStore
        private lateinit var fixture: LoadFixture
        var elapsed = 0L
            private set

        init {
            val creation = CharacterCreation(characters)
            val ship = checkNotNull(Flagships.find(3))
            for ((index, account) in accounts.keys.withIndex()) {
                val rank = initialStocks().strategic.people.getValue(10000 + index).rank!!
                assertTrue(creation.carry(account, CharacterProfile(CharacterMessages.Generate(4, 10000L + index, 2, 0, 0,
                    "Pilot$index", "Test", 30, 1, 1, 1000001, List(8) { 50 }, 0, 0, 0, rank, ship.type, ship.kind, "Ship$index", 1),
                    empire, ShipStyleId("empire"))))
            }
            FileWorldStateStore(root.resolve("world")).use { it.saveWorld(initialPlayers(), initialStocks()) }
            open()
            connect()
        }

        private fun open() {
            store = FileWorldStateStore(root.resolve("world"))
            val session = FileSessionStore(root.resolve("session"), rules, directorySync = DirectorySync.FILE_CONTENTS_ONLY)
            fixture = LoadFixture(root, PLAYERS, LoadMetrics(), galaxy, ticking = false, stockStore = store.stockStore,
                navigationStore = store.navigationStore, worldStateCommitter = store, sessionDurability = session,
                sessionDirectory = registry, sessionId = id, sessionName = name, accountSource = accounts,
                maintenanceStateFile = root.resolve("session.maintenance"))
        }

        private fun connect() {
            clients = listOf(PILOT, GOVERNOR, MINISTER, CANDIDATE).associateWith { index ->
                fixture.join(fixture.account(index), create = false, initialize = false).client.also { client ->
                    client.send(SyntheticClient.opcode(0x0f00)); until(client, 0x0f01)
                    client.send(SyntheticClient.opcode(0x0f02)); until(client, 0x0f03)
                }
            }
            clock()
        }

        fun clock() = clients.values.forEach { it.send(SyntheticClient.opcode(0x0300)); until(it, 0x0301) }
        fun players() = store.loadNavigation()
        fun stocks() = checkNotNull(store.loadStocks())
        fun player(index: Int) = players().getValue(fixture.account(index))
        fun offices(index: Int) = OrganizationalOfficePolicy(galaxy).held(stocks(), 10000 + index).map { it.card }.sorted()

        private fun <T> quiesced(action: () -> T): T = runBlocking {
            val result = CompletableDeferred<T>()
            fixture.engine.submit(WorldCommand.Quiesce(action, result))
            result.await()
        }

        /** Reaches [seconds] after the session start minus [early] real milliseconds. */
        fun advance(seconds: Long, early: Long = 0) {
            elapsed = seconds * 1000 / rules.speed - early
            runBlocking { fixture.engine.submit(WorldCommand.AdvanceTo(elapsed)) }
            quiesced {}
            clock()
        }

        /** The documented maintenance order; [whileClosed] runs in the restarted world before anyone may return. */
        fun maintain(whileClosed: World.() -> Unit = {}) {
            assertEquals(clients.size, fixture.gateway.operatorNotice("점검 공지"))
            assertTrue(fixture.gateway.maintenance.setClosed(true))
            val backup = LiveStateBackup(characters, root.resolve("world"), root.resolve("session"),
                directory.resolve("$name-backup-${token++}"), 1)
            assertTrue(Files.isDirectory(backup.finish(quiesced { backup.copy() })))
            val before = players() to stocks()
            fixture.close(); store.close(); clients = emptyMap()
            open()
            assertTrue(fixture.gateway.maintenance.closed())
            assertEquals(before, players() to stocks(), "A stopped and reopened world keeps every saved value")
            assertEquals(elapsed * rules.speed / 1000, fixture.engine.snapshot().session!!.gameSeconds - rules.startSeconds)
            assertEquals(PLAYERS - 1, fixture.engine.snapshot().session!!.participants)
            SyntheticClient(fixture.loginPort, LoadMetrics()).use { login ->
                login.send(SyntheticClient.login(fixture.account(PILOT), "fixture"))
                assertEquals(0x7002, ByteBuffer.wrap(login.receive(false)).short.toInt())
            }
            whileClosed()
            assertTrue(fixture.gateway.maintenance.setClosed(false))
            connect()
        }

        /** Sends one native strategy command; [cost] is the whole CP it may take, zero when it must be refused. */
        private fun command(index: Int, command: Int, card: Int, value: Int, cost: Int, target: Int = 0, argument: Int = 0,
            amount: Int = 0, base: Int = 0) {
            val before = player(index)
            val client = clients.getValue(index)
            val tag = ++token
            client.send(ByteBuffer.allocate(31).putShort(0x1200).putInt(10000 + index).putShort(0x7f00).putShort(command.toShort())
                .putShort(card.toShort()).putShort(value.toShort()).putInt(target).put(0).putInt(argument).putShort(amount.toShort())
                .putInt(base).putShort(tag.toShort()).array())
            var reply = until(client, 0x1200)
            while (reply.capacity() < 35 || reply.getShort(33).toInt() != tag) reply = until(client, 0x1200)
            val status = reply.getShort(16).toInt()
            if (cost == 0) assertNotEquals(0, status, "command $command must not run twice") else assertEquals(0, status, "command $command")
            until(client, 0x1201); until(client, 0x0356)
            val after = player(index)
            assertEquals(before.pcp + before.mcp - cost, after.pcp + after.mcp, "CP of command $command")
        }

        fun warp() {
            val packet = NavigationMessages.accepted(NavigationMessages.Warp(10000 + PILOT, 59, 2588, 0, 5), 0, 0, 0)
            clients.getValue(PILOT).send(packet.copyOfRange(4, packet.size)); until(clients.getValue(PILOT), 0x0b01)
            until(clients.getValue(PILOT), 0x0356)
        }
        fun dock() {
            val packet = PlaceMessages.docked(PlaceMessages.Dock(10000 + PILOT, 59, COLONY, 4), 0, 0, 0)
            clients.getValue(PILOT).send(packet.copyOfRange(4, packet.size)); until(clients.getValue(PILOT), 0x0325)
            clock()
        }
        fun order(cost: Int) = command(GOVERNOR, ProductionActions.SHIP, 54, SHIP, cost)
        fun unload(cost: Int) = command(PILOT, TransportActions.LOAD, 44, 0, cost, target = 1, argument = 200)
        fun orderResignation() = command(MINISTER, ProposalActions.OPEN, 17, ProposalActions.RESIGNATION, 40,
            target = 10000 + ABSENT, argument = 19)
        fun proposeAppointment(card: Int, seat: Int) = command(CANDIDATE, ProposalActions.OPEN, 18, ProposalActions.APPOINTMENT, 80,
            target = 10000 + MINISTER, argument = 17, amount = card, base = seat)
        fun approve(mail: Int, cost: Int) = command(MINISTER, ProposalActions.REPLY, 0, Proposals.APPROVE, cost, target = mail)

        override fun close() { try { fixture.close() } finally { store.close() } }
    }

    @ParameterizedTest @EnumSource(Stop::class)
    fun restartedCommandsFinishOnceAndMatchTheNeighbourThatKeptRunning(stop: Stop) {
        val registry = GameSessionDirectory()
        World(1, "Alpha", registry).use { alpha -> World(2, "Beta", registry).use { beta ->
            val worlds = listOf(alpha, beta)
            fun same(moment: String) {
                // Spent CP becomes experience whenever a world next advances; settle both before comparing them.
                worlds.forEach { it.clock() }
                assertEquals(beta.players(), alpha.players(), "$moment: CP, position and navigation work")
                assertEquals(beta.stocks(), alpha.stocks(), "$moment: money, warehouses, cargo, offices and orders")
            }
            /** Restarts only Alpha; Beta's connections answer and its saved world stays untouched. */
            fun restart(whileClosed: World.() -> Unit = {}) {
                val neighbour = beta.players() to beta.stocks()
                alpha.maintain {
                    beta.clock()
                    assertEquals(neighbour, beta.players() to beta.stocks())
                    whileClosed()
                }
                assertEquals(neighbour, beta.players() to beta.stocks())
            }
            fun accepted() { same("accepted"); if (stop == Stop.ACCEPTED) { restart(); same("reopened after acceptance") } }
            fun completeAt(seconds: Long) {
                if (stop == Stop.BEFORE_COMPLETION || stop == Stop.BEFORE_COMPLETION_OFFLINE) {
                    worlds.forEach { it.advance(seconds, early = 1) }
                    same("just before completion")
                    if (stop == Stop.BEFORE_COMPLETION_OFFLINE) {
                        // The command comes due in the restarted world before its owner can sign in again.
                        restart { advance(seconds) }
                        beta.advance(seconds)
                    } else restart()
                }
                worlds.forEach { it.advance(seconds) }
                same("completed")
                if (stop == Stop.COMPLETED) { restart(); same("reopened after completion") }
            }

            // Warp with cargo aboard, a ship order, an order to an absent officer and a proposal are all pending at once.
            val vacancy = ProposalActions.vacancies(galaxy, alpha.stocks(), 10000 + MINISTER, 2, 2, 10000 + CANDIDATE, 4)
                .first { it.first !in setOf(17, 18, 19) }
            for (world in worlds) {
                world.warp(); world.order(80); world.orderResignation(); world.proposeAppointment(vacancy.first, vacancy.second)
                assertEquals(2588, world.player(PILOT).warpTarget)
                assertEquals(920, world.player(PILOT).mcp)
                assertEquals(1, world.stocks().social.production.orders.size)
                assertEquals(2, world.stocks().social.proposals.mails.count { it.pending })
            }
            accepted()
            worlds.forEach { it.order(0) }

            completeAt(HOUR)
            for (world in worlds) {
                val pilot = world.player(PILOT)
                assertEquals(2588, pilot.grid); assertNull(pilot.warpTarget); assertEquals(1L, pilot.moves)
                assertEquals(OutfitPosition(2588), world.stocks().outfits.getValue(200).position)
                assertEquals(200, world.stocks().strategic.transports.single().carrier)
                assertEquals(960, world.player(ABSENT).mcp, "the absent officer pays its half once")
                assertEquals(emptyList(), world.offices(ABSENT))
                world.dock()
                assertEquals(COLONY, world.player(PILOT).dockTarget)
            }
            accepted()

            completeAt(9 * HOUR)
            for (world in worlds) {
                assertEquals(COLONY, world.player(PILOT).baseId)
                val colony = world.stocks().bases.getValue(COLONY).supplies
                world.unload(160)
                assertEquals(colony + CARGO, world.stocks().bases.getValue(COLONY).supplies)
                assertTrue(world.stocks().strategic.transports.isEmpty())
                val mail = world.stocks().social.proposals.mails.single { it.pending }
                world.approve(mail.id, 80)
                assertEquals(listOf(18, vacancy.first).sorted(), world.offices(CANDIDATE))
            }
            accepted()
            val approved = alpha.stocks().social.proposals.mails.single { it.command == ProposalActions.APPOINTMENT }.id
            worlds.forEach { it.unload(0); it.approve(approved, 0) }

            worlds.forEach { it.advance(29 * HOUR) } // Crosses a daily production, tax and treasury settlement.
            val ships = beta.stocks().bases.getValue(PROVINCE).units.ships[UnitStack(SHIP)] ?: 0
            completeAt(30 * HOUR)
            for (world in worlds) {
                assertEquals(ships + 1, world.stocks().bases.getValue(PROVINCE).units.ships[UnitStack(SHIP)])
                assertTrue(world.stocks().social.production.orders.isEmpty())
            }
            worlds.forEach { it.advance(49 * HOUR) }
            same("two days later")
            assertEquals(2L, alpha.stocks().producedDays)
        } }
    }

    private companion object {
        const val PLAYERS = 5
        const val PILOT = 0
        const val GOVERNOR = 1
        const val MINISTER = 2
        const val ABSENT = 3
        const val CANDIDATE = 4
        const val CAPITAL = 1049
        const val COLONY = 1050
        const val PROVINCE = 1051
        const val CARGO = 700
        const val HOUR = 3600L
        const val SHIP = 56 // 駆逐艦Ⅰ, 30 game hours.
    }
}
