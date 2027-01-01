package org.logh7.gateway

import kotlinx.coroutines.runBlocking
import java.nio.ByteBuffer
import java.nio.file.Path
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.logh7.engine.*
import org.logh7.gateway.load.*
import org.logh7.persistence.FileWorldStateStore
import kotlin.test.*

class TransportActionsWireTest {
    @TempDir lateinit var directory:Path
    private val galaxy=Galaxy(listOf(GalaxySystem(3,2487,4,"Here",2)),listOf(
        GalaxyBase(1049,2487,80,0,Capital.EMPIRE.baseName,0,20f,86400,0,0f,2f),
        GalaxyBase(1050,2487,80,0,"Destination",0,20f,86400,0,0f,2f)),Power.entries.associateWith {2487})
    private val hull=UnitStack(ProductionUnits.definitions.first {it.ship && it.power==2 && it.name.startsWith("輸送艦")}.kind)
    private inner class State:WorldStateCommitter {
        var players=mapOf("load-000" to Navigator(1,10000,Power.EMPIRE,2487,1000,1000,1000,
            baseId=1049,mode=4,cpRecoveryAt=SessionRules.load().startSeconds))
        private val ships=ActiveShipUnits(listOf(ActiveShipUnit(1,hull)))
        var stocks=PlanetStocks(1,0,mapOf(1049 to PlanetStock(1049,2,0,5000,200,300),
            1050 to PlanetStock(1050,2,0,100,200,300)),
            mapOf(200 to OutfitStock(200,2,OutfitKind.TRANSPORT,1049,300,10000,
                UnitInventory(ships=ships.quantities()),activeShips=ships)),
            mapOf(300 to OutfitWarehouse(300,2,OutfitKind.TRANSPORT,1049,200)),
            logisticsOfficers=mapOf(10000 to LogisticsOffice.EMPIRE_SECOND),nextShipId=2,
            strategic=StrategicState(transports=listOf(TransportPackage(1,CountryId(43),1049,1050,700))))
        val navigation=object:NavigationStore {override fun load()=players;override fun save(value:Map<String,Navigator>){players=value}}
        val inventory=object:PlanetStockStore {override fun load()=stocks;override fun save(value:PlanetStocks){stocks=value}}
        override fun saveWorld(navigation:Map<String,Navigator>,inventory:PlanetStocks?){players=navigation;stocks=checkNotNull(inventory)}
    }
    private fun request(command:Int,preview:Boolean=false,target:Int=0,intent:Int=0,card:Int=if(command==65)44 else 25)=ByteBuffer.allocate(31).putShort(0x1200).putInt(10000)
        .putShort(0x7f00).putShort(command.toShort()).putShort(card.toShort())
        .putShort(if(command==28)0xffff.toShort() else intent.toShort()).putInt(if(command==28)1050 else target)
        .put(if(preview)1 else 0).putInt(if(command==65)200 else 0).putShort(if(command==28)1000 else 0)
        .putInt(if(command==28)1049 else 0).putShort(0).array()
    private fun next(client:SyntheticClient,opcode:Int):ByteArray {
        repeat(200){val packet=client.receive();if(ByteBuffer.wrap(packet).getShort(4).toInt()==opcode)return packet}
        error("Missing response $opcode")
    }
    private fun action(client:SyntheticClient,command:Int,target:Int=0,status:Int=0,warehouse:Int=0,intent:Int=0) {
        client.send(request(command,target=target,intent=intent))
        assertEquals(status,ByteBuffer.wrap(next(client,0x1200)).getShort(16).toInt())
        next(client,0x1201);next(client,0x0356)
        if(warehouse>0)assertEquals(warehouse,ByteBuffer.wrap(next(client,0x0327)).getInt(6))
    }
    private fun listed(client:SyntheticClient,command:Int):List<Int> = listedRows(client,command).map {it.first}
    private fun mixed(client:SyntheticClient,value:Int,argument:Int,amount:Int,token:Int,status:Int=0,world:Boolean=false) {
        val command=ByteBuffer.wrap(request(28)).putShort(12,value.toShort()).putInt(19,argument)
            .putShort(23,amount.toShort()).putShort(29,token.toShort()).array()
        client.send(command)
        val response=ByteBuffer.wrap(next(client,0x1200))
        assertEquals(35,response.capacity());assertEquals(status,response.getShort(16).toInt())
        assertEquals(if(status==0)2 else 3,response.get(22).toInt());assertEquals(token,response.getShort(33).toInt() and 65535)
        next(client,0x1201)
        if(world)next(client,0x0356)
        if(world && status==0)assertEquals(1049,ByteBuffer.wrap(next(client,0x0327)).getInt(6))
    }

    @Test fun mixedPlanCommitsAllCargoOnceAndReturnsItAfterReopen() {
        val state=State()
        val troop=UnitStack(0)
        val source=state.stocks.bases.getValue(1049).copy(units=UnitInventory(mapOf(hull to 4),mapOf(troop to 3)))
        state.stocks=state.stocks.copy(bases=state.stocks.bases+(1049 to source))
        LoadFixture(directory.resolve("mixed"),1,LoadMetrics(),galaxy,ticking=false,
            navigationStore=state.navigation,stockStore=state.inventory,worldStateCommitter=state).use {fixture->
            val client=fixture.join(fixture.account(0),true,false).client
            client.send(SyntheticClient.opcode(0x0f00));next(client,0x0f01)
            val before=state.stocks
            val stale=StrategyActionRejection.QUOTE_CHANGED.ordinal+1
            val ship=(hull.kind shl 16) or 2
            fun plan(troops:Int,token:Int,status:Int) {
                mixed(client,0xfffd,2,1000,token)
                mixed(client,0xfffc,ship,0,token)
                mixed(client,0xfffc,(1000 shl 16) or troops,0,token)
                assertEquals(before,state.stocks)
                assertEquals(1000,state.players.getValue("load-000").mcp)
                mixed(client,0xfffe,2,1000,token,status,world=true)
            }
            mixed(client,0xfffd,2,1000,1)
            mixed(client,0xfffc,ship,0,1)
            mixed(client,0xfffc,ship,0,1,stale)
            mixed(client,0xfffe,2,1000,1,stale)
            mixed(client,0xfffd,2,1000,2)
            mixed(client,0xfffc,ship,0,3,stale)
            mixed(client,0xfffe,2,1000,2,stale)
            plan(4,4,StrategyActionRejection.RESOURCE.ordinal+1)
            assertEquals(before,state.stocks)
            assertEquals(1000,state.players.getValue("load-000").mcp)
            plan(3,5,0)
            assertEquals(920,state.players.getValue("load-000").mcp)
            val pack=state.stocks.strategic.transports.single {it.id==2}
            assertEquals(UnitInventory(mapOf(hull to 2),mapOf(troop to 3)),pack.units)
            assertEquals(1000,pack.supplies)
            assertEquals(4000,state.stocks.bases.getValue(1049).supplies)
            assertEquals(UnitInventory(mapOf(hull to 2)),state.stocks.bases.getValue(1049).units)
            mixed(client,0xfffe,2,1000,5,stale)
            mixed(client,0xfffd,2,1000,5,stale)
            mixed(client,0xfffd,2,1000,6)
            mixed(client,0xfffc,ship,0,6)
        }
        val savedWorld=directory.resolve("mixed-world")
        FileWorldStateStore(savedWorld).use {it.saveWorld(state.players,state.stocks)}
        FileWorldStateStore(savedWorld).use {
            state.players=it.loadNavigation();state.stocks=checkNotNull(it.loadStocks())
        }
        LoadFixture(directory.resolve("mixed-reopen"),1,LoadMetrics(),galaxy,ticking=false,
            navigationStore=state.navigation,stockStore=state.inventory,worldStateCommitter=state).use {fixture->
            val client=fixture.join(fixture.account(0),true,false).client
            client.send(SyntheticClient.opcode(0x0f00));next(client,0x0f01)
            mixed(client,0xfffe,2,1000,6,StrategyActionRejection.QUOTE_CHANGED.ordinal+1)
            assertEquals(listOf(2),listed(client,29))
            action(client,29,2,warehouse=1049)
            assertEquals(840,state.players.getValue("load-000").mcp)
            assertEquals(source.supplies,state.stocks.bases.getValue(1049).supplies)
            assertEquals(source.units,state.stocks.bases.getValue(1049).units)
            assertEquals(listOf(1),state.stocks.strategic.transports.map {it.id})
        }
    }

    private fun listedRows(client:SyntheticClient,command:Int,cursor:Int=0,expectedIntent:Int?=null,card:Int=if(command==65)44 else 25):List<Pair<Int,String>> {
        client.send(request(command,preview=true,target=cursor,card=card));next(client,0x1200)
        val rows=ByteBuffer.wrap(next(client,0x1202));val count=rows.get(6).toInt() and 255
        rows.position(7)
        val selections=List(count){
            val id=rows.int;val length=rows.get().toInt() and 255
            val name=CharArray(length){rows.char}.concatToString().removeSuffix("\u0000")
            val intent=rows.short.toInt()
            if(expectedIntent!=null)assertEquals(expectedIntent,intent)
            rows.position(rows.position()+13);id to name
        }
        next(client,0x1201);return selections
    }
    @Test fun captureChangesLoadingOptionsOnTheSameConnectionAndKeepsCancellationAndRerouting() = runBlocking {
        val state=State()
        val source=state.stocks.bases.getValue(1049)
        val unloaded=TransportPackage(2,CountryId(2),1049,1050,100)
        val boats=TransportActions.boats(state.stocks.outfits.getValue(200))
        val aboard=unloaded.copy(id=3,carrier=200,carrierBoats=boats,survivingBoats=boats)
        val defenders=ActiveGroundUnits(listOf(ActiveGroundUnit(2,UnitStack(0),base=1050,strength=1)))
        val attackers=ActiveGroundUnits(listOf(ActiveGroundUnit(3,UnitStack(4),base=1050)))
        val defense=OutfitStock(201,2,OutfitKind.GROUND,1050,301,
            units=UnitInventory(troops=defenders.quantities()),activeGround=defenders)
        val attack=OutfitStock(202,3,OutfitKind.GROUND,1050,302,
            units=UnitInventory(troops=attackers.quantities()),activeGround=attackers)
        state.stocks=state.stocks.copy(
            outfits=state.stocks.outfits+mapOf(201 to defense,202 to attack),
            warehouses=state.stocks.warehouses+mapOf(301 to OutfitWarehouse(301,2,OutfitKind.PATROL,1050),
                302 to OutfitWarehouse(302,3,OutfitKind.PATROL,1050)),
            deploymentInitialized=true,nextShipId=4,
            strategic=state.stocks.strategic.copy(transports=listOf(unloaded,aboard),lastTransportId=3))
        LoadFixture(directory.resolve("lost-destination"),1,LoadMetrics(),galaxy,ticking=false,
            navigationStore=state.navigation,stockStore=state.inventory,worldStateCommitter=state).use {fixture->
            val client=fixture.join(fixture.account(0),true,false).client
            client.send(SyntheticClient.opcode(0x0f00));next(client,0x0f01)
            assertEquals(listOf(2,3),listed(client,65))
            action(client,65,3,StrategyActionRejection.LOCATION.ordinal+1,intent=2)
            assertEquals(1000,state.players.getValue("load-000").mcp)
            assertEquals(Power.EMPIRE.country,fixture.engine.snapshot().planetStocks!!.bases.getValue(1050).country)
            fixture.engine.submit(WorldCommand.AdvanceTo(5_000))
            fixture.await("destination captured") {
                fixture.engine.snapshot().planetStocks!!.bases.getValue(1050).country==Power.ALLIANCE.country
            }
            assertEquals(listOf(2),listed(client,29))
            assertEquals(listOf(3),listedRows(client,65,expectedIntent=2).map {it.first})
            action(client,65,2,StrategyActionRejection.LOCATION.ordinal+1,intent=1)
            assertEquals(1000,state.players.getValue("load-000").mcp)
            assertEquals(listOf(unloaded,aboard),state.stocks.strategic.transports)
            action(client,29,2,warehouse=1049)
            action(client,65,3,warehouse=1049,intent=2)
            assertEquals(source.supplies+200,state.stocks.bases.getValue(1049).supplies)
            assertTrue(state.stocks.strategic.transports.isEmpty())
            assertEquals(760,state.players.getValue("load-000").mcp)
            action(client,65,3,StrategyActionRejection.TARGET.ordinal+1,intent=2)
            assertEquals(760,state.players.getValue("load-000").mcp)
        }
    }

    @Test fun carrierLostWithItsCapturedPortLeavesNoCargoAfterReopenAndReconnect() {
        val state=State()
        val fleet=state.stocks.outfits.getValue(200)
        val waiting=TransportPackage(2,CountryId(2),1050,1049,100)
        val aboard=TransportPackage(3,CountryId(2),1049,1050,700,carrier=200,carrierBoats=TransportActions.boats(fleet))
        val attackers=ActiveGroundUnits(listOf(ActiveGroundUnit(2,UnitStack(4),base=1050)))
        val defenders=ActiveGroundUnits(listOf(ActiveGroundUnit(3,UnitStack(0),base=1050,strength=1)))
        state.stocks=state.stocks.copy(deploymentInitialized=true,nextShipId=4,
            outfits=mapOf(200 to fleet.copy(position=OutfitPosition(2487,1050)),202 to OutfitStock(202,3,OutfitKind.GROUND,1050,302,
                units=UnitInventory(troops=attackers.quantities()),activeGround=attackers),
                201 to OutfitStock(201,2,OutfitKind.GROUND,1050,301,units=UnitInventory(troops=defenders.quantities()),activeGround=defenders)),
            warehouses=state.stocks.warehouses+mapOf(301 to OutfitWarehouse(301,2,OutfitKind.PATROL,1050),
                302 to OutfitWarehouse(302,3,OutfitKind.PATROL,1050)),
            strategic=StrategicState(transports=listOf(waiting,aboard),lastTransportId=3))
        fun withClient(name:String,body:(LoadFixture,SyntheticClient)->Unit)=LoadFixture(directory.resolve(name),1,LoadMetrics(),galaxy,
            ticking=false,navigationStore=state.navigation,stockStore=state.inventory,worldStateCommitter=state).use {fixture->
            val client=fixture.join(fixture.account(0),true,false).client
            client.send(SyntheticClient.opcode(0x0f00));next(client,0x0f01)
            body(fixture,client)
        }
        fun assertLost(client:SyntheticClient) {
            assertTrue(listed(client,65).isEmpty());assertTrue(listed(client,29).isEmpty())
            val before=state.stocks
            action(client,65,3,StrategyActionRejection.LOCATION.ordinal+1,intent=2)
            action(client,29,2,StrategyActionRejection.TARGET.ordinal+1)
            assertEquals(1000,state.players.getValue("load-000").mcp);assertEquals(before,state.stocks)
            assertTrue(state.stocks.strategic.transports.isEmpty());assertEquals(3,state.stocks.strategic.lastTransportId)
            assertEquals(5000,state.stocks.bases.getValue(1049).supplies)
            assertEquals(200,state.stocks.bases.getValue(1050).supplies,"the occupier gains the waiting package, never the sunk cargo")
        }
        withClient("port-lost") {fixture,client->
            assertEquals(listOf(2,3),listed(client,65))
            runBlocking {
                fixture.engine.submit(WorldCommand.AdvanceTo(5_000))
                fixture.await("port captured") {state.stocks.bases.getValue(1050).country==Power.ALLIANCE.country}
            }
            assertEquals(Power.ALLIANCE.country,state.stocks.bases.getValue(1050).country)
            assertEquals(0,TransportActions.boats(state.stocks.outfits.getValue(200)))
            assertLost(client)
        }
        val root=directory.resolve("port-lost-world")
        FileWorldStateStore(root).use {it.saveWorld(state.players,state.stocks)}
        FileWorldStateStore(root).use {state.players=it.loadNavigation();state.stocks=checkNotNull(it.loadStocks())}
        withClient("port-lost-reopen") {_,client->assertLost(client)}
    }

    @Test fun cancelDirectoryFollowsTheSourceCampAndKeepsCargoUntilControlReturns() {
        val state = State()
        val source = state.stocks.bases.getValue(1050)
        val blocked = TransportPackage(2, CountryId(2), 1050, 1049, 200)
        val available = TransportPackage(3, CountryId(2), 1049, 1050, 100)
        state.stocks = state.stocks.copy(
            bases = state.stocks.bases + (1050 to source.copy(camp = 1)),
            strategic = state.stocks.strategic.copy(transports = listOf(blocked, available), lastTransportId = 3))

        fun server(name: String) = LoadFixture(directory.resolve(name), 1, LoadMetrics(), galaxy, ticking = false,
            navigationStore = state.navigation, stockStore = state.inventory, worldStateCommitter = state)
        server("source-rebel").use { fixture ->
            val client = fixture.join(fixture.account(0), true, false).client
            client.send(SyntheticClient.opcode(0x0f00))
            next(client, 0x0f01)
            assertEquals(listOf(available.id), listed(client, 29))
            val before = state.stocks
            action(client, 29, blocked.id, StrategyActionRejection.LOCATION.ordinal + 1)
            assertEquals(1000, state.players.getValue("load-000").mcp)
            assertEquals(before, state.stocks)
        }

        state.stocks = state.stocks.copy(bases = state.stocks.bases + (1050 to source))
        server("source-restored").use { fixture ->
            val client = fixture.join(fixture.account(0), true, false).client
            client.send(SyntheticClient.opcode(0x0f00))
            next(client, 0x0f01)
            assertEquals(listOf(blocked.id, available.id), listed(client, 29))
            action(client, 29, blocked.id, warehouse = source.baseId)
            assertEquals(920, state.players.getValue("load-000").mcp)
            assertEquals(source.supplies + blocked.supplies, state.stocks.bases.getValue(source.baseId).supplies)
            assertEquals(listOf(available), state.stocks.strategic.transports)
        }
    }

    @Test fun capturedHomeDepotHidesCargoAndRejectsPreviouslyListedLoadAndUnload() {
        val state = State()
        val home = galaxy.bases.first().copy(id = 1051, name = "Home Depot")
        val transportGalaxy = Galaxy(galaxy.systems, galaxy.bases + home, galaxy.starts)
        val fleet = state.stocks.outfits.getValue(200).copy(baseId = home.id, position = OutfitPosition(2487, 1049))
        val warehouse = state.stocks.warehouses.getValue(fleet.warehouseId).copy(baseId = home.id)
        val homeStock = PlanetStock(home.id, 2, 0, 0, 0, 0)
        val waiting = TransportPackage(2, CountryId(2), 1049, 1050, 100)
        val aboard = TransportPackage(3, CountryId(2), 1050, 1049, 200,
            carrier = fleet.id, carrierBoats = TransportActions.boats(fleet))
        state.stocks = state.stocks.copy(
            bases = state.stocks.bases + (home.id to homeStock),
            outfits = state.stocks.outfits + (fleet.id to fleet),
            warehouses = state.stocks.warehouses + (warehouse.id to warehouse),
            strategic = state.stocks.strategic.copy(transports = listOf(waiting, aboard), lastTransportId = aboard.id))

        fun server(name: String) = LoadFixture(directory.resolve(name), 1, LoadMetrics(), transportGalaxy, ticking = false,
            navigationStore = state.navigation, stockStore = state.inventory, worldStateCommitter = state)
        server("home-friendly").use { fixture ->
            val client = fixture.join(fixture.account(0), true, false).client
            client.send(SyntheticClient.opcode(0x0f00))
            next(client, 0x0f01)
            assertEquals(setOf(waiting.id, aboard.id), listed(client, 65).toSet())
        }

        state.stocks = state.stocks.copy(bases = state.stocks.bases + (home.id to homeStock.copy(owner = Allegiance.fromLegacy(3))))
        server("home-captured").use { fixture ->
            val client = fixture.join(fixture.account(0), true, false).client
            client.send(SyntheticClient.opcode(0x0f00))
            next(client, 0x0f01)
            assertTrue(listed(client, 65).isEmpty())
            val before = state.stocks
            val authority = StrategyActionRejection.AUTHORITY.ordinal + 1
            action(client, 65, waiting.id, authority, intent = 1)
            action(client, 65, aboard.id, authority, intent = 2)
            assertEquals(1000, state.players.getValue("load-000").mcp)
            assertEquals(before, state.stocks)
        }
    }
    @Test fun encryptedPlanListsOnlyOwnCargoAndRestoresLoadedCargoForDeliveryAndCancellation() {
        val state=State()
        fun server(name:String)=LoadFixture(directory.resolve(name),1,LoadMetrics(),galaxy,ticking=false,
            navigationStore=state.navigation,stockStore=state.inventory,worldStateCommitter=state)
        server("first").use {fixture->
            val client=fixture.join(fixture.account(0),true,false).client
            client.send(SyntheticClient.opcode(0x0f00));next(client,0x0f01)
            assertEquals(emptyList(),listed(client,29))
            action(client,28,warehouse=1049);assertEquals(920,state.players.getValue("load-000").mcp)
            assertEquals(CountryId(2),state.stocks.strategic.transports.single {it.id==2}.country)
            assertEquals(listOf(2),listed(client,29));assertEquals(listOf(2),listedRows(client,65,expectedIntent=1).map {it.first})
            assertTrue(listedRows(client,29,card=24).isEmpty())
            assertTrue(listedRows(client,65,card=180).isEmpty())
            action(client,29,1,StrategyActionRejection.TARGET.ordinal+1)
            assertEquals(920,state.players.getValue("load-000").mcp)
            action(client,65,2,warehouse=1049,intent=1);assertEquals(760,state.players.getValue("load-000").mcp)
            assertEquals(200,state.stocks.strategic.transports.single {it.id==2}.carrier)
            assertEquals(emptyList(),listed(client,29))
        }
        val packageWithLoss=state.stocks.strategic.transports.single {it.id==2}.let {
            it.copy(survivingBoats=it.carrierBoats/2)
        }
        state.stocks=state.stocks.copy(strategic=state.stocks.strategic.copy(
            transports=state.stocks.strategic.transports.map {if(it.id==2)packageWithLoss else it}))
        server("restart").use {fixture->
            val client=fixture.join(fixture.account(0),true,false).client
            client.send(SyntheticClient.opcode(0x0f00));next(client,0x0f01)
            assertEquals(listOf(2 to "1050/500*"),listedRows(client,65,expectedIntent=2))
            action(client,29,2,StrategyActionRejection.BUSY.ordinal+1)
            assertEquals(760,state.players.getValue("load-000").mcp)
            action(client,65,1,StrategyActionRejection.TARGET.ordinal+1)
            assertEquals(700,state.stocks.strategic.transports.single {it.id==1}.supplies)
        }
        // Resume a carrier that has arrived at the destination, preserving its original depot.
        state.players=state.players.mapValues {(_,p)->p.copy(baseId=1050)}
        state.stocks=state.stocks.copy(outfits=state.stocks.outfits.mapValues {(_,o)->o.copy(position=OutfitPosition(2487,1050))})
        server("arrival").use {fixture->
            val client=fixture.join(fixture.account(0),true,false).client
            client.send(SyntheticClient.opcode(0x0f00));next(client,0x0f01)
            action(client,65,2,StrategyActionRejection.QUOTE_CHANGED.ordinal+1,intent=1)
            assertEquals(760,state.players.getValue("load-000").mcp)
            assertEquals(200,state.stocks.strategic.transports.single {it.id==2}.carrier)
            action(client,65,2,warehouse=1050,intent=2);assertEquals(600,state.players.getValue("load-000").mcp)
            assertEquals(600,state.stocks.bases.getValue(1050).supplies)
            assertEquals(listOf(1),state.stocks.strategic.transports.map {it.id})
        }
        val savedWorld=directory.resolve("saved-world")
        FileWorldStateStore(savedWorld).use {it.saveWorld(state.players,state.stocks)}
        FileWorldStateStore(savedWorld).use {
            state.players=it.loadNavigation()
            state.stocks=checkNotNull(it.loadStocks())
        }
        server("after-delivery-restart").use {fixture->
            val client=fixture.join(fixture.account(0),true,false).client
            client.send(SyntheticClient.opcode(0x0f00));next(client,0x0f01)
            action(client,28,warehouse=1049);assertEquals(520,state.players.getValue("load-000").mcp)
            assertEquals(listOf(3),listed(client,29))
            action(client,29,2,StrategyActionRejection.TARGET.ordinal+1)
            action(client,65,2,StrategyActionRejection.TARGET.ordinal+1)
            assertEquals(520,state.players.getValue("load-000").mcp)
            assertEquals(listOf(1,3),state.stocks.strategic.transports.map {it.id})
            action(client,29,3,warehouse=1049);assertEquals(440,state.players.getValue("load-000").mcp)
            assertEquals(4000,state.stocks.bases.getValue(1049).supplies)
            assertEquals(700,state.stocks.strategic.transports.single().supplies)
        }
    }
    @Test fun carrierDirectoryPagesByPackageIdWithoutLosingTheOutfitScope() {
        val state=State()
        val carried=(1..201).map {id->
            TransportPackage(id,CountryId(2),1049,1050,1,carrier=200,carrierBoats=300)
        }
        val foreign=TransportPackage(202,CountryId(43),1049,1050,1,carrier=200,carrierBoats=300)
        state.stocks=state.stocks.copy(strategic=StrategicState(transports=carried+foreign))
        LoadFixture(directory.resolve("pages"),1,LoadMetrics(),galaxy,ticking=false,
            navigationStore=state.navigation,stockStore=state.inventory,worldStateCommitter=state).use {fixture->
            val client=fixture.join(fixture.account(0),true,false).client
            client.send(SyntheticClient.opcode(0x0f00));next(client,0x0f01)
            assertEquals((1..200).toList(),listed(client,65))
            assertEquals(listOf(201),listedRows(client,65,200).map {it.first})
            assertTrue(listedRows(client,65,201).isEmpty())
            assertEquals((1..200).toList(),listed(client,65))
        }
    }

}
