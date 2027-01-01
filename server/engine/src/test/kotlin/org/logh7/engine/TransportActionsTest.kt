package org.logh7.engine

import org.junit.jupiter.api.Test
import kotlin.test.*

/** 輸送計画→搬出入(반출)→이동→搬出入(반입)·輸送中止·격침 비율 손실·권한·한도. 작성: Peppone Choi. */
class TransportActionsTest {
    private val galaxy=Galaxy(listOf(GalaxySystem(3,2487,4,"Home",2),GalaxySystem(4,2488,4,"Far",2)),listOf(
        GalaxyBase(1049,2487,80,0,Capital.EMPIRE.baseName,0,20f,86400,0,0f,2f),
        GalaxyBase(1050,2488,80,0,"Far",0,20f,86400,0,0f,2f)),
        mapOf(Power.EMPIRE to 2487,Power.ALLIANCE to 2487))
    private val session=SessionSimulation(SessionRules.load()).also {it.join("officer",Power.EMPIRE,false,"o");it.join("captain",Power.EMPIRE,false,"c")}.exportState()
    private val officer=Navigator(1,10000,Power.EMPIRE,2487,1000,1000,1000,baseId=1049,mode=1)
    private val captain=Navigator(1,10001,Power.EMPIRE,2487,1000,1000,1000,baseId=1049,mode=1)
    private val hull=UnitStack(ProductionUnits.definitions.first {it.ship && it.power==2 && it.name.startsWith("輸送艦")}.kind)
    private val boats=UnitSpecifications.ships.single {it.kind==hull.kind}.number
    private val cargo=UnitStack(ProductionUnits.definitions.first {it.ship && it.power==2}.kind)
    private fun stocks(alive:Int=boats,at:Int=1049):PlanetStocks {
        val ships=ActiveShipUnits(listOf(ActiveShipUnit(1,hull,boats=alive)))
        return PlanetStocks(1,0,mapOf(1049 to PlanetStock(1049,2,0,5000,200,300,units=UnitInventory(mapOf(cargo to 4))),
            1050 to PlanetStock(1050,2,0,100,200,300)),
            mapOf(200 to OutfitStock(200,2,OutfitKind.TRANSPORT,1049,300,10001,UnitInventory(ships=mapOf(hull to 1)),
                activeShips=ships,position=OutfitPosition(galaxy.bases.single {it.id==at}.grid,at))),
            mapOf(300 to OutfitWarehouse(300,2,OutfitKind.TRANSPORT,1049,200)),logisticsOfficers=mapOf(10000 to LogisticsOffice.EMPIRE_SECOND),
            nextShipId=2)
    }
    private fun plan(supplies:Long=1000,kind:Int=cargo.kind,count:Int=2)=StrategyActionRequest("officer","o",10000,Power.EMPIRE,1,
        TransportActions.PLAN,25,5,base=1049,target=1050,amount=supplies,value=kind,argument=count)
    private fun load(pack:Int)=StrategyActionRequest("captain","c",10001,Power.EMPIRE,1,TransportActions.LOAD,44,5,outfit=200,target=pack)
    private fun act(r:StrategyActionRequest,s:PlanetStocks)=StrategyActions.evaluate(galaxy,r,session,if(r.account=="officer")officer else
        if(s.outfits.getValue(200).position?.baseId==1050)captain.copy(grid=2488,baseId=1050) else captain,s)

    @Test fun aPlannedPackageIsLoadedCarriedAndUnloadedIntoTheDestination() {
        val planned=act(plan(),stocks());assertNull(planned.rejection);assertEquals(920,planned.player?.mcp)
        val s=assertNotNull(planned.stocks);val pack=s.strategic.transports.single()
        assertEquals(4000,s.bases.getValue(1049).supplies);assertEquals(2,s.bases.getValue(1049).units.ships[cargo])
        assertEquals(1000,pack.supplies);assertEquals(0,pack.carrier)
        val loaded=act(load(pack.id),s);assertNull(loaded.rejection);assertEquals(840,loaded.player?.mcp)
        val aboard=assertNotNull(loaded.stocks);assertEquals(200,aboard.strategic.transports.single().carrier)
        assertEquals(StrategyActionRejection.LOCATION,act(load(pack.id),aboard).rejection,"cannot unload at the source")
        val moved=aboard.copy(outfits=aboard.outfits+(200 to aboard.outfits.getValue(200).copy(position=OutfitPosition(2488,1050))))
        val done=act(load(pack.id),moved);assertNull(done.rejection)
        val after=assertNotNull(done.stocks);assertTrue(after.strategic.transports.isEmpty())
        assertEquals(1100,after.bases.getValue(1050).supplies);assertEquals(2,after.bases.getValue(1050).units.ships[cargo])
    }
    @Test fun dockedTransportHandlesCargoWithOldMotionButRejectsPendingOrders() {
        val planned=assertNotNull(act(plan(),stocks()).stocks)
        val packageId=planned.strategic.transports.single().id
        val transport=planned.outfits.getValue(200)
        val ship=assertNotNull(transport.activeShips).values.single()
        val point=TacticalPoint(2f,3f)
        val motion=TacticalMotion(2487,0,TacticalPose(point,0f),0f,0f,listOf(point))
        val historical=NpcTacticalState(motion,0,0)
        fun withShip(state:PlanetStocks,unit:ActiveShipUnit,position:OutfitPosition):PlanetStocks=
            state.copy(outfits=state.outfits+(200 to transport.copy(position=position,activeShips=ActiveShipUnits(listOf(unit)))))

        val docked=withShip(planned,ship.copy(tactical=historical),OutfitPosition(2487,1049))
        val loaded=act(load(packageId).copy(value=1),docked)
        assertNull(loaded.rejection)
        val aboard=assertNotNull(loaded.stocks)
        assertEquals(docked.bases,aboard.bases)
        assertEquals(200,aboard.strategic.transports.single().carrier)
        assertEquals(840,loaded.player?.mcp)

        val arrived=assertNotNull(loaded.player).copy(grid=2488,baseId=1050)
        val unload=load(packageId).copy(value=2)
        fun deliver(state:PlanetStocks)=StrategyActions.evaluate(galaxy,unload,session,arrived,state)
        val afloat=withShip(aboard,ship.copy(tactical=historical),OutfitPosition(2488))
        val stillAfloat=deliver(afloat)
        assertEquals(StrategyActionRejection.LOCATION,stillAfloat.rejection)
        assertSame(afloat,stillAfloat.stocks)

        val support=TacticalSupportOrder(TacticalSupportAction.SUPPLY,captain.characterId,2,2488,0,5)
        val current=historical.copy(motion=motion.copy(grid=2488))
        val retreat=current.copy(retreat=TacticalRetreat(2487,0,5,150))
        val position=OutfitPosition(2488,1050)
        for(busy in listOf(ship.copy(tactical=current,support=support),ship.copy(tactical=retreat))) {
            val before=withShip(aboard,busy,position)
            val rejected=deliver(before)
            assertEquals(StrategyActionRejection.BUSY,rejected.rejection)
            assertSame(before,rejected.stocks)
            assertEquals(arrived,rejected.player)
        }
        val before=withShip(aboard,ship.copy(tactical=historical),position)
        val unloaded=deliver(before)
        assertNull(unloaded.rejection)
        val after=assertNotNull(unloaded.stocks)
        assertEquals(680,unloaded.player?.mcp)
        assertTrue(after.strategic.transports.isEmpty())
        assertEquals(before.bases.getValue(1049),after.bases.getValue(1049))
        assertEquals(1100,after.bases.getValue(1050).supplies)
        assertEquals(2,after.bases.getValue(1050).units.ships[cargo])
    }
    @Test fun aStaleTransportCommanderCardCannotLoadOrUnloadAfterTheDepotChangesHands() {
        val depot = galaxy.bases.last().copy(id = 1051, model = 82, name = "Depot")
        val world = Galaxy(galaxy.systems, galaxy.bases + depot, galaxy.starts)
        val original = stocks()
        val outfit = original.outfits.getValue(200).copy(baseId = depot.id)
        val depotStock = PlanetStock(depot.id, 2, 0, 0, 0, 0)
        val inventory = original.copy(bases = original.bases + (depot.id to depotStock),
            outfits = original.outfits + (outfit.id to outfit),
            warehouses = original.warehouses + (outfit.warehouseId to original.warehouses.getValue(outfit.warehouseId).copy(baseId = depot.id)))
        val planned = assertNotNull(StrategyActions.evaluate(world, plan(), session, officer, inventory).stocks)
        val pack = planned.strategic.transports.single()
        fun execute(state: PlanetStocks, pilot: Navigator, intent: Int, card: Int = 44): StrategyActionResult =
            StrategyActions.evaluate(world, load(pack.id).copy(value = intent, card = card), session, pilot, state)

        val accepted = execute(planned, captain, 1)
        assertEquals(840, accepted.player?.mcp)
        val loaded = assertNotNull(accepted.stocks)
        assertEquals(outfit.id, loaded.strategic.transports.single().carrier)
        val arrived = captain.copy(grid = 2488, baseId = 1050)
        val moved = loaded.copy(outfits = loaded.outfits +
            (outfit.id to loaded.outfits.getValue(outfit.id).copy(position = OutfitPosition(arrived.grid, arrived.baseId))))
        assertTrue(execute(moved, arrived, 2).changed)
        val rebelCard = assertNotNull(CoupActions.alias(44))
        assertEquals(StrategyActionRejection.CARD, execute(planned, captain, 1, card = rebelCard).rejection)

        for (lost in listOf(depotStock.copy(owner = Allegiance.fromLegacy(3)), depotStock.copy(camp = 1))) {
            for ((before, pilot, intent) in listOf(Triple(planned, captain, 1), Triple(moved, arrived, 2))) {
                val stale = before.copy(bases = before.bases + (depot.id to lost))
                assertTrue(OrganizationalOfficePolicy(world).holders(stale, 44, Power.EMPIRE.country).isEmpty())
                assertEquals(captain.characterId, stale.outfits.getValue(outfit.id).commanderId)
                val denied = execute(stale, pilot, intent)
                assertEquals(StrategyActionRejection.AUTHORITY, denied.rejection)
                assertSame(pilot, denied.player)
                assertSame(stale, denied.stocks)
                assertFalse(denied.changed)
            }
        }
    }

    @Test fun destinationLostBeforeLoadingLeavesThePackageAvailableForCancellation() {
        val initial=stocks()
        val planned=assertNotNull(act(plan(),initial).stocks)
        val pack=planned.strategic.transports.single()
        val destination=planned.bases.getValue(1050)
        val cancel=StrategyActionRequest("officer","o",10000,Power.EMPIRE,1,TransportActions.CANCEL,25,5,target=pack.id)
        for(lost in listOf(destination.copy(owner=Allegiance.fromLegacy(3)),destination.copy(camp=1))) {
            val before=planned.copy(bases=planned.bases+(1050 to lost))
            val blocked=act(load(pack.id).copy(value=1),before)
            assertEquals(StrategyActionRejection.LOCATION,blocked.rejection)
            assertSame(before,blocked.stocks)
            assertEquals(captain,blocked.player)
            val cancelled=act(cancel,before)
            assertNull(cancelled.rejection)
            assertEquals(920,cancelled.player?.mcp)
            val after=assertNotNull(cancelled.stocks)
            assertTrue(after.strategic.transports.isEmpty())
            assertEquals(initial.bases.getValue(1049),after.bases.getValue(1049))
            assertEquals(lost,after.bases.getValue(1050))
        }
    }
    @Test fun cargoBoundForACapturedDestinationCanBeUnloadedAtAnyOwnBase() {
        val s=assertNotNull(act(plan(),stocks()).stocks);val pack=s.strategic.transports.single()
        val aboard=assertNotNull(act(load(pack.id),s).stocks)
        assertEquals(StrategyActionRejection.LOCATION,act(load(pack.id),aboard).rejection,"while the destination holds, only it accepts the cargo")
        val assault=ActiveGroundUnits(listOf(ActiveGroundUnit(2,UnitStack(4),base=1050)))
        val attackers=OutfitStock(201,3,OutfitKind.GROUND,1050,301,
            units=UnitInventory(troops=assault.quantities()),activeGround=assault)
        val contested=aboard.copy(outfits=aboard.outfits+(201 to attackers),nextShipId=3,
            warehouses=aboard.warehouses+(301 to OutfitWarehouse(301,3,OutfitKind.PATROL,1050)))
        val occupations=mutableListOf<BaseOccupation>()
        val captured=BaseOccupationOperations.advance(session,galaxy,mutableMapOf("captain" to captain),contested,
            10000,1,occupations,mutableListOf())
        assertEquals(1050,occupations.single().base)
        assertEquals(Power.ALLIANCE.country,occupations.single().country)
        assertEquals(aboard.strategic.transports,captured.strategic.transports)
        val staleLoad=act(load(pack.id).copy(value=1),captured)
        assertEquals(StrategyActionRejection.QUOTE_CHANGED,staleLoad.rejection)
        assertEquals(captured,staleLoad.stocks)
        assertEquals(captain,staleLoad.player)
        val rerouted=act(load(pack.id).copy(value=2),captured);assertNull(rerouted.rejection)
        val after=assertNotNull(rerouted.stocks);assertTrue(after.strategic.transports.isEmpty())
        assertEquals(840,rerouted.player?.mcp)
        assertEquals(5000,after.bases.getValue(1049).supplies);assertEquals(4,after.bases.getValue(1049).units.ships[cargo])
        assertEquals(100,after.bases.getValue(1050).supplies,"the enemy receives nothing")
        assertEquals(StrategyActionRejection.TARGET,act(load(pack.id).copy(value=2),after).rejection)
    }
    @Test fun capturedSourcePackagesServeNeitherOwnerWhileLoadedCargoStillDeliversOnce() {
        val heinessen=GalaxyBase(1051,Capital.ALLIANCE.grid,80,0,Capital.ALLIANCE.baseName,0,20f,86400,0,0f,2f)
        val world=Galaxy(galaxy.systems+GalaxySystem(5,Capital.ALLIANCE.grid,4,"Capital",3),galaxy.bases+heinessen,galaxy.starts)
        val both=SessionSimulation(SessionRules.load()).also {
            it.join("officer",Power.EMPIRE,false,"o");it.join("captain",Power.EMPIRE,false,"c")
            it.join("quartermaster",Power.ALLIANCE,false,"q");it.join("skipper",Power.ALLIANCE,false,"s")
        }.exportState()
        val quartermaster=officer.copy(characterId=10002,country=Power.ALLIANCE.country,baseId=1051,grid=Capital.ALLIANCE.grid)
        val skipper=quartermaster.copy(characterId=10003,baseId=1050,grid=2488)
        val pilots=mapOf("officer" to officer,"captain" to captain,"quartermaster" to quartermaster,"skipper" to skipper)
        fun run(r:StrategyActionRequest,s:PlanetStocks,pilot:Navigator=pilots.getValue(r.account))=
            StrategyActions.evaluate(world,r,both,pilot,s)
        val initial=stocks().let {it.copy(bases=it.bases+(1051 to PlanetStock(1051,3,0,0,0,0)),
            outfits=it.outfits+(200 to it.outfits.getValue(200).copy(position=OutfitPosition(2488,1050))))}
        val request=plan(supplies=30,kind=TransportActions.NO_UNIT,count=0).copy(base=1050,target=1049)
        val planned=assertNotNull(run(request,assertNotNull(run(request,initial).stocks)).stocks)
        assertEquals(listOf(1,2),planned.strategic.transports.map {it.id});assertEquals(40,planned.bases.getValue(1050).supplies)
        val aboard=assertNotNull(run(load(1),planned,captain.copy(grid=2488,baseId=1050)).stocks)
        val assault=ActiveGroundUnits(listOf(ActiveGroundUnit(2,UnitStack(4),base=1050)))
        val foreignHull=ActiveShipUnits(listOf(ActiveShipUnit(3,
            UnitStack(ProductionUnits.definitions.first {it.ship && it.power==3 && it.name.startsWith("輸送艦")}.kind))))
        val freighter=OutfitStock(201,3,OutfitKind.TRANSPORT,1051,302,10003,UnitInventory(foreignHull.quantities()),
            activeShips=foreignHull,position=OutfitPosition(2488,1050))
        val contested=aboard.copy(nextShipId=4,logisticsOfficers=aboard.logisticsOfficers+(10002 to LogisticsOffice.ALLIANCE_THIRD),
            outfits=aboard.outfits+mapOf(200 to aboard.outfits.getValue(200).copy(position=OutfitPosition(2487,1049)),201 to freighter,
                202 to OutfitStock(202,3,OutfitKind.GROUND,1051,303,units=UnitInventory(troops=assault.quantities()),activeGround=assault)),
            warehouses=aboard.warehouses+mapOf(302 to OutfitWarehouse(302,3,OutfitKind.TRANSPORT,1051,201),
                303 to OutfitWarehouse(303,3,OutfitKind.PATROL,1051)))
        val occupations=mutableListOf<BaseOccupation>()
        val captured=BaseOccupationOperations.advance(both,world,mutableMapOf(),contested,10000,1,occupations,mutableListOf())
        assertEquals(Power.ALLIANCE.country,occupations.single().country)
        assertEquals(70,captured.bases.getValue(1050).supplies,"only the unladen package joins the captured stock")
        assertEquals(listOf(1),captured.strategic.transports.map {it.id})

        fun cancel(account:String,connection:String,character:Int,power:Power,card:Int,pack:Int)=
            StrategyActionRequest(account,connection,character,power,1,TransportActions.CANCEL,card,5,target=pack)
        fun foreignLoad(pack:Int)=StrategyActionRequest("skipper","s",10003,Power.ALLIANCE,1,TransportActions.LOAD,180,5,outfit=201,target=pack)
        for(r in listOf(load(2).copy(value=1),cancel("officer","o",10000,Power.EMPIRE,25,2),foreignLoad(1),foreignLoad(2),
            cancel("quartermaster","q",10002,Power.ALLIANCE,150,1),cancel("quartermaster","q",10002,Power.ALLIANCE,150,2))) {
            val denied=run(r,captured)
            assertEquals(StrategyActionRejection.TARGET,denied.rejection,"${r.account} ${r.command} ${r.target}")
            assertSame(captured,denied.stocks);assertSame(pilots.getValue(r.account),denied.player)
        }

        // The stock itself belongs to the new owner, who can ship exactly what was seized.
        val export=StrategyActionRequest("quartermaster","q",10002,Power.ALLIANCE,1,TransportActions.PLAN,150,5,
            base=1050,target=1051,amount=70,value=TransportActions.NO_UNIT)
        assertEquals(StrategyActionRejection.RESOURCE,run(export.copy(amount=71),captured).rejection)
        val exported=run(export,captured);assertNull(exported.rejection);assertEquals(920,exported.player?.mcp)
        val own=assertNotNull(exported.stocks).strategic.transports.last()
        assertEquals(3,own.id);assertEquals(Power.ALLIANCE.country,own.country)
        assertNull(run(foreignLoad(own.id),assertNotNull(exported.stocks)).rejection)

        val delivered=run(load(1).copy(value=2),captured);assertNull(delivered.rejection);assertEquals(840,delivered.player?.mcp)
        val after=assertNotNull(delivered.stocks);assertTrue(after.strategic.transports.isEmpty())
        assertEquals(5030,after.bases.getValue(1049).supplies);assertEquals(70,after.bases.getValue(1050).supplies)
        assertEquals(StrategyActionRejection.TARGET,run(load(1).copy(value=2),after).rejection)
    }
    @Test fun onlyTheCarryingOutfitCanUnloadAndNoOtherOutfitInheritsSunkCargo() {
        val planned=assertNotNull(act(plan(),stocks()).stocks)
        val aboard=assertNotNull(act(load(1),planned).stocks)
        val dock=OutfitPosition(2488,1050)
        val carrier=aboard.outfits.getValue(200).copy(position=dock)
        val moved=aboard.copy(nextShipId=3,outfits=mapOf(200 to carrier,201 to carrier.copy(id=201,warehouseId=301,
                activeShips=ActiveShipUnits(listOf(ActiveShipUnit(2,hull,boats=boats))))),
            warehouses=aboard.warehouses+(301 to OutfitWarehouse(301,2,OutfitKind.TRANSPORT,1049,201)))
        val other=load(1).copy(outfit=201,value=2)
        val denied=act(other,moved)
        assertEquals(StrategyActionRejection.AUTHORITY,denied.rejection);assertSame(moved,denied.stocks);assertEquals(1000,denied.player?.mcp)
        val sunk=TransportActions.settleCargo(moved.copy(outfits=moved.outfits+(200 to TacticalLosses.apply(carrier,1,boats))),moved)
        assertTrue(sunk.strategic.transports.isEmpty());assertEquals(moved.bases,sunk.bases)
        for(r in listOf(other,load(1).copy(value=2))) {
            val gone=act(r,sunk)
            assertEquals(StrategyActionRejection.TARGET,gone.rejection);assertSame(sunk,gone.stocks);assertEquals(1000,gone.player?.mcp)
        }
    }
    @Test fun cancellingReturnsAnUnloadedPackageAndASunkCarrierLosesItsShare() {
        val s=assertNotNull(act(plan(),stocks()).stocks);val id=s.strategic.transports.single().id
        val cancel=StrategyActionRequest("officer","o",10000,Power.EMPIRE,1,TransportActions.CANCEL,25,5,target=id)
        assertEquals(920,act(cancel,s).player?.mcp,"cancelling costs MCP 80")
        val back=assertNotNull(act(cancel,s).stocks);assertEquals(stocks().bases,back.bases);assertTrue(back.strategic.transports.isEmpty())
        val aboard=assertNotNull(act(load(id),s).stocks)
        assertEquals(StrategyActionRejection.BUSY,act(cancel,aboard).rejection,"a loaded package cannot be cancelled")
        val half=aboard.copy(outfits=aboard.outfits+(200 to aboard.outfits.getValue(200).copy(position=OutfitPosition(2488,1050),
            activeShips=ActiveShipUnits(listOf(ActiveShipUnit(1,hull,boats=boats/2))))))
        val after=assertNotNull(act(load(id),half).stocks)
        assertEquals(100+1000*(boats/2)/boats,after.bases.getValue(1050).supplies);assertEquals(1,after.bases.getValue(1050).units.ships[cargo])
    }
    @Test fun fullWarehousesRejectCancellationAndUnloadingWithoutConsumingThePackageOrCp() {
        val planned=assertNotNull(act(plan(),stocks()).stocks)
        val pack=planned.strategic.transports.single()
        val source=planned.bases.getValue(1049).copy(supplies=Int.MAX_VALUE)
        val fullSource=planned.copy(bases=planned.bases+(1049 to source))
        val cancel=StrategyActionRequest("officer","o",10000,Power.EMPIRE,1,TransportActions.CANCEL,25,5,target=pack.id)
        val cancelled=act(cancel,fullSource)
        assertEquals(StrategyActionRejection.MAXIMUM,cancelled.rejection)
        assertEquals(fullSource,cancelled.stocks)
        assertEquals(officer,cancelled.player)

        val aboard=assertNotNull(act(load(pack.id),planned).stocks)
        val destination=aboard.bases.getValue(1050).copy(units=UnitInventory(ships=mapOf(cargo to 65535)))
        val moved=aboard.copy(bases=aboard.bases+(1050 to destination),outfits=aboard.outfits+
            (200 to aboard.outfits.getValue(200).copy(position=OutfitPosition(2488,1050))))
        val unloaded=act(load(pack.id),moved)
        assertEquals(StrategyActionRejection.MAXIMUM,unloaded.rejection)
        assertEquals(moved,unloaded.stocks)
        assertEquals(captain.copy(grid=2488,baseId=1050),unloaded.player)
        val size=UnitSpecifications.ships.single {it.kind==cargo.kind}.number
        val limit=minOf(65535,255*size)
        val existing=limit/size-2
        val spare=limit%size
        val otherGrade=cargo.copy(level=2)
        val free=destination.copy(units=UnitInventory(ships=mapOf(otherGrade to existing)),
            spareShips=SpareShipBoats(if(spare>0)mapOf(otherGrade to spare) else emptyMap()))
        val justOver=free.copy(spareShips=SpareShipBoats(mapOf(otherGrade to spare+1)))
        val blocked=moved.copy(bases=moved.bases+(1050 to justOver))
        val blockedResult=act(load(pack.id),blocked)
        assertEquals(StrategyActionRejection.MAXIMUM,blockedResult.rejection)
        assertEquals(blocked,blockedResult.stocks)
        assertEquals(captain.copy(grid=2488,baseId=1050),blockedResult.player)
        val retried=assertNotNull(act(load(pack.id),moved.copy(bases=moved.bases+(1050 to free))).stocks)
        assertEquals(mapOf(otherGrade to existing,cargo to 2),retried.bases.getValue(1050).units.ships)
        assertEquals(free.spareShips,retried.bases.getValue(1050).spareShips)
        assertTrue(retried.strategic.transports.isEmpty())
    }

    @Test fun cancellationChecksShipCapacityWithoutBlockingSuppliesOnlyIntoLegacyStock() {
        val initial=stocks()
        val planned=assertNotNull(act(plan(),initial).stocks)
        val full=planned.bases.getValue(1049).copy(units=UnitInventory(ships=mapOf(cargo.copy(level=2) to 256)))
        val legacy=planned.copy(bases=planned.bases+(1049 to full))
        val pack=legacy.strategic.transports.single()
        val cancel=StrategyActionRequest("officer","o",10000,Power.EMPIRE,1,TransportActions.CANCEL,25,5,target=pack.id)
        val rejected=act(cancel,legacy)
        assertEquals(StrategyActionRejection.MAXIMUM,rejected.rejection)
        assertEquals(legacy,rejected.stocks)
        assertEquals(officer,rejected.player)
        val suppliesOnly=legacy.copy(strategic=legacy.strategic.copy(transports=listOf(pack.copy(units=UnitInventory()))))
        val accepted=act(cancel,suppliesOnly)
        assertNull(accepted.rejection)
        assertEquals(full.units,accepted.stocks?.bases?.getValue(1049)?.units)
        assertEquals(full.supplies+pack.supplies,accepted.stocks?.bases?.getValue(1049)?.supplies)
    }

    @Test fun cancelledPackageIdCannotTargetAReplacement() {
        val initial=stocks()
        val legacy=initial.copy(strategic=initial.strategic.copy(
            transports=listOf(TransportPackage(41,CountryId(2),1049,1050,1))))
        val legacyCancel=StrategyActionRequest("officer","o",10000,Power.EMPIRE,1,TransportActions.CANCEL,25,5,target=41)
        val clearedLegacy=assertNotNull(act(legacyCancel,legacy).stocks)
        assertTrue(clearedLegacy.strategic.transports.isEmpty())
        val planned=assertNotNull(act(plan(),clearedLegacy).stocks)
        val first=planned.strategic.transports.last()
        assertEquals(42,first.id)
        val cancel=StrategyActionRequest("officer","o",10000,Power.EMPIRE,1,TransportActions.CANCEL,25,5,target=first.id)
        val cancelled=assertNotNull(act(cancel,planned).stocks)
        val replacement=assertNotNull(act(plan(),cancelled).stocks)
        assertEquals(listOf(43),replacement.strategic.transports.map {it.id})
        assertEquals(StrategyActionRejection.TARGET,act(cancel,replacement).rejection)
        assertEquals(StrategyActionRejection.TARGET,act(load(first.id),replacement).rejection)

        val exhausted=initial.copy(strategic=initial.strategic.copy(lastTransportId=Int.MAX_VALUE))
        assertEquals(StrategyActionRejection.MAXIMUM,act(plan(),exhausted).rejection)
    }

    @Test fun cardsStockAndCapacityAreChecked() {
        assertEquals(StrategyActionRejection.CARD,act(plan().copy(card=24),stocks()).rejection)
        assertEquals(StrategyActionRejection.RESOURCE,act(plan(supplies=6000),stocks()).rejection)
        assertEquals(StrategyActionRejection.RESOURCE,act(plan(count=5),stocks()).rejection)
        assertEquals(StrategyActionRejection.TARGET,act(plan().copy(target=1049),stocks()).rejection)
        val big=assertNotNull(act(plan(supplies=4000,kind=TransportActions.NO_UNIT,count=0),stocks()).stocks)
        val room=OutfitSupplies.capacity(big.outfits.getValue(200))
        if(room<4000)assertEquals(StrategyActionRejection.TROOPS,act(load(big.strategic.transports.single().id),big).rejection)
        assertEquals(StrategyActionRejection.CARD,act(load(1).copy(card=39),big).rejection)
    }
    @Test fun onlyTheCurrentSourceOwnersPlansCountTowardItsQuota() {
        val historical=List(TransportActions.PER_BASE) {
            TransportPackage(it+1,Power.ALLIANCE.country,1049,1050,1)
        }
        val current=List(TransportActions.PER_BASE-1) {
            TransportPackage(historical.size+it+1,Power.EMPIRE.country,1049,1050,1)
        }
        val initial=stocks()
        val before=initial.copy(strategic=initial.strategic.copy(transports=historical+current,
            lastTransportId=historical.size+current.size))
        val request=plan(supplies=1,kind=TransportActions.NO_UNIT,count=0)
        val accepted=act(request,before)
        assertNull(accepted.rejection)
        assertEquals(officer.mcp-80,accepted.player?.mcp)
        val atLimit=assertNotNull(accepted.stocks)
        assertEquals(before.bases.getValue(1049).supplies-1,atLimit.bases.getValue(1049).supplies)
        assertEquals(historical,atLimit.strategic.transports.filter {it.country==Power.ALLIANCE.country})
        assertEquals(TransportActions.PER_BASE,atLimit.strategic.transports.count {it.country==Power.EMPIRE.country})

        val loaded=assertNotNull(act(load(atLimit.strategic.lastTransportId),atLimit).stocks)
        assertEquals(200,loaded.strategic.transports.last().carrier)
        val rejected=act(request,loaded)
        assertEquals(StrategyActionRejection.MAXIMUM,rejected.rejection)
        assertEquals(loaded,rejected.stocks)
        assertEquals(officer,rejected.player)
    }

    @Test fun shipLossIsCommittedBeforeReinforcementAndWipedCargoCannotReturn() {
        val planned=assertNotNull(act(plan(),stocks()).stocks)
        val loaded=assertNotNull(act(load(1),planned).stocks)
        val other=loaded.outfits.getValue(200).copy(id=201,warehouseId=301,commanderId=0,
            activeShips=ActiveShipUnits(listOf(ActiveShipUnit(2,hull,boats=boats))))
        val otherPack=loaded.strategic.transports.single().copy(id=2,carrier=201)
        val aboard=loaded.copy(outfits=loaded.outfits+(201 to other),
            warehouses=loaded.warehouses+(301 to OutfitWarehouse(301,2,OutfitKind.TRANSPORT,1049,201)),
            nextShipId=3,strategic=loaded.strategic.copy(transports=loaded.strategic.transports+otherPack,lastTransportId=otherPack.id))
        val store=object:PlanetStockStore {
            var saved=aboard
            override fun load()=saved
            override fun save(stocks:PlanetStocks){saved=stocks}
        }
        val now=session.gameMillis/1000
        val production=PlanetProduction(galaxy,store,now,PlanetProductionPolicy())
        val initial=production.settle(1,now)
        val carrier=initial.outfits.getValue(200)
        val half=TacticalLosses.apply(carrier,1,boats/2)
        val damaged=production.replace(initial,initial.copy(outfits=initial.outfits+(200 to half)))
        assertEquals(boats-boats/2,store.saved.strategic.transports.single {it.id==1}.survivingBoats)
        val restored=production.replace(damaged,damaged.copy(outfits=damaged.outfits+
            (200 to carrier.copy(position=OutfitPosition(2488,1050)))))
        val unloaded=assertNotNull(act(load(1),restored).stocks)
        assertEquals(restored.bases.getValue(1050).supplies+1000*(boats-boats/2)/boats,
            unloaded.bases.getValue(1050).supplies)
        val secondHit=TacticalLosses.apply(restored.outfits.getValue(200),1,boats/4)
        val damagedAgain=production.replace(restored,restored.copy(outfits=restored.outfits+(200 to secondHit)))
        val remaining=(boats-boats/2)*(boats-boats/4)/boats
        assertEquals(remaining,damagedAgain.strategic.transports.single {it.id==1}.survivingBoats)
        val wiped=TacticalLosses.apply(secondHit,1,boats)
        val destroyed=production.replace(damagedAgain,damagedAgain.copy(outfits=damagedAgain.outfits+(200 to wiped)))
        assertEquals(listOf(otherPack),destroyed.strategic.transports)
        val reinforced=production.replace(destroyed,destroyed.copy(outfits=restored.outfits))
        assertEquals(StrategyActionRejection.TARGET,act(load(1),reinforced).rejection)
    }

    @Test fun partialLossRemovesOnlyPackagesWithNoDeliverableCargo() {
        val tiny = assertNotNull(act(plan(supplies=1,count=1),stocks()).stocks)
        val planned = assertNotNull(act(plan(supplies=2,kind=TransportActions.NO_UNIT,count=0),tiny).stocks)
        val aboard = assertNotNull(act(load(2),assertNotNull(act(load(1),planned).stocks)).stocks)
        val store = object : PlanetStockStore {
            var saved = aboard
            override fun load() = saved
            override fun save(stocks: PlanetStocks) { saved = stocks }
        }
        val now = session.gameMillis / 1000
        val production = PlanetProduction(galaxy,store,now,PlanetProductionPolicy())
        val before = production.settle(1,now)
        val carrier = before.outfits.getValue(200)
        val damaged = TacticalLosses.apply(carrier,1,1)
        val lost = production.replace(before,before.copy(outfits=before.outfits+(200 to damaged)))
        val remaining = lost.strategic.transports.single()
        assertEquals(2,remaining.id)
        assertEquals(1,TransportActions.delivered(remaining,boats-1).first)
        assertEquals(2,lost.strategic.transportIdFloor)
        assertEquals(before.bases,lost.bases)
        assertEquals(lost,store.saved)

        val reopened = PlanetProduction(galaxy,store,now,PlanetProductionPolicy()).settle(1,now)
        val rejected = act(load(1),reopened)
        assertEquals(StrategyActionRejection.TARGET,rejected.rejection)
        assertEquals(captain.mcp,rejected.player?.mcp)
        assertEquals(reopened,rejected.stocks)
    }

    @Test fun lostCargoReleasesMaterialAndUnitSlotsForTheNextLoad() {
        val initial=stocks()
        val outfit=initial.outfits.getValue(200)
        val capacity=OutfitSupplies.capacity(outfit)-outfit.supplies
        val slots=TransportActions.unitSlots(outfit)
        val existing=TransportPackage(1,CountryId(2),1049,1050,capacity,
            UnitInventory(ships=mapOf(cargo to slots)),carrier=200,carrierBoats=boats)
        val pending=TransportPackage(2,CountryId(2),1049,1050,1,UnitInventory(ships=mapOf(cargo to 1)))
        fun state(carried:TransportPackage)=initial.copy(strategic=StrategicState(transports=listOf(carried,pending)))
        assertEquals(StrategyActionRejection.TROOPS,act(load(2),state(existing)).rejection)
        val loaded=assertNotNull(act(load(2),state(existing.copy(survivingBoats=boats/2))).stocks)
        assertEquals(200,loaded.strategic.transports.single {it.id==2}.carrier)
    }

    @Test fun deliveredScalesByTheSurvivingShare() {
        val p=TransportPackage(1,CountryId(2),1049,1050,1000,UnitInventory(mapOf(cargo to 3)),carrier=200,carrierBoats=100)
        assertEquals(1000 to p.units,TransportActions.delivered(p,100))
        assertEquals(0,TransportActions.delivered(p,0).first);assertTrue(TransportActions.delivered(p,0).second.ships.isEmpty())
        assertEquals(500,TransportActions.delivered(p,50).first);assertEquals(1,TransportActions.delivered(p,50).second.ships[cargo])
    }
}
