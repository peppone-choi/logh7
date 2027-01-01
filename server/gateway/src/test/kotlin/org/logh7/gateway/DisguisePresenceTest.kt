package org.logh7.gateway

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.logh7.engine.*
import org.logh7.gateway.load.*
import org.logh7.protocol.*
import org.logh7.protocol.MailMessages as Wire
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

/** What leaves the server about a U-17 infiltrator. Author: Peppone Choi. */
class DisguisePresenceTest {
    @TempDir lateinit var directory:Path
    private val now=SessionRules.load().startSeconds
    private val host=CountryId(2)
    private val home=CountryId(3)
    /** Every value is unusual on purpose, so one leaked field is enough to fail. */
    private val real=CharacterMessages.Generate(4,1001,3,4,1,"Realname","Trueself",57,11,29,110003,
        listOf(201,202,203,204,205,206,207,208),0,0,0,5,2,90,"Secretship",1,generated=false,merit=54321,influence=77,
        evaluation=43210,money=987654,decorations=setOf(3,9),experience=listOf(91,92,93,94,95,96,97,98))
    private val disguise=Disguise(1001,1,host,now,now+86400,home)
    private fun identity(d:Disguise=disguise,account:String="spy-account")=DisguiseIdentities().of(1,d) {account}
    private val room=Navigator(1,1001,home,2487,777,666,1000,baseId=1049,mode=4,spotId=10490003,returnBase=1177,
        shipStyle=ShipStyleId.fromLegacy(Power.ALLIANCE),hull=FlagshipHull(90,100))
    private fun opcode(bytes:ByteArray)=ByteBuffer.wrap(bytes).getShort(4).toInt() and 65535
    private val plain=CharacterMessages.Generate(4,10000,2,0,0,"Watcher","One",30,1,1,1,List(8){50},0,0,0,10,0,0,"Watchship",1)
    private fun viewer(id:Int,country:CountryId,received:MutableList<ByteArray>)=GamePresence.Member("v$id",
        plain.copy(id=id.toLong(),power=if(country==home)3 else 2),
        room.copy(characterId=id,country=country,pcp=500,mcp=500,returnBase=1049,hull=null),{received+=it})
    private fun spy(received:MutableList<ByteArray> = mutableListOf())=GamePresence.Member("spy",real,room,{received+=it},
        listOf(BootstrapMessages.OfficeCard(190,1177)),134)
    private fun ByteArray.holds(part:ByteArray)=(0..size-part.size).any {at->part.indices.all {this[at+it]==part[it]}}
    private fun text(value:String)=ByteArray(value.length*2) {if(it%2==0)0 else value[it/2].code.toByte()}
    private fun int(value:Int)=ByteBuffer.allocate(4).putInt(value).array()
    private fun assertNothingReal(packet:ByteArray,label:String="%04x".format(opcode(packet))) {
        for(secret in listOf("Realname","Trueself","Secretship"))assertFalse(packet.holds(text(secret)),"$label names $secret")
        for(secret in listOf(real.face,real.merit.toInt(),real.evaluation.toInt(),real.money.toInt(),777,666,1177,
            real.age*CharacterMessages.GAME_AGE_SECONDS_PER_YEAR))assertFalse(packet.holds(int(secret)),"$label carries $secret")
        assertFalse(packet.holds(real.abilities.map(Int::toByte).toByteArray()),"$label carries the abilities")
        for(i in 0..7)assertFalse(packet.holds(byteArrayOf(0,real.abilities[i].toByte(),0,real.experience[i].toByte())),"$label carries ability $i")
    }
    private fun profile(member:GamePresence.Member)=CharacterInformationMessages.response(member.character.id.toInt(),
        CharacterInformationMessages.Profile(member.character,member.player.grid,member.player.baseId,member.player.spotId,
            member.player.spotOwner,listOf(0,59)+member.offices.map {it.kind},null,emptyList()))

    @Test fun noChannelCarriesAnythingOfTheRealPersonWhileTheDisguiseLasts() {
        val hub=GamePresence();val forged=identity()
        hub.disguise={player->forged.takeIf {player.characterId==1001 && player.baseId==1049}}
        val inbox=List(3) {mutableListOf<ByteArray>()}
        // The host country, a third country in the same room, and a real compatriot in the same system.
        val viewers=listOf(viewer(10002,host,inbox[0]),viewer(10004,CountryId(42),inbox[1]),viewer(10003,home,inbox[2]))
        viewers.forEach {hub.update(it)};inbox.forEach {it.clear()}
        hub.update(spy())
        // Real merit, rank, CP, hull and outfit change; the disguise does not.
        hub.update(spy().copy(character=real.copy(merit=54320,rank=4),player=room.copy(pcp=700,hull=FlagshipHull(90,60)),outfit=135))
        hub.update(spy())
        for((i,viewer) in viewers.withIndex()) {
            val records=inbox[i].filter {opcode(it)==0x0323 && ByteBuffer.wrap(it).getInt(6)==1001}
            assertEquals(1,records.size);assertTrue(inbox[i].any {opcode(it)==0x0325})
            assertTrue(inbox[i].none {opcode(it)==0x0356},"nothing the disguise shows has changed")
            inbox[i].forEach {assertNothingReal(it)}
            assertNothingReal(BootstrapMessages.changedCharacter(hub.character(spy(),viewer)))
            val seen=assertNotNull(hub.detail(viewer.connection,1001))
            assertNothingReal(profile(seen));assertEquals(0,seen.outfit);assertTrue(seen.offices.isEmpty())
            assertNull(hub.spotPortrait(viewer.connection,1001))
            val unit=ByteBuffer.wrap(hub.unit(spy()))
            assertEquals(forged.character.shipKind,unit.getShort(12).toInt());assertEquals(0,unit.getInt(19))
        }
        // One's own profile stays true.
        val own=assertNotNull(hub.detail("spy",1001));assertEquals(real,own.character)
        assertEquals(134,own.outfit);assertEquals(spy().offices,own.offices)
    }
    @Test fun onlyThePretendedCountryReadsPlausiblePersonalValuesAndAReturnBaseOnItsSide() {
        val hub=GamePresence();val forged=identity();hub.disguise={player->forged.takeIf {player.characterId==1001}}
        val none=mutableListOf<ByteArray>()
        fun read(country:CountryId)=hub.character(spy(),viewer(10002,country,none))
        assertContentEquals(BootstrapMessages.character(forged.character,forged.pcp,forged.mcp,10490003,0,1049),read(host))
        assertTrue(forged.pcp>0 && forged.mcp>0 && forged.character.money>0 && forged.character.experience.any {it>0})
        for(country in listOf(home,CountryId(42)))assertContentEquals(
            BootstrapMessages.character(WorldCharacters.publicRecord(forged.character),0,0,10490003),read(country))
        // The private detail window works for the pretended country only; others keep the ordinary rules.
        hub.update(spy());hub.update(viewer(10002,host,none));hub.update(viewer(10004,CountryId(42),none))
        assertEquals(forged.character,hub.forgedDetail("v10002",1001))
        assertNull(hub.forgedDetail("v10004",1001));assertNull(hub.forgedDetail("v10002",10004))
    }
    @Test fun oneIntrusionKeepsItsIdentityAcrossRestartsAndTheNextOneTakesAnother() {
        assertEquals(identity(),identity(disguise.copy(checkAt=disguise.checkAt+86400)))
        assertNotEquals(identity().character,identity(disguise.copy(since=now+1)).character)
        assertNotEquals(identity().character,identity(account="other").character)
        for(country in listOf(host,home))for(i in 0L..400) {
            val c=identity(Disguise(1001,(i%8).toInt(),country,now+i,now+i)).character
            assertEquals(country.value,c.power);assertEquals(EspionageActions.aliases[(i%8).toInt()],c.surname)
            assertTrue(c.face in OriginalCandidateProfile.faceNumbers(c.power,c.gender))
            val ship=assertNotNull(Flagships.find(c.shipKind));assertEquals(c.power to c.shipType,ship.power to ship.type)
            assertTrue(c.origin in if(c.power==2)setOf(0,1,2,4) else setOf(3,4))
            BootstrapMessages.character(c,1,1,returnBase=1049)
            CharacterInformationMessages.response(1001,CharacterInformationMessages.Profile(c,2487,1049,0,1001,listOf(0),null,emptyList()))
        }
    }
    @Test fun aDisguiseThatEndsByItselfRefreshesEveryViewerOnce() {
        val hub=GamePresence();val forged=identity();var active=true
        hub.disguise={player->forged.takeIf {active && player.characterId==1001}}
        val seen=mutableListOf<ByteArray>();val own=mutableListOf<ByteArray>()
        val watcher=viewer(10004,CountryId(42),seen)
        hub.update(watcher);hub.update(spy(own));seen.clear()
        hub.update(spy(own));assertTrue(seen.isEmpty())
        active=false // The base changed hands: the infiltrator itself did nothing.
        hub.refreshBaseOwnership(1,null,emptyList())
        assertEquals(listOf(0x0356,0x0325),seen.map(::opcode))
        assertContentEquals(BootstrapMessages.changedCharacter(WorldCharacters.record(real,room,watcher.player,spy().offices)),seen[0])
        assertEquals(134,ByteBuffer.wrap(seen[1]).getInt(19))
        seen.clear();hub.refreshBaseOwnership(1,null,emptyList());hub.update(spy(own));assertTrue(seen.isEmpty())
        // The same comparison covers a disguise found over by the person's own next update.
        active=true;hub.update(spy(own));assertEquals(listOf(0x0356,0x0325),seen.map(::opcode));seen.forEach {assertNothingReal(it)}
        own.clear();hub.refreshCharacter(real,room,spy().offices,now,134)
        assertEquals(listOf(90,134),own.single {opcode(it)==0x0325}.let {listOf(ByteBuffer.wrap(it).getShort(12).toInt(),ByteBuffer.wrap(it).getInt(19))})
    }
    @Test fun aNameCardOfferShowsTheForgedIdentityUntilTheInfiltratorAcceptsIt() {
        val hub=GamePresence();val forged=identity();hub.disguise={player->forged.takeIf {player.characterId==1001}}
        val seen=mutableListOf<ByteArray>();val own=mutableListOf<ByteArray>()
        hub.update(viewer(10002,host,seen));hub.update(spy(own));seen.clear();own.clear()
        val watcher=MailIdentity("watcher",10002,host,"Viewer10002",face=1,ageSeconds=1)
        val agent=MailIdentity("agent",1001,home,"Realname Tru",4,5,face=real.face,ageSeconds=real.age*CharacterMessages.GAME_AGE_SECONDS_PER_YEAR)
        val store=object:CommunicationStore {
            var state:CommunicationState?=null
            override fun load()=state
            override fun save(state:CommunicationState) {this.state=state}
        }
        fun body(packet:ByteArray)=packet.copyOfRange(4,packet.size)
        GameCommunication(hub,{1},{_,id->listOf(watcher,agent).singleOrNull {it.character==id}},{false},{store}).use {service->
            fun offer(result:Int):Pair<List<ByteArray>,List<ByteArray>> {
                seen.clear();own.clear()
                val sent=service.handle("v10002",watcher,1,body(Wire.exchange(Wire.Exchange(watcher.communicationPeer(),Wire.Peer(1001),1,0))),now)
                val invite=Wire.exchange(body(own.single()))
                service.handle("spy",agent,1,body(Wire.exchange(invite.copy(phase=3,result=result))),now)
                return sent to seen.toList()
            }
            val (sent,refused)=offer(2)
            (sent+refused).forEach {assertNothingReal(it)}
            assertEquals("Schmidt "+forged.character.givenName.take(4),Wire.exchange(body(sent.single())).second.name.take(12))
            assertTrue(store.state?.addresses.orEmpty().values.all {it.isEmpty()})
            val accepted=offer(1).second.first {opcode(it)==0x0f0b}
            assertEquals("Realname Tru",Wire.exchange(body(accepted)).second.name)
        }
    }
    @Test fun anOffererWhoLeavesDuringTheExchangeDoesNotFailTheAcceptingSide() {
        val hub=GamePresence();val own=mutableListOf<ByteArray>()
        hub.update(viewer(10002,host,mutableListOf()));hub.update(viewer(10004,host,own));own.clear()
        val (from,to)=listOf(10002,10004).map {MailIdentity("a$it",it,host,"Viewer$it",face=1,ageSeconds=1)}
        var saved:CommunicationState?=null
        val store=object:CommunicationStore {
            override fun load()=saved
            override fun save(state:CommunicationState) {saved=state;if(state.addresses.values.any {it.isNotEmpty()})hub.remove("v10002")}
        }
        fun body(packet:ByteArray)=packet.copyOfRange(4,packet.size)
        GameCommunication(hub,{1},{_,id->listOf(from,to).singleOrNull {it.character==id}},{false},{store}).use {service->
            service.handle("v10002",from,1,body(Wire.exchange(Wire.Exchange(from.communicationPeer(),Wire.Peer(10004),1,0))),now)
            val invite=Wire.exchange(body(own.single {opcode(it)==0x0f0b}))
            val reply=service.handle("v10004",to,1,body(Wire.exchange(invite.copy(phase=3,result=1))),now)
            assertNull(hub.communicationMember("v10002"),"the offerer left while the cards were stored")
            assertEquals(1,Wire.exchange(body(reply.first {opcode(it)==0x0f0b})).result)
        }
    }
    @Test fun theForgedIdentityStaysInTheRoomUntilThePersonsOwnMoveArrives() {
        val hub=GamePresence();val forged=identity();var world=room;var active=true
        hub.disguise={player->forged.takeIf {active && player.characterId==1001}}
        hub.committed={player->if(player.characterId==1001)world else player}
        val seen=mutableListOf<ByteArray>();val late=mutableListOf<ByteArray>();val compatriot=mutableListOf<ByteArray>()
        hub.update(viewer(10002,host,seen));hub.update(spy());seen.clear()
        // The world has sent the agent home; the room has not been told yet.
        active=false;world=room.copy(baseId=1177,spotId=11770003)
        hub.refreshBaseOwnership(1,null,emptyList());assertTrue(seen.isEmpty())
        val newcomer=viewer(10004,CountryId(42),late)
        late+=hub.update(newcomer).peers.flatMap {listOf(hub.character(it,newcomer),hub.unit(it))}
        assertTrue(late.any {opcode(it)==0x0323 && ByteBuffer.wrap(it).getInt(6)==1001});late.forEach {assertNothingReal(it)}
        assertNothingReal(profile(assertNotNull(hub.detail("v10004",1001))))
        assertEquals(forged.character,hub.forgedDetail("v10002",1001));assertNull(hub.spotPortrait("v10002",1001))
        // The agent's own update takes it out of the room and ends the forged identity.
        hub.update(viewer(10003,home,compatriot));compatriot.forEach {assertNothingReal(it)}
        compatriot.clear();seen.clear();late.clear()
        hub.update(spy().copy(player=world))
        (seen+late).forEach {assertNothingReal(it)};assertNull(hub.detail("v10002",1001))
        assertTrue(compatriot.any {it.holds(text("Realname"))})
        assertEquals(real,assertNotNull(hub.detail("v10003",1001)).character)
    }
    @Test fun anOccupationThatEndsTheDisguiseInPlaceShowsTheRealPersonAtOnce() {
        val hub=GamePresence();val forged=identity();var active=true
        hub.disguise={player->forged.takeIf {active && player.characterId==1001}}
        val seen=mutableListOf<ByteArray>();val watcher=viewer(10004,CountryId(42),seen)
        hub.update(watcher);hub.update(spy());seen.clear()
        val galaxy=Galaxy(listOf(GalaxySystem(3,2487,4,"Here",2)),listOf(
            GalaxyBase(1049,2487,80,0,"Here",0,20f,86400,0,0f,2f)),Power.entries.associateWith {2487})
        val snapshot=WorldSnapshot(0,0,SessionSnapshot(1,250,0,0,emptyMap(),1,1,null),
            navigators=mapOf("spy" to room,"watcher" to watcher.player),
            planetStocks=PlanetStocks(1,0,mapOf(1049 to PlanetStock(1049,3,0,1000,1000,1000))))
        active=false
        // Nobody is a recipient, so only the closing refresh can tell the room.
        hub.occupation(BaseOccupation(1,2487,1049,Allegiance.Country(host),home,250,emptyMap(),emptyMap(),emptyMap()),snapshot,
            WorldBootstrap(galaxy,CountryCatalogLoader.load()),{null},{_,_,_->emptyList()})
        assertEquals(listOf(0x0356,0x0325),seen.map(::opcode))
        assertContentEquals(BootstrapMessages.changedCharacter(WorldCharacters.record(real,room,watcher.player,spy().offices)),seen[0])
    }
    @Test fun aMeritNoticeTellsOnlyTheInfiltratorItself() {
        val hub=GamePresence();val forged=identity();val seen=mutableListOf<ByteArray>();val own=mutableListOf<ByteArray>()
        hub.disguise={player->forged.takeIf {player.characterId==1001}}
        val watcher=viewer(10000,host,seen)
        hub.update(watcher);hub.update(spy(own));seen.clear();own.clear()
        val galaxy=Galaxy(listOf(GalaxySystem(3,2487,4,"Here",2)),listOf(
            GalaxyBase(1049,2487,80,0,"Here",0,20f,86400,0,0f,2f)),Power.entries.associateWith {2487})
        val snapshot=WorldSnapshot(0,0,SessionSnapshot(1,250,0,0,emptyMap(),1,1,null),
            navigators=mapOf("spy" to room,"watcher" to watcher.player),
            planetStocks=PlanetStocks(1,0,mapOf(1049 to PlanetStock(1049,2,0,1000,1000,1000))))
        val payload=ByteBuffer.allocate(21).putInt(100).putInt(20).putInt(10000).put(1).putInt(1).putInt(1010000).array()
        val order=TacticalQueuedCommand(10000,2487,100,120,TacticalCommand(0x420,listOf(1),target=1010000,payload=payload.map {it.toInt() and 255}))
        hub.tacticalCommand(TacticalCommandResult(1,order,120,mapOf(10000 to watcher.connection,1001 to "spy"),
            merits=mapOf(1001 to 30L,10000 to 40L)),snapshot,galaxy) {id->if(id==1001)real else watcher.character}
        fun changed(packets:List<ByteArray>)=packets.filter {opcode(it)==0x0356}.map {ByteBuffer.wrap(it).getInt(7)}
        assertEquals(listOf(10000),changed(seen));seen.forEach {assertNothingReal(it)}
        assertTrue(1001 in changed(own))
    }
    /** One server with a watcher (10000) and the infiltrator (10001), disguised 10 seconds after [now]. */
    private fun world(name:String,watcherCountry:CountryId=host,sameRoom:Boolean=true,watchedSince:Long?=null,block:(LoadFixture)->Unit) {
        val galaxy=Galaxy(listOf(GalaxySystem(3,2487,4,"Home",2),GalaxySystem(4,2015,4,"Other",3)),listOf(
            GalaxyBase(1049,2487,80,0,Capital.EMPIRE.baseName,0,20f,86400,0,0f,2f),
            GalaxyBase(1177,2015,80,0,Capital.ALLIANCE.baseName,0,20f,86400,0,0f,2f)),
            mapOf(Power.EMPIRE to 2487,Power.ALLIANCE to 2015))
        val square=galaxy.facilities.getValue(1049).single {it.kind==2}.spots.single().id
        val elsewhere=galaxy.facilities.getValue(1049).flatMap {it.spots}.first {it.id!=square}.id
        var players=mapOf("load-000" to room.copy(characterId=10000,country=watcherCountry,spotId=square,returnBase=1049,hull=null,
            shipStyle=ShipStyleId.fromLegacy(Power.EMPIRE),cpRecoveryAt=now,pcp=500,mcp=500),
            "load-001" to room.copy(characterId=10001,spotId=if(sameRoom)square else elsewhere,cpRecoveryAt=now))
        val empty=PlanetStocks(1,0,galaxy.bases.associate {it.id to PlanetStock(it.id,if(it.id==1049)2 else 3,0,
            2000,200,300,PlanetEconomy(1000,600,70,80),treasury=200)},deploymentInitialized=true)
        var stocks=empty.copy(social=empty.social.copy(justice=empty.social.justice.copy(
            disguises=mapOf(10001 to disguise.copy(character=10001,since=now+10)),
            watches=watchedSince?.let {mapOf(10000 to Watch(10000,10001,it,it+86400,watcherCountry))}.orEmpty())))
        val navigation=object:NavigationStore {override fun load()=players;override fun save(value:Map<String,Navigator>){players=value}}
        val inventory=object:PlanetStockStore {override fun load()=stocks;override fun save(value:PlanetStocks){stocks=value}}
        val committer=object:WorldStateCommitter {
            override fun saveWorld(navigation:Map<String,Navigator>,inventory:PlanetStocks?){players=navigation;stocks=checkNotNull(inventory)}
        }
        val files=Files.createDirectory(directory.resolve(name))
        val characters=CharacterCreation(files.resolve("characters.properties"))
        assertTrue(characters.carry("load-000",CharacterProfile(plain.copy(power=watcherCountry.value),watcherCountry,ShipStyleId.fromLegacy(Power.EMPIRE))))
        assertTrue(characters.carry("load-001",CharacterProfile(real.copy(id=10001,generated=true),home,ShipStyleId.fromLegacy(Power.ALLIANCE))))
        LoadFixture(files,2,LoadMetrics(),galaxy,ticking=false,navigationStore=navigation,stockStore=inventory,
            worldStateCommitter=committer,powerByIndex={if(it==1)3 else watcherCountry.value}).use(block)
    }
    /** The requester's 1200 directory of [command]. */
    private fun directory(command:Int,card:Int=0)=ByteBuffer.allocate(31).putShort(0x1200).putInt(10000).putShort(0x7f00)
        .putShort(command.toShort()).putShort(card.toShort()).putShort(0).putInt(0).put(1).putInt(0).putShort(0).putInt(0).putShort(36).array()
    @Test fun anEncryptedConnectionInTheRoomNeverReceivesTheRealPerson() {
        world("disguise",watchedSince=now) {server->
            val agent=server.join(server.account(1),false,false).client
            agent.send(SyntheticClient.opcode(0x0f00));repeatUntil(agent,0x0f01)
            val watcher=server.join(server.account(0),false,false).client
            val received=mutableListOf<ByteArray>()
            fun ask(request:ByteArray,reply:Int):ByteArray {watcher.send(request);return repeatUntil(watcher,reply,received)}
            ask(SyntheticClient.opcode(0x0f00),0x0f01)
            fun about(code:Int)=ByteBuffer.allocate(6).putShort(code.toShort()).putInt(10001).array()
            val seen=received.single {opcode(it)==0x0323 && ByteBuffer.wrap(it).getInt(6)==10001}
            assertTrue(seen.holds(text("Schmidt")))
            assertTrue(ask(about(0x0354),0x0355).holds(text("Schmidt")))
            // A refusal would tell the host country that this is no compatriot.
            assertTrue(ask(about(0x0322),0x0323).holds(text("Schmidt")))
            ask(ByteBuffer.allocate(11).putShort(0x032e).putInt(10001).putInt(1).put(CountryImageMessages.SPOT_PORTRAIT_MODE.toByte()).array(),0x032f)
            // The 会見 directory lists the people standing in the same spot.
            assertTrue(ask(directory(87),0x1202).holds(text("Schmidt")))
            // Raid and watch list the same room; a watch begun on the real name does not name the stranger.
            for(command in listOf(Justice.RAID,Justice.WATCH))
                assertTrue(ask(directory(command,32),0x1202).holds(text("Schmidt")),"directory $command")
            // The world catalogue also holds numbers such as base 1177, so values are checked in the records about people.
            received.forEach {packet->
                for(secret in listOf("Realname","Trueself","Secretship"))assertFalse(packet.holds(text(secret)),"%04x names $secret".format(opcode(packet)))
                if(opcode(packet) in listOf(0x0323,0x0356,0x0325,0x0355,0x032f,0x1202))assertNothingReal(packet)
            }
            // A search looks a person up by the real name, wherever the person is.
            val search=ask(directory(Justice.SEARCH,32),0x1202)
            assertTrue(search.holds(text("Realname")));assertFalse(search.holds(text("Schmidt")))
        }
    }
    @Test fun compatriotDirectoriesNameTheIdentityTheRoomShows() {
        world("compatriot",watcherCountry=home) {server->
            val watcher=server.join(server.account(0),false,false).client
            watcher.send(SyntheticClient.opcode(0x0f00));repeatUntil(watcher,0x0f01)
            for(command in (10..13)+CoupActions.CONSPIRACY) {
                watcher.send(directory(command));val rows=repeatUntil(watcher,0x1202)
                assertTrue(rows.holds(text("Schmidt")),"directory $command");assertNothingReal(rows,"directory $command")
            }
        }
    }
    @Test fun aWatchedPersonElsewhereKeepsTheNameTheWatchBeganWith() {
        for((since,name) in listOf(now to "Realname",now+10 to "Schmidt"))world("watch$name",sameRoom=false,watchedSince=since) {server->
            val watcher=server.join(server.account(0),false,false).client
            watcher.send(SyntheticClient.opcode(0x0f00));repeatUntil(watcher,0x0f01)
            watcher.send(directory(Justice.WATCH,32));val rows=repeatUntil(watcher,0x1202)
            for(other in listOf("Realname","Schmidt"))assertEquals(other==name,rows.holds(text(other)),"$other in the watch begun as $name")
        }
    }
    private fun repeatUntil(client:SyntheticClient,wanted:Int,received:MutableList<ByteArray> = mutableListOf()):ByteArray {
        repeat(200) {val packet=client.receive();received+=packet;if(opcode(packet)==wanted)return packet}
        error("Missing %04x".format(wanted))
    }
}
