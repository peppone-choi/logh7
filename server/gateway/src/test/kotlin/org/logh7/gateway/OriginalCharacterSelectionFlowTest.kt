package org.logh7.gateway

import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.logh7.engine.*
import kotlin.test.*

/** 원작 인물의 응모, 추첨, NPC 출항, 첫 입장과 재시작을 한 월드에서 확인한다. 작성: Peppone Choi. */
class OriginalCharacterSelectionFlowTest {
    @TempDir lateinit var directory: Path
    private class TestClock(var time: Long = 1000) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = Instant.ofEpochMilli(time)
    }
    private val office = OriginalStartingOffice.REINHARD_FLEET_2
    private val galaxy = Galaxy(listOf(GalaxySystem(3,2487,4,"Home",2),GalaxySystem(4,2488,4,"Front",3)),
        listOf(GalaxyBase(office.baseId,2487,80,0,"Home",0,20f,86400,0,0f,2f)),Power.entries.associateWith {2487})
    private val rules = SessionRules.load()
    private val selection = CharacterCreation.CountrySelection(office.country,2,ShipStyleId("empire"))

    private inner class World {
        val clock = TestClock()
        val file: Path = directory.resolve("characters.properties")
        val stack = UnitStack(32)
        /** The unattended fleet has already booked a sortie against the enemy in the neighbouring system. */
        var stocks = PlanetStocks(1,0,mapOf(office.baseId to PlanetStock(office.baseId,2,0,100000,100000,100000)),
            outfits=mapOf(office.fleetId to OutfitStock(office.fleetId,2,OutfitKind.FLEET,office.baseId,10,number=office.fleetNumber,
                units=UnitInventory(mapOf(stack to 1)),activeShips=ActiveShipUnits(listOf(ActiveShipUnit(1,stack))),
                position=OutfitPosition(2487,office.baseId),
                strategy=NpcStrategicState(rules.startSeconds+21600,2488,rules.startSeconds+3600))),
            warehouses=mapOf(10 to OutfitWarehouse(10,2,OutfitKind.FLEET,office.baseId,office.fleetId)),
            deploymentInitialized=true,nextShipId=3)
        var players = mapOf("enemy" to Navigator(1,10000,Power.ALLIANCE,2488,1000,1000,1000,hull=FlagshipHull(89,0)))
        var session = DurableWorldState(SessionSimulation(rules).also {it.join("enemy",Power.ALLIANCE,false,"enemy")}.exportState())
        var failWorld = false
        val movements = mutableListOf<NpcStrategicMovement>()
        val fleet get() = stocks.outfits.getValue(office.fleetId)
        private val published = PublishedOriginalCandidates(CharacterCreation.originalDefinitions()).also {
            it.publish(listOf(OriginalCandidateEdit(1003,1,OriginalCandidateProfile("Fixture","Commander",26,office.rank,
                List(8) {50},startingOffice=office),office.country)))
        }
        fun creation(engine: WorldEngine? = null) = CharacterCreation(file,clock,60_000,publishedOriginals=published,
            worldOccupiedOriginals={engine?.snapshot()?.navigators.orEmpty().values.map {it.characterId.toLong()}.filter {it<10_000}.toSet()})

        suspend fun run(block: suspend (WorldEngine,CharacterCreation,CoroutineScope)->Unit) = coroutineScope {
            val scope = CoroutineScope(SupervisorJob()+Dispatchers.Default)
            val engine = WorldEngine(scope,rules,ticking=false,galaxy=galaxy,
                durability=object:SessionDurability {
                    override fun load()=session
                    override fun commit(action:SessionAction,transition:SessionTransition) {session=transition.state}
                    override fun close() {}
                },
                navigationStore=object:NavigationStore {
                    override fun load()=players
                    override fun save(players:Map<String,Navigator>) {this@World.players=players}
                },
                stockStore=object:PlanetStockStore {
                    override fun load()=stocks
                    override fun save(stocks:PlanetStocks) {this@World.stocks=stocks}
                },
                worldStateCommitter=WorldStateCommitter {next,inventory->
                    if(failWorld)throw java.io.IOException("disk")
                    players=next.toMap();stocks=checkNotNull(inventory)
                },npcPolicy=NpcTacticalPolicy(strategic=true))
            val characters = creation(engine)
            engine.provideOriginalBerthClaims {characters.originalBerthClaims()}
            engine.observeStrategicMovements(movements::add)
            try {block(engine,characters,scope)} finally {engine.drainAndClose();scope.cancel()}
        }
        suspend fun advanceTo(engine: WorldEngine,gameSeconds: Long) {
            engine.submit(WorldCommand.AdvanceTo(gameSeconds*1000/rules.speed))
            engine.synchronizeTime()
        }
        fun join(engine: WorldEngine,scope: CoroutineScope,account: String,profile: CharacterProfile): Admission =
            EngineGameAdmission(engine,scope).join(account,profile,"play",1).get(10,TimeUnit.SECONDS)
        fun enter(engine: WorldEngine,scope: CoroutineScope,account: String,profile: CharacterProfile): CompletableFuture<NavigationResult> =
            EngineGameNavigation(engine,scope).apply(NavigationRequest(account,profile.character.id.toInt(),profile.country,"play",1,
                shipKind=profile.character.shipKind,shipStyle=profile.shipStyle,initializeOriginal=true,
                rank=profile.character.rank,startingOffice=profile.startingOffice))
    }

    @Test fun oneWinnerTakesTheHeldFleetOnceAcrossAFailedCommitAndRestarts(): Unit = runBlocking {
        val world = World()
        val start = world.fleet
        world.creation().let {
            it.apply("first",listOf(1003),selection)
            it.apply("second",listOf(1003),selection)
        }
        world.clock.time += 60_000
        lateinit var winner: String
        world.run {engine,characters,scope->
            // The departure tick itself is the first lookup after the deadline and must see the winner's claim.
            world.advanceTo(engine,3600)
            assertEquals(start.position,world.fleet.position)
            assertEquals(0,world.fleet.commanderId)
            assertTrue(world.movements.isEmpty())
            winner = characters.profiles().entries.single().key
            val profile = characters.profiles().getValue(winner)
            assertEquals(1003L,profile.character.id)
            assertEquals(Admission.ACCEPTED,world.join(engine,scope,winner,profile))
            world.failWorld = true
            assertFails {world.enter(engine,scope,winner,profile).get(10,TimeUnit.SECONDS)}
            assertEquals(0,world.fleet.commanderId)
            assertTrue(winner !in world.players)
        }
        world.failWorld = false
        val loser = listOf("first","second").single {it!=winner}
        world.run {engine,characters,scope->
            assertEquals(setOf(winner),characters.profiles().keys)
            assertTrue(characters.candidates(loser,selection).none {it.character.id==1003L})
            assertFailsWith<IllegalArgumentException> {characters.apply(loser,listOf(1003),selection)}
            val profile = characters.profiles().getValue(winner)
            assertEquals(Admission.ACCEPTED,world.join(engine,scope,winner,profile))
            val entered = assertNotNull(world.enter(engine,scope,winner,profile).get(10,TimeUnit.SECONDS).player)
            assertEquals(office.baseId,entered.baseId)
            assertEquals(1003,world.fleet.commanderId)
            assertEquals(start.position,world.fleet.positionIn(galaxy))

            // With the claim expired and its commander offline, the strategic AI must not resume the old sortie.
            world.clock.time += 60_000
            assertTrue(characters.originalBerthClaims().isEmpty())
            engine.submit(WorldCommand.Disconnect(winner,"play"))
            world.advanceTo(engine,7*3600)
            assertEquals(1003,world.fleet.commanderId)
            assertEquals(start.position,world.fleet.positionIn(galaxy))
            assertNull(world.fleet.strategy)
            assertTrue(world.movements.isEmpty())
        }
        world.run {engine,characters,scope->
            val profile = characters.profiles().getValue(winner)
            assertEquals(Admission.ACCEPTED,world.join(engine,scope,winner,profile))
            assertEquals(office.baseId,world.enter(engine,scope,winner,profile).get(10,TimeUnit.SECONDS).player?.baseId)
            assertEquals(1003,world.fleet.commanderId)
            assertEquals(1,world.players.values.count {it.characterId==1003})
            assertTrue(world.movements.isEmpty())
        }
    }

    @Test fun anUnsavedSettlementWaitsWithoutStoppingTheWorld(): Unit = runBlocking {
        val world = World()
        world.stocks = world.stocks.copy(outfits=mapOf(office.fleetId to world.fleet.copy(strategy=NpcStrategicState(rules.startSeconds+21600))))
        world.creation().apply("first",listOf(1003),selection)
        world.clock.time += 60_000
        world.run {engine,characters,_->
            val saved = Files.readAllBytes(world.file)
            Files.delete(world.file)
            // A directory with contents cannot be replaced by the character file.
            Files.createFile(Files.createDirectory(world.file).resolve("blocked"))
            world.advanceTo(engine,60)
            assertEquals(EngineHealth.RUNNING,engine.health())
            assertEquals(60L,engine.snapshot().session!!.elapsedGameSeconds)
            assertEquals(listOf(1003L),characters.entries("first"))
            assertNull(characters.character("first"))
            Files.delete(world.file.resolve("blocked"));Files.delete(world.file)
            Files.write(world.file,saved)
            world.advanceTo(engine,120)
            assertEquals(setOf("first"),characters.profiles().keys)
            assertEquals(EngineHealth.RUNNING,engine.health())
        }
        assertEquals(1003L,world.creation().character("first")?.id)
    }
}
