package org.logh7.gateway

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.logh7.engine.*
import org.logh7.gateway.load.*
import org.logh7.protocol.*
import java.nio.ByteBuffer
import java.nio.file.Path
import kotlin.test.*

class MultiplayerPresenceTest {
    @Test fun facilityRefreshUsesTheCommittedClockAndOnlyReachesTheCurrentSystemAndGeneration() {
        val base = GalaxyBase(1000, 2487, 80, 0, "Home", 0, 20f, 86400, 0, 0f, 2f)
        val galaxy = Galaxy(listOf(GalaxySystem(3, 2487, 4, "Home", 2)), listOf(base),
            Power.entries.associateWith { base.grid })
        val world = WorldBootstrap(galaxy)
        val production = ProductionState(built = mapOf(base.id to 500L), destroyed = setOf(base.id))
        val stocks = PlanetStocks(1, 0, mapOf(base.id to PlanetStock(base.id, 2, 0, 0, 0, 0)),
            social = SocialState(production = production))
        val hub = GamePresence()
        val received = List(3) { mutableListOf<List<ByteArray>>() }
        val person = CharacterMessages.Generate(4, 10000, 2, 0, 0, "Pilot", "One", 30, 1, 1, 1000001,
            List(8) { 50 }, 0, 0, 0, 20, 0, 0, "Ship", 1)
        for ((index, location) in listOf(1L to 2487, 1L to 2488, 2L to 2487).withIndex()) {
            val id = 10000 + index
            hub.update(GamePresence.Member("viewer-$index", person.copy(id = id.toLong()),
                Navigator(location.first, id, Power.EMPIRE, location.second, 1000, 1000, 900), received[index]::add))
        }
        received.forEach { it.clear() }

        hub.refreshBaseFacilities(world, stocks, listOf(base.id), 500L)

        val packet = received[0].single().single()
        assertEquals(0x0321, opcode(packet))
        assertContentEquals(world.places(listOf(base.id), stocks, 500L), packet)
        assertTrue(packet.size > world.places(listOf(base.id), stocks, 499L).size)
        assertTrue(received.drop(1).all { it.isEmpty() })
    }

    @Test fun tacticalEndOnlyReachesTheMatchingLiveBattlefieldConnection() {
        val hub=GamePresence();val received=mutableListOf<List<ByteArray>>()
        val person=CharacterMessages.Generate(4,10000,2,0,0,"Pilot","One",30,1,1,1000001,
            List(8){50},0,0,0,20,0,0,"Ship",1)
        val player=Navigator(1,10000,Power.EMPIRE,2488,1000,1000,900,cpPaused=true)
        val viewer=GamePresence.Member("viewer",person,player,received::add)
        hub.update(viewer);received.clear()
        val end=TacticalEnd(1,10000,2488,"viewer")
        fun deliver(event:TacticalEnd,current:Navigator=player.copy(cpPaused=false))=
            hub.tacticalEnd(event,WorldSnapshot(1,0,navigators=mapOf("pilot" to current)))
        deliver(end,player)
        deliver(end,player.copy(grid=2489,cpPaused=false))
        for(stale in listOf(end.copy(generation=2),end.copy(character=10001),end.copy(grid=2487),end.copy(connection="old")))
            deliver(stale)
        assertTrue(received.isEmpty())
        deliver(end)
        val packet=received.single().single()
        assertEquals(0x0f1f,opcode(packet));assertEquals(0,packet[6].toInt())
        hub.update(viewer.copy(player=player.copy(cpPaused=false)));received.clear()
        deliver(end);assertTrue(received.isEmpty())
    }
    @Test fun waypointAccountingDoesNotRestartPeerPathButReplacementAndStopStillArrive() {
        val hub=GamePresence()
        val received=mutableListOf<List<ByteArray>>()
        val person=CharacterMessages.Generate(4,10000,2,0,0,"Pilot","One",30,1,1,1000001,
            List(8){50},0,0,0,20,0,0,"Ship",1)
        val player=Navigator(1,10000,Power.EMPIRE,2488,1000,1000,900,cpPaused=true,
            energy=TacticalEnergy(listOf(100)+List(10){0}))
        val viewer=GamePresence.Member("viewer",person,player,received::add)
        val peer=GamePresence.Member("peer",person.copy(id=10001),player.copy(characterId=10001),{})
        hub.update(viewer);hub.update(peer);received.clear()
        val motion=TacticalMotion(2488,100,TacticalPose(TacticalPoint(0f,0f),0f),1f,0f,
            listOf(TacticalPoint(0f,10f),TacticalPoint(0f,0f)),turnRate=TacticalMotion.NATIVE_TURN_RATE)
        val moving=peer.copy(player=peer.player.copy(motion=motion))
        hub.update(moving,100)
        assertEquals(listOf(0x0400),received.flatten().map(::opcode))
        val initial=received.single().single();hub.observeMotions("viewer",listOf(initial));received.clear()
        val progress=moving.copy(player=moving.player.copy(motion=motion.copy(reportedWaypoints=1)))
        hub.update(progress,115)
        assertTrue(received.isEmpty(),"Accounting alone must preserve the peer's existing native plan")
        hub.movement(TacticalMovement(generation=1,grid=2488,character=10001,unit=progress.player.unitId,seconds=115,
            recipients=mapOf(10000 to "viewer"),motion=progress.player.motion,waypoint=0))
        assertEquals(listOf(0x0423),received.flatten().map(::opcode))
        assertEquals(0,ByteBuffer.wrap(received.single().single()).get(30).toInt())
        received.clear()
        val replacement=progress.copy(player=progress.player.copy(motion=motion.copy(acceptedAt=116,velocity=0.5f)))
        hub.update(replacement,116)
        assertEquals(listOf(0x0400),received.flatten().map(::opcode));received.clear()
        val stopped=replacement.copy(player=replacement.player.copy(motion=motion.copy(acceptedAt=117,velocity=0f,
            waypoints=listOf(motion.origin.position))))
        hub.update(stopped,117)
        assertEquals(listOf(0x0400),received.flatten().map(::opcode))
    }
    @Test fun committedImpactsReachBothPowersInOrderButNeverAnOldConnectionOrGeneration() {
        val hub=GamePresence()
        val received=(0..4).associateWith {mutableListOf<List<ByteArray>>()}
        val person=CharacterMessages.Generate(4,10000,2,0,0,"Pilot","One",30,1,1,1000001,
            List(8){50},0,0,0,20,0,0,"Ship",1)
        for(i in 0..4) {
            val connection=listOf("own","enemy","stale","future","outside")[i]
            val power=if(i==1)Power.ALLIANCE else Power.EMPIRE
            hub.update(GamePresence.Member(connection,person.copy(id=10000L+i,power=if(i==1)3 else 2),
                Navigator(if(i==3)2 else 1,10000+i,power,if(i==4)2487 else 2488,1000,1000,900,cpPaused=true),
                received.getValue(i)::add))
        }
        received.values.forEach {it.clear()}
        val audience=mapOf(10000 to "own",10001 to "enemy",10002 to "new-connection",10003 to "future")
        for((sequence,target) in listOf(1L to 1,2L to 21))hub.combat(TacticalImpact(1,1010000,TacticalWeapon.BEAM,
            TacticalHit(sequence,2488,120*sequence,target,2),audience))
        for(i in 0..1)assertEquals(listOf(1,21),received.getValue(i).flatten().map {ByteBuffer.wrap(it).getInt(16)})
        for(i in 2..4)assertTrue(received.getValue(i).isEmpty())
    }
    @Test fun visiblePeerGetsActualArrivalWithoutAnEarlyBaseChangeOrFuelRefill() {
        val hub = GamePresence()
        val messages = mutableListOf<List<ByteArray>>()
        val character = CharacterMessages.Generate(4, 10000, 2, 0, 0, "Pilot", "One", 30, 1, 1, 1000001,
            List(8) { 50 }, 0, 0, 0, 20, 0, 0, "Ship", 1)
        val viewer = GamePresence.Member("viewer", character,
            Navigator(1, 10000, Power.EMPIRE, 2487, 1000, 1000, 900), messages::add)
        val peer = GamePresence.Member("peer", character.copy(id = 10001), viewer.player.copy(characterId = 10001), {})
        hub.update(viewer); hub.update(peer); messages.clear()
        val paying = peer.copy(player = peer.player.copy(mcp = 840))
        hub.update(paying, 1)
        assertEquals(listOf(0x0356), messages.flatten().map(::opcode))
        messages.clear()
        val arrived = paying.copy(player = paying.player.copy(baseId = 1049, mode = 4))
        hub.update(arrived, 28801)
        assertEquals(listOf(0x0325, 0x0b0b), messages.single().map(::opcode))
        val notification = ByteBuffer.wrap(messages.single().last())
        assertEquals(28801, notification.getInt(6)); assertEquals(10001, notification.getInt(10))
        assertEquals(1049, notification.getInt(14))
        messages.clear(); hub.update(arrived, 28802)
        assertTrue(messages.isEmpty())
        val assigned=arrived.copy(outfit=70000)
        hub.update(assigned,28803)
        assertEquals(listOf(0x0325),messages.single().map(::opcode))
        assertEquals(70000,ByteBuffer.wrap(messages.single().single()).getInt(19))
        messages.clear(); hub.update(assigned,28804)
        assertTrue(messages.isEmpty())
    }
    @Test fun officeRefreshPreservesCurrentLocationBalanceAndIgnoresOldGenerations() {
        val hub=GamePresence()
        val ownMessages=mutableListOf<List<ByteArray>>()
        val peerMessages=mutableListOf<List<ByteArray>>()
        val person=CharacterMessages.Generate(4,10001,2,0,0,"Target","Pilot",30,1,1,1000001,
            List(8){50},0,0,0,10,0,0,"Ship",1)
        val player=Navigator(1,10001,Power.EMPIRE,2487,777,666,555,baseId=1049,mode=4)
        hub.update(GamePresence.Member("target",person,player,ownMessages::add))
        hub.update(GamePresence.Member("viewer",person.copy(id=10002),player.copy(characterId=10002),peerMessages::add))
        ownMessages.clear();peerMessages.clear()
        val offices=listOf(BootstrapMessages.OfficeCard(55,1049))
        hub.refreshOffices(10001,2,offices,0)
        assertTrue(ownMessages.isEmpty());assertTrue(peerMessages.isEmpty())
        hub.refreshOffices(10001,1,offices,0)
        val expected=BootstrapMessages.changedCharacter(person,777,666,offices=offices)
        assertContentEquals(expected,ownMessages.single().single())
        assertContentEquals(expected,peerMessages.single().single())
        // The same state update has no extra location/unit notification after refreshing roles.
        peerMessages.clear()
        hub.update(GamePresence.Member("target",person,player,ownMessages::add,offices))
        assertTrue(peerMessages.isEmpty())
    }
    @Test fun peopleSharingARoomSeeEachOtherAcrossFactionsAndLoseVisibilityOnEitherExit() {
        val hub = GamePresence()
        val received = mutableListOf<List<ByteArray>>()
        val character = CharacterMessages.Generate(4, 10000, 2, 0, 0, "Alpha", "Pilot", 30, 1, 1, 1000001,
            List(8) { 50 }, 0, 0, 0, 20, 0, 0, "Ship", 1)
        val own = GamePresence.Member("first", character,
            Navigator(1, 10000, Power.EMPIRE, 2487, 1000, 1000, 1000, baseId = 1049, mode = 4, spotId = 10490404), received::add)
        val other = GamePresence.Member("other", character.copy(id = 10001, power = 3, face = 1000008),
            own.player.copy(characterId = 10001, country=Power.ALLIANCE.country,shipStyle=ShipStyleId.fromLegacy(Power.ALLIANCE), spotId = 10490605), {})
        hub.update(own)
        assertTrue(hub.update(other).peers.isEmpty())
        assertTrue(received.isEmpty())
        val met = other.copy(player = other.player.copy(spotId = own.player.spotId))
        val joined = hub.update(met)
        assertEquals(listOf(10000L), joined.peers.map { it.character.id })
        assertEquals(listOf(0x0b09, 0x0323, 0x0325, 0x0b0a), joined.refresh.map(::opcode))
        assertEquals(10001, ByteBuffer.wrap(received.single()[1]).getInt(6))
        assertContentEquals(hub.character(met, own), received.single()[1]) // Includes that person's actual face ID.
        received.clear()
        val left = hub.update(other)
        assertTrue(left.peers.isEmpty())
        assertEquals(listOf(0x0b08, 0x0b09, 0x0b0a), left.refresh.map(::opcode))
        assertEquals(1010001, ByteBuffer.wrap(received.single()[0]).getInt(7))
        // Identical spot numbers in another base, private owner, generation or grid do not match.
        for (player in listOf(met.player.copy(baseId = 1050), met.player.copy(spotOwner = 10001),
            met.player.copy(generation = 2), met.player.copy(grid = 2488))) {
            assertTrue(hub.update(met.copy(player = player)).peers.isEmpty())
        }
        hub.update(met)
        received.clear()
        hub.remove("other")
        assertEquals(1010001, ByteBuffer.wrap(received.single()[0]).getInt(7))
    }
    @TempDir lateinit var directory: Path
    private fun opcode(bytes: ByteArray) = ByteBuffer.wrap(bytes).getShort(4).toInt() and 65535
    private fun readThrough(client: SyntheticClient, end: Int): List<ByteArray> {
        val result = mutableListOf<ByteArray>()
        repeat(32) { val message = client.receive(); result += message; if (opcode(message) == end) return result }
        error("Transaction did not end")
    }
    private fun initialize(client: SyntheticClient): List<Long> {
        client.send(SyntheticClient.opcode(0x0f00))
        return readThrough(client, 0x0f01).filter { opcode(it) == 0x0323 }
            .map { ByteBuffer.wrap(it).getInt(6).toLong() }
    }
    private fun warp(client: SyntheticClient, id: Int, destination: Int): List<ByteArray> {
        val body = NavigationMessages.accepted(NavigationMessages.Warp(id, 59, destination, 0, 5), 0, 0, 0)
        client.send(body.copyOfRange(4, body.size))
        val result = readThrough(client, 0x0b07)
        assertEquals(listOf(0x0b01, 0x0356, 0x0325, 0x0317, 0x0b07), result.map(::opcode))
        return readThrough(client, 0x0b0a)
    }
    @Test fun twoEncryptedClientsShareEntryMovementDisconnectAndReconnectionWithoutMovingEachOther() {
        val galaxy = Galaxy(listOf(GalaxySystem(3, 2487, 4, "Empire"), GalaxySystem(4, 2015, 4, "Alliance")),
            emptyList(), mapOf(Power.EMPIRE to 2487, Power.ALLIANCE to 2015))
        LoadFixture(directory, 3, LoadMetrics(), galaxy).use { fixture ->
            val first = fixture.join(fixture.account(0), create = true, initialize = false).client
            assertEquals(listOf(10000L), initialize(first))
            val second = fixture.join(fixture.account(1), create = true, initialize = false).client
            assertEquals(listOf(10001L, 10000L), initialize(second))
            val joined = readThrough(first, 0x0b0a)
            assertEquals(listOf(0x0b09, 0x0323, 0x0325, 0x0b0a), joined.map(::opcode))
            assertEquals(10001, ByteBuffer.wrap(joined[1]).getInt(6))
            assertEquals(1010001,ByteBuffer.wrap(joined[2]).getInt(8))
            assertEquals(2487,ByteBuffer.wrap(joined[2]).getInt(15))

            val leftOnFirst = warp(first, 10000, 2488)
            assertEquals(listOf(0x0b08, 0x0b09, 0x0b0a), leftOnFirst.map(::opcode))
            assertEquals(1010001, ByteBuffer.wrap(leftOnFirst[0]).getInt(7))
            val leftOnSecond = readThrough(second, 0x0b0a)
            assertEquals(1010000, ByteBuffer.wrap(leftOnSecond[0]).getInt(7))
            assertEquals(2487, fixture.engine.snapshot().navigators.getValue(fixture.account(1)).grid)

            val metOnSecond = warp(second, 10001, 2488)
            assertEquals(listOf(0x0b09, 0x0323, 0x0325, 0x0b0a), metOnSecond.map(::opcode))
            val metOnFirst = readThrough(first, 0x0b0a)
            assertEquals(10001, ByteBuffer.wrap(metOnFirst[1]).getInt(6))
            assertEquals(0x0325, opcode(first.receive())) // The newly visible peer's unit position follows its import.
            assertEquals(960, fixture.engine.snapshot().navigators.getValue(fixture.account(0)).mcp)

            second.close()
            val disconnected = readThrough(first, 0x0b0a)
            assertEquals(1010001, ByteBuffer.wrap(disconnected[0]).getInt(7))
            fixture.awaitState(online = 1, connections = 1, participants = 2)
            val restored = fixture.join(fixture.account(1), create = false, initialize = false).client
            assertEquals(listOf(10001L, 10000L), initialize(restored))
            assertEquals(10001, ByteBuffer.wrap(readThrough(first, 0x0b0a)[1]).getInt(6))
            assertEquals(2488, fixture.engine.snapshot().navigators.getValue(fixture.account(1)).grid)

            val duplicate = fixture.join(fixture.account(1), create = false, initialize = false,
                rejection = LoginMessages.SessionRejection.ALREADY_ONLINE)
            assertFalse(duplicate.accepted)
            fixture.awaitState(online = 2, connections = 2, participants = 2)
            fixture.clock(first); fixture.clock(restored) // Independent cipher sequences still accept requests.
        }
    }
    @Test fun visibilityNeverCrossesFactionGenerationOrGridAndStaleCloseCannotRemoveReconnect() {
        val hub = GamePresence()
        val messages = mutableListOf<List<ByteArray>>()
        val generated = CharacterMessages.Generate(4, 10000, 2, 0, 0, "Alpha", "Pilot", 30, 1, 1, 1,
            List(8) { 50 }, 0, 0, 0, 20, 0, 0, "Ship", 1)
        val own = GamePresence.Member("first", generated, Navigator(1, 10000, Power.EMPIRE, 2487, 1000, 1000, 1000), messages::add)
        hub.update(own)
        for (player in listOf(own.player.copy(characterId = 10001, country=Power.ALLIANCE.country,shipStyle=ShipStyleId.fromLegacy(Power.ALLIANCE)),
            own.player.copy(characterId = 10002, generation = 2), own.player.copy(characterId = 10003, grid = 2488))) {
            assertTrue(hub.update(GamePresence.Member("other-${player.characterId}", generated.copy(id = player.characterId.toLong()), player, {})).peers.isEmpty())
        }
        assertTrue(messages.isEmpty())
        hub.remove("first")
        hub.update(own.copy(connection = "reconnected"))
        hub.remove("first")
        assertEquals(listOf(10000L), hub.update(own.copy(connection = "new", character = generated.copy(id = 10004),
            player = own.player.copy(characterId = 10004))).peers.map { it.character.id })
    }
    @Test fun sameGridRecoveryUpdatesOnlyTheChangedPeerAndDoesNotReimportTheRoster() {
        val hub = GamePresence()
        val received = mutableListOf<List<ByteArray>>()
        val generated = CharacterMessages.Generate(4, 10000, 2, 0, 0, "Alpha", "Pilot", 30, 1, 1, 1,
            List(8) { 50 }, 0, 0, 0, 20, 0, 0, "Ship", 1)
        val member = GamePresence.Member("first", generated,
            Navigator(1, 10000, Power.EMPIRE, 2487, 100, 200, 1000), {})
        hub.update(member)
        hub.update(member.copy(connection = "second", character = generated.copy(id = 10001),
            player = member.player.copy(characterId = 10001), send = received::add))
        assertTrue(hub.update(member.copy(player = member.player.copy(cpRecoveryAt = 7200))).refresh.isEmpty())
        assertTrue(received.isEmpty())
        assertTrue(hub.update(member.copy(player = member.player.copy(pcp = 175, mcp = 275, cpRecoveryAt = 7200))).refresh.isEmpty())
        assertEquals(listOf(0x0356), received.single().map(::opcode))
        assertEquals(10000, ByteBuffer.wrap(received.single().single()).getInt(7))
    }
}
