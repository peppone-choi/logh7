package org.logh7.gateway

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.logh7.engine.*
import org.logh7.gateway.load.*
import org.logh7.protocol.*
import java.nio.ByteBuffer
import java.nio.file.Path
import kotlin.test.*

class CharacterInformationTest {
    @TempDir lateinit var directory: Path
    private val character = CharacterMessages.Generate(4,10000,2,0,0,"Viewer","Pilot",30,1,1,1000001,
        List(8) { 50 },0,0,0,20,0,0,"Ship",1)
    @Test fun profileVisibilityMatchesCurrentRoomFactionGenerationAndConnectionMembership() {
        val hub = GamePresence()
        val own = GamePresence.Member("viewer",character,
            Navigator(1,10000,Power.EMPIRE,2487,1000,1000,1000,baseId=1049,mode=4,spotId=10490003),{})
        val peer = own.copy(connection="peer",character=character.copy(id=10001,power=3),
            player=own.player.copy(characterId=10001,country=Power.ALLIANCE.country,shipStyle=ShipStyleId.fromLegacy(Power.ALLIANCE)))
        hub.update(own); hub.update(peer)
        assertEquals(own,hub.detail("viewer",10000)); assertEquals(peer,hub.detail("viewer",10001))
        assertNull(hub.detail("forged",10001)); assertNull(hub.detail("viewer",99999))
        for (player in listOf(peer.player.copy(spotId=10490004),peer.player.copy(spotOwner=10001),
            peer.player.copy(baseId=1050),peer.player.copy(grid=2488),peer.player.copy(generation=2),
            peer.player.copy(spotId=0))) {
            hub.update(peer.copy(player=player)); assertNull(hub.detail("viewer",10001))
        }
        val friendly = peer.copy(character=peer.character.copy(power=2),player=peer.player.copy(country=Power.EMPIRE.country,shipStyle=ShipStyleId.fromLegacy(Power.EMPIRE),spotId=0))
        hub.update(friendly); assertEquals(friendly,hub.detail("viewer",10001))
        hub.remove("peer"); assertNull(hub.detail("viewer",10001))
        hub.remove("viewer"); assertNull(hub.detail("viewer",10000))
    }
    @Test fun anInfiltratorsProfileShowsOnlyTheIdentityTheRoomSees() {
        val hub=GamePresence()
        val own=GamePresence.Member("viewer",character,
            Navigator(1,10000,Power.EMPIRE,2487,1000,1000,1000,baseId=1049,mode=4,spotId=10490003),{})
        val spy=own.copy(connection="spy",character=character.copy(id=10001,power=3,surname="Spy"),
            player=own.player.copy(characterId=10001,country=Power.ALLIANCE.country,shipStyle=ShipStyleId.fromLegacy(Power.ALLIANCE)),
            offices=listOf(BootstrapMessages.OfficeCard(190,2000)),outfit=133)
        hub.update(own);hub.update(spy)
        hub.disguise={id->if(id==10001)"Alias" to 2 else null}
        val seen=assertNotNull(hub.detail("viewer",10001))
        assertEquals(listOf("Alias","",2),listOf(seen.character.surname,seen.character.givenName,seen.character.power))
        assertTrue(seen.offices.isEmpty());assertEquals(0,seen.outfit)
        assertEquals(spy,hub.detail("spy",10001)) // One's own profile stays true.
        hub.disguise={null}
        assertEquals(spy,hub.detail("viewer",10001))
    }
    @Test fun aPersonOfAnotherCountryNeverReceivesPersonalStrategyValues() {
        val hub=GamePresence();val foreign=mutableListOf<ByteArray>();val friendly=mutableListOf<ByteArray>()
        val rich=character.copy(money=7000,merit=40,ai=List(6){1},experience=List(8){9})
        val own=GamePresence.Member("self",rich,
            Navigator(1,10000,Power.EMPIRE,2487,900,800,1000,baseId=1049,mode=4,spotId=10490003,returnBase=1049),{})
        val enemy=GamePresence.Member("enemy",character.copy(id=10001,power=3),
            own.player.copy(characterId=10001,country=Power.ALLIANCE.country,shipStyle=ShipStyleId.fromLegacy(Power.ALLIANCE)),{foreign+=it})
        val ally=GamePresence.Member("ally",character.copy(id=10002),own.player.copy(characterId=10002),{friendly+=it})
        hub.update(enemy);hub.update(ally);foreign.clear();friendly.clear()
        hub.update(own)
        fun record(messages:List<ByteArray>,code:Int)=messages.filter {opcode(it)==code && ByteBuffer.wrap(it).getInt(if(code==0x0356)7 else 6)==10000}
        val public=BootstrapMessages.character(character.copy(merit=40),0,0,10490003)
        assertContentEquals(public,record(foreign,0x0323).single())
        assertContentEquals(BootstrapMessages.character(rich,900,800,10490003,0,1049),record(friendly,0x0323).single())
        foreign.clear();friendly.clear()
        // Spending CP is news only for the same country.
        hub.update(own.copy(player=own.player.copy(mcp=640)))
        assertTrue(record(foreign,0x0356).isEmpty())
        assertContentEquals(BootstrapMessages.changedCharacter(rich,900,640,10490003,0,1049),record(friendly,0x0356).single())
        foreign.clear()
        hub.update(own.copy(character=rich.copy(merit=41),player=own.player.copy(mcp=640)))
        assertContentEquals(BootstrapMessages.changedCharacter(character.copy(merit=41),0,0,10490003),record(foreign,0x0356).single())
    }
    @Test fun originalPortraitRequiresTheSameLiveRoomEvenForFriendlyCharacters() {
        val hub=GamePresence()
        val own=GamePresence.Member("viewer",character,
            Navigator(1,10000,Power.EMPIRE,2487,1000,1000,1000,baseId=1049,mode=4,spotId=10490003,spotOwner=10000),{})
        val peer=own.copy(connection="peer",character=character.copy(id=1001,power=3,generated=false),
            player=own.player.copy(characterId=1001,country=Power.ALLIANCE.country))
        hub.update(own);hub.update(peer)
        assertEquals(peer.character,hub.spotPortrait("viewer",1001))
        assertNull(hub.spotPortrait("viewer",10000))
        assertNull(hub.spotPortrait("forged",1001))
        hub.update(peer.copy(character=peer.character.copy(generated=true)))
        assertNull(hub.spotPortrait("viewer",1001))
        for(player in listOf(peer.player.copy(spotId=10490004),peer.player.copy(spotOwner=1001),
            peer.player.copy(baseId=1050),peer.player.copy(grid=2488),peer.player.copy(generation=2),
            peer.player.copy(spotId=0))) {
            hub.update(peer.copy(player=player.copy(country=Power.EMPIRE.country)))
            assertNull(hub.spotPortrait("viewer",1001))
        }
        hub.update(peer);hub.remove("peer")
        assertNull(hub.spotPortrait("viewer",1001))
    }
    private fun opcode(bytes: ByteArray) = ByteBuffer.wrap(bytes).getShort(4).toInt() and 65535
    private fun through(client: SyntheticClient, end: Int): ByteArray {
        repeat(64) { val message=client.receive(); if (opcode(message)==end) return message }
        error("Missing reply $end")
    }
    private fun query(client: SyntheticClient, id: Int): ByteArray {
        client.send(ByteBuffer.allocate(6).putShort(0x354).putInt(id).array())
        return through(client,0x355)
    }
    @Test fun sameRoomPortraitCrossesTheEncryptedConnectionAndStopsAfterDeparture() {
        val home=GalaxyBase(1049,2487,80,0,Capital.EMPIRE.baseName,0,20f,86400,0,0f,2f)
        val galaxy=Galaxy(listOf(GalaxySystem(3,2487,4,"Home")),listOf(home),
            mapOf(Power.EMPIRE to 2487,Power.ALLIANCE to 2487))
        val now=SessionRules.load().startSeconds
        val room=10490003
        val original=OriginalCharacterMessages.localCandidates.first().character.copy(generated=false)
        val definitions=CharacterCreation.originalDefinitions()
        val image=ByteArray(4096){90}
        val portraits=PublishedOriginalCandidates(definitions)
        portraits.publish(listOf(OriginalCandidateEdit(original.id,1,definitions.first().profile.copy(portraitKey="face"))))
        portraits.publishPortraits(mapOf("face" to CandidatePortrait(1,image)))
        java.nio.file.Files.newOutputStream(directory.resolve("characters.properties")).use {out ->
            java.util.Properties().apply {setProperty("load-001",CharacterProfile.legacy(original).encoded())}.store(out,null)
        }
        var savedPlayers=listOf(10000,original.id.toInt(),10001).mapIndexed { index,id ->
            "load-%03d".format(index) to Navigator(1,id,Power.EMPIRE,2487,1000,1000,1000,baseId=1049,mode=4,
                spotId=if(index==2)room+1 else room,cpRecoveryAt=now)
        }.toMap()
        val navigation=object:NavigationStore {
            override fun load()=savedPlayers
            override fun save(players:Map<String,Navigator>){savedPlayers=players}
        }
        LoadFixture(directory,3,LoadMetrics(),galaxy,ticking=false,navigationStore=navigation,originalCandidates=portraits).use { f ->
            fun ready(i:Int,create:Boolean)=f.join(f.account(i),create,false).client.also {
                it.send(SyntheticClient.opcode(0x0f00));through(it,0x0f01)
            }
            val viewer=ready(0,true)
            val peer=ready(1,false)
            val outsider=ready(2,true)
            fun send(client:SyntheticClient,q:OutfitPartyMessages.Query) =
                client.send(ByteBuffer.allocate(11).putShort(0x032e).putInt(q.outfit).putInt(q.base).put(q.mode.toByte()).array())
            send(viewer,OutfitPartyMessages.Query(10000,1,CountryIdentityMessages.MODE))
            val flags=through(viewer,0x032f)[16].toInt()
            assertTrue(flags and CountryIdentityMessages.SPOT_PORTRAIT!=0)
            assertEquals(0,flags and CountryIdentityMessages.PORTRAIT)
            fun verify(client:SyntheticClient,nonce:Int,bytes:ByteArray?) {
                val q=OutfitPartyMessages.Query(original.id.toInt(),nonce,CountryImageMessages.SPOT_PORTRAIT_MODE)
                send(client,q)
                for(frame in CountryImageMessages.portraitReply(q,if(bytes==null)0 else 1,bytes))
                    assertContentEquals(frame,through(client,0x032f))
            }
            verify(viewer,2,image)
            verify(outsider,3,null)
            peer.close()
            f.awaitState(online=2,connections=2,participants=3)
            Thread.sleep(1100)
            verify(viewer,4,null)
        }
    }
    @Test fun encryptedQueriesReturnLiveSelfAndPeerAndDenialDoesNotBreakTheCipher() {
        val galaxy = Galaxy(listOf(GalaxySystem(3,2487,4,"Empire")),emptyList(),
            mapOf(Power.EMPIRE to 2487,Power.ALLIANCE to 2487))
        LoadFixture(directory,2,LoadMetrics(),galaxy,ticking=false).use { fixture ->
            val first=fixture.join(fixture.account(0),true,false).client
            first.send(SyntheticClient.opcode(0x0f00)); through(first,0x0f01)
            val second=fixture.join(fixture.account(1),true,false).client
            second.send(SyntheticClient.opcode(0x0f00)); through(second,0x0f01)
            val own=query(first,10000); assertEquals(0,ByteBuffer.wrap(own).int)
            assertEquals(10000,ByteBuffer.wrap(own).getInt(6)); assertTrue(own[10]>0)
            val peer=query(first,10001); assertEquals(0,ByteBuffer.wrap(peer).int)
            assertEquals(10001,ByteBuffer.wrap(peer).getInt(6)); assertTrue(peer[10]>0)
            val denied=query(first,99999); assertEquals(1,ByteBuffer.wrap(denied).int)
            assertEquals(0,denied[10].toInt()); fixture.clock(first)
            second.close(); fixture.awaitState(online=1,connections=1,participants=2)
            assertEquals(1,ByteBuffer.wrap(query(first,10001)).int)
            assertEquals(0,ByteBuffer.wrap(query(first,10000)).int); fixture.clock(first)
        }
    }
}
