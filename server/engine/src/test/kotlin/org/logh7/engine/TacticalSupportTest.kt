package org.logh7.engine

import org.junit.jupiter.api.Test
import kotlin.test.*

class TacticalSupportTest {
    @Test fun supportUsesTheMovingBerthEvenWhenTheTargetHasNoSavedMotion() {
        val mobile = Galaxy(galaxy.systems,galaxy.bases.map {it.copy(grid=2488,kind=1,mobile=true)},galaxy.starts)
        val base = mobile.bases.single()
        val berth = TacticalPosture(2488,TacticalShipMode.ANCHORED,base.id)
        val start = TacticalPoint(80f,0f)
        val stopped = TacticalMotion(2488,now,TacticalPose(start,0f),0f,0f,listOf(start))
        val moving = TacticalMotion(2488,now,TacticalPose(start,0f),TacticalFortressMotion.VELOCITY,0f,
            listOf(TacticalPoint(80f,20f)),waitSeconds=0)
        for (sourceFollowsBerth in listOf(false,true)) {
            val s = state()
            s.players = s.players.mapValues {(_,p)->p.copy(motion=stopped)}
            val own = s.stocks.outfits.getValue(1)
            val ships = own.activeShips!!.values.map {
                if(it.id==1)it.copy(posture=berth.takeIf {sourceFollowsBerth},
                    tactical=NpcTacticalState(stopped,now,now))
                else it.copy(posture=berth,tactical=null)
            }
            s.stocks=s.stocks.copy(outfits=s.stocks.outfits+(1 to own.copy(activeShips=ActiveShipUnits(ships))),
                tacticalCommands=s.stocks.tacticalCommands.copy(fortresses=mapOf(base.id to TacticalFortressMotion(2488,moving))))
            val navigation=Navigation(mobile,s.nav,NavigationPolicy())
            val production=PlanetProduction(mobile,s.inventory,rules.startSeconds,PlanetProductionPolicy()).also {it.settle(1,now)}
            val accepted=TacticalSupportOperations.accept(request(TacticalSupportAction.SUPPLY,2),session,mobile,navigation,
                production,production.snapshot(1)!!,s.commit,24)
            val ready=assertNotNull(accepted.supportReadyAt)
            val events=mutableListOf<TacticalSupportResult>()
            TacticalCombat.settle(session.copy(gameMillis=ready*1000),mobile,navigation,production,s.commit,onSupport=events::add)
            assertEquals(!sourceFollowsBerth,events.single().cancelled)
            val balance=OutfitSupplies.distribution(s.stocks.outfits.getValue(1))
            assertEquals(if(sourceFollowsBerth)10000 else 0,balance.getValue(2))
            assertEquals(10000,balance.values.sum())
        }
    }

    @Test fun supplyUsesCurrentOrbitalPositionsForCommanderSourceAndTargetAfterIndependentAnchorTimes() {
        val at=now+1000;val timed=session.copy(gameMillis=at*1000)
        val moving=Galaxy(galaxy.systems,galaxy.bases.map {it.copy(grid=2488,radius=20f,cycle=1000)},galaxy.starts)
        val base=moving.bases.single();val posture=TacticalPosture(2488,TacticalShipMode.ANCHORED,base.id)
        fun anchored(at:Long,offset:Float):TacticalMotion {
            val point=TacticalBasePosition.at(base,at).let {TacticalPoint(it.x,it.y+offset)}
            return TacticalMotion(2488,at,TacticalPose(point,0f),0f,0f,listOf(point))
        }
        val s=state();s.players=s.players.mapValues {(_,v)->v.copy(posture=posture,motion=anchored(at-750,.5f))}
        val own=s.stocks.outfits.getValue(1)
        s.stocks=s.stocks.copy(outfits=s.stocks.outfits+(1 to own.copy(activeShips=ActiveShipUnits(own.activeShips!!.values.map {
            it.copy(posture=posture,tactical=NpcTacticalState(anchored(at-if(it.id==1)250 else 500,if(it.id==1)0f else .8f),at,at))}))))
        val n=Navigation(moving,s.nav,NavigationPolicy())
        val p=PlanetProduction(moving,s.inventory,rules.startSeconds,PlanetProductionPolicy()).also {it.settle(1,at)}
        assertNotNull(TacticalSupportOperations.accept(request(TacticalSupportAction.SUPPLY,2),timed,moving,n,p,p.snapshot(1)!!,s.commit,24).player)
        val out=mutableListOf<TacticalSupportResult>()
        TacticalCombat.settle(session.copy(gameMillis=(at+120)*1000),moving,n,p,s.commit,onSupport=out::add)
        assertFalse(out.single().cancelled);assertEquals(10000,out.single().targetSupplies)
        assertEquals(0,OutfitSupplies.distribution(s.stocks.outfits.getValue(1)).getValue(1))
    }
    private val rules=SessionRules.load()
    private val session=SessionSimulation(rules).also {it.join("pilot",Power.EMPIRE,false,"current")}.exportState()
    private val now=session.gameMillis/1000
    private val galaxy=Galaxy(listOf(GalaxySystem(3,2487,4,"Home",3),GalaxySystem(4,2488,4,"Battle",3)),
        listOf(GalaxyBase(1000,2487,80,0,"Home",0,20f,86400,0,0f,2f)),Power.entries.associateWith {2487})
    private fun ai(y:Float)=NpcTacticalState(TacticalMotion(2488,now,TacticalPose(TacticalPoint(0f,y),0f),0f,0f,
        listOf(TacticalPoint(0f,y))),now,now)
    private class State(var players:Map<String,Navigator>,var stocks:PlanetStocks) {
        var fail=false
        val nav=object:NavigationStore {override fun load()=players;override fun save(players:Map<String,Navigator>){this@State.players=players}}
        val inventory=object:PlanetStockStore {override fun load()=stocks;override fun save(stocks:PlanetStocks){this@State.stocks=stocks}}
        val commit=WorldStateCommitter {p,s->if(fail)throw java.io.IOException("disk"); players=p.toMap();stocks=checkNotNull(s)}
    }
    private fun state(repair:Boolean=false):State {
        val kind=ProductionUnits.definitions.first {it.ship && it.power==2 && it.name.startsWith(if(repair)"工作艦" else "輸送艦")}.kind
        val stack=UnitStack(kind);val target=UnitStack(32);val enemy=UnitStack(ProductionUnits.definitions.first {it.ship && it.power==3}.kind)
        val player=Navigator(1,10000,Power.EMPIRE,2488,1000,1000,900,cpPaused=true,supplies=400,
            hull=FlagshipHull(0,now,hp=40),motion=ai(0.5f).motion)
        val outfit=OutfitStock(1,2,OutfitKind.FLEET,1000,10,commanderId=10000,
            units=UnitInventory(mapOf(stack to 1,target to 1)),supplies=10000,
            activeShips=ActiveShipUnits(listOf(ActiveShipUnit(1,stack,tactical=ai(0f),supplies=10000),
                ActiveShipUnit(2,target,250,ai(0.8f),supplies=0,damaged=30))),position=OutfitPosition(2488))
        return State(mapOf("pilot" to player),PlanetStocks(1,0,mapOf(1000 to PlanetStock(1000,2,0,100,100,100)),
            outfits=mapOf(1 to outfit,2 to OutfitStock(2,3,OutfitKind.FLEET,1000,20,
                units=UnitInventory(mapOf(enemy to 1)),activeShips=ActiveShipUnits(listOf(ActiveShipUnit(99,enemy))),position=OutfitPosition(2488))),
            warehouses=mapOf(10 to OutfitWarehouse(10,2,OutfitKind.FLEET,1000,1),20 to OutfitWarehouse(20,3,OutfitKind.FLEET,1000,2)),
            deploymentInitialized=true,nextShipId=100))
    }
    private fun production(s:State)=PlanetProduction(galaxy,s.inventory,rules.startSeconds,PlanetProductionPolicy()).also {it.settle(1,now)}
    private fun request(action:TacticalSupportAction,target:Int)=NavigationRequest("pilot",10000,Power.EMPIRE,"current",1,
        shipKind=0,tacticalSupport=TacticalSupport(action,1,target))
    private fun accept(s:State,nav:Navigation,p:PlanetProduction,r:NavigationRequest,at:Long=now)=
        TacticalSupportOperations.accept(r,session.copy(gameMillis=at*1000),galaxy,nav,p,p.snapshot(1)!!,s.commit,24)
    private fun settle(s:State,nav:Navigation,p:PlanetProduction,at:Long,out:MutableList<TacticalSupportResult>)=
        TacticalCombat.settle(session.copy(gameMillis=at*1000),galaxy,nav,p,s.commit,onSupport=out::add)

    @Test fun supplyIsDelayedAtomicConservedAndNotRepeatedAfterReload() {
        val s=state();var nav=Navigation(galaxy,s.nav,NavigationPolicy());val p=production(s)
        val accepted=accept(s,nav,p,request(TacticalSupportAction.SUPPLY,1010000))
        assertNotNull(accepted.player);assertEquals(now+120,accepted.supportReadyAt)
        assertEquals(400,s.players.getValue("pilot").supplies)
        assertEquals(10000,s.stocks.outfits.getValue(1).supplies)
        assertEquals(NavigationRejection.BUSY,accept(s,nav,p,request(TacticalSupportAction.SUPPLY,2)).rejection)
        val out=mutableListOf<TacticalSupportResult>()
        settle(s,nav,p,now+119,out);assertTrue(out.isEmpty())
        nav=Navigation(galaxy,s.nav,NavigationPolicy())
        settle(s,nav,p,now+120,out)
        assertEquals(10000,s.players.getValue("pilot").supplies)
        assertEquals(400,s.stocks.outfits.getValue(1).supplies)
        assertEquals(mapOf(1 to 400,2 to 0),OutfitSupplies.distribution(s.stocks.outfits.getValue(1)))
        assertNull(s.stocks.outfits.getValue(1).activeShips!!.values.first().support)
        assertEquals(1,out.size);assertEquals(10000,out.single().targetSupplies)
        assertEquals(mapOf(10000 to "current"),out.single().recipients)
        settle(s,nav,p,now+240,out);assertEquals(1,out.size)
    }

    @Test fun savedSupportCancelsWhenTheOnlyEnemyCountryIsEliminated() {
        val state = state()
        val navigation = Navigation(galaxy, state.nav, NavigationPolicy())
        val production = production(state)
        val ready = assertNotNull(accept(state, navigation, production,
            request(TacticalSupportAction.SUPPLY, 2)).supportReadyAt)
        val before = state.stocks.outfits.getValue(1)
        val country = Power.ALLIANCE.country
        val continuing = session.copy(gameMillis = ready * 1000,
            countries = setOf(Power.EMPIRE.country, country, CountryId(42)),
            eliminated = mapOf(country to CountryDefeat(EndReason.SYSTEMS_REDUCED, now)))
        val results = mutableListOf<TacticalSupportResult>()
        val after = TacticalSupportOperations.advance(continuing, galaxy, state.players.toMutableMap(), state.stocks, results)
        val source = after.outfits.getValue(1)
        assertTrue(results.single().cancelled)
        assertNull(source.activeShips!!.values.first().support)
        assertEquals(OutfitSupplies.distribution(before), OutfitSupplies.distribution(source))
    }

    @Test fun supportRechecksContactAfterTheLastHostileRetreatsInTheSameTick() {
        for(leaves in listOf(true,false)) {
            val s=state()
            val enemy=s.stocks.outfits.getValue(2)
            val ship=assertNotNull(enemy.activeShips).values.single()
            val supportAt=now+40
            val ready=supportAt+120
            val retreat=TacticalRetreat(2489,ready-155+if(leaves)0 else 1,5,150)
            val edge=TacticalPoint(280f,0f)
            val motion=TacticalMotion(2488,now,TacticalPose(edge,0f),0f,0f,listOf(edge))
            val withdrawing=ship.copy(tactical=NpcTacticalState(motion,ready+1,ready+1,retreat=retreat))
            s.stocks=s.stocks.copy(outfits=s.stocks.outfits+(2 to enemy.copy(activeShips=ActiveShipUnits(listOf(withdrawing)))))
            val nav=Navigation(galaxy,s.nav,NavigationPolicy())
            val p=production(s)
            assertEquals(ready,accept(s,nav,p,request(TacticalSupportAction.SUPPLY,2),at=supportAt).supportReadyAt)
            val out=mutableListOf<TacticalSupportResult>()
            TacticalCombat.settle(session.copy(gameMillis=ready*1000),galaxy,nav,p,s.commit,
                npcPolicy=NpcTacticalPolicy(),onSupport=out::add)

            assertEquals(if(leaves)2489 else 2488,s.stocks.outfits.getValue(2).positionIn(galaxy).grid)
            assertEquals(!leaves,s.players.getValue("pilot").cpPaused)
            val source=s.stocks.outfits.getValue(1)
            assertNull(assertNotNull(source.activeShips).values.first().support)
            assertEquals(leaves,out.single().cancelled)
            val transferred=if(leaves)0 else 10000
            assertEquals(mapOf(1 to 10000-transferred,2 to transferred),OutfitSupplies.distribution(source))
        }
    }

    @Test fun deceasedCommanderCannotStartOrFinishSavedSupport() {
        for(action in TacticalSupportAction.entries) {
            val s=state(repair=action==TacticalSupportAction.REPAIR)
            val command=request(action,2)
            assertNotNull(accept(s,Navigation(galaxy,s.nav,NavigationPolicy()),production(s),command).player)
            s.stocks=s.stocks.copy(strategic=s.stocks.strategic.copy(people=mapOf(10000 to StrategicPerson(deceasedAt=1))))
            val nav=Navigation(galaxy,s.nav,NavigationPolicy())
            val stock=production(s)
            val before=s.stocks.outfits.getValue(1)
            val units=before.activeShips!!.values
            assertNotNull(units.first().support)
            assertEquals(NavigationRejection.IDENTITY,accept(s,nav,stock,command).rejection)
            val out=mutableListOf<TacticalSupportResult>()
            settle(s,nav,stock,now+120,out)
            assertTrue(out.single().cancelled)
            assertEquals(before.copy(activeShips=ActiveShipUnits(listOf(units.first().copy(support=null),units.last()))),
                s.stocks.outfits.getValue(1))
            settle(s,nav,stock,now+240,out)
            assertEquals(1,out.size)
        }
    }

    @Test fun eliminatedFleetCancelsSavedRepairAndSupplyWithoutSpendingCargo() {
        assertSupportCancelled(detained=false)
    }

    @Test fun detainedCommanderCancelsSavedRepairAndSupplyWithoutSpendingCargo() {
        assertSupportCancelled(detained=true)
    }

    private fun assertSupportCancelled(detained:Boolean) {
        for(action in TacticalSupportAction.entries) {
            val s=state(repair=action==TacticalSupportAction.REPAIR)
            val command=request(action,2)
            val accepted=accept(s,Navigation(galaxy,s.nav,NavigationPolicy()),production(s),command)
            val readyAt=assertNotNull(accepted.supportReadyAt)
            val before=s.stocks.outfits.getValue(1)
            val units=before.activeShips!!.values
            if(detained) {
                val pilot=s.players.getValue("pilot")
                val detention=Detention(pilot.characterId,Power.EMPIRE.country,now,readyAt+1)
                s.stocks=s.stocks.copy(social=s.stocks.social.copy(justice=JusticeState(detentions=mapOf(pilot.characterId to detention))))
                assertEquals(NavigationRejection.BUSY,accept(s,Navigation(galaxy,s.nav,NavigationPolicy()),production(s),command).rejection)
            }
            val defeated=session.copy(gameMillis=readyAt*1000,
                eliminated=if(detained)emptyMap() else mapOf(Power.EMPIRE.country to CountryDefeat(EndReason.SYSTEMS_REDUCED,now)))
            val out=mutableListOf<TacticalSupportResult>()
            TacticalCombat.settle(defeated,galaxy,Navigation(galaxy,s.nav,NavigationPolicy()),production(s),
                s.commit,onSupport=out::add)
            assertTrue(out.single().cancelled)
            assertEquals(before.copy(activeShips=ActiveShipUnits(listOf(units.first().copy(support=null),units.last()))),
                s.stocks.outfits.getValue(1))
        }
    }

    @Test fun deceasedFlagshipCannotReceiveNewOrSavedSupport() {
        for(action in TacticalSupportAction.entries) {
            val s=state(repair=action==TacticalSupportAction.REPAIR)
            val recipient=s.players.getValue("pilot").copy(characterId=10001)
            s.players=s.players+("recipient" to recipient)
            val command=request(action,recipient.unitId)
            val dead=s.stocks.strategic.copy(people=mapOf(10001 to StrategicPerson(deceasedAt=1)))
            val before=s.stocks
            s.stocks=before.copy(strategic=dead)
            assertEquals(NavigationRejection.TARGET,
                accept(s,Navigation(galaxy,s.nav,NavigationPolicy()),production(s),command).rejection)
            s.stocks=before
            assertNotNull(accept(s,Navigation(galaxy,s.nav,NavigationPolicy()),production(s),command).player)
            s.stocks=s.stocks.copy(strategic=dead)
            val out=mutableListOf<TacticalSupportResult>()
            settle(s,Navigation(galaxy,s.nav,NavigationPolicy()),production(s),now+120,out)
            assertTrue(out.single().cancelled)
            assertEquals(recipient.supplies,s.players.getValue("recipient").supplies)
            assertEquals(recipient.hull!!.hp,s.players.getValue("recipient").hull!!.hp)
            assertEquals(before.outfits.getValue(1).supplies,s.stocks.outfits.getValue(1).supplies)
            assertNull(s.stocks.outfits.getValue(1).activeShips!!.values.first().support)
        }
    }

    @Test fun aLostSupplierOrRecipientNeitherConsumesNorCreatesResources() {
        for(action in TacticalSupportAction.entries)for(change in listOf("source sunk","ship sunk","returned","defected")) {
            val label="$action, $change"
            val s=state(repair=action==TacticalSupportAction.REPAIR)
            val recipient=s.players.getValue("pilot").copy(characterId=10001)
            s.players=s.players+("recipient" to recipient)
            val target=if(change=="returned" || change=="defected")recipient.unitId else 2
            assertNotNull(accept(s,Navigation(galaxy,s.nav,NavigationPolicy()),production(s),request(action,target)).player,label)
            fun lose(unit:Int,boats:Int) {
                s.stocks=s.stocks.copy(outfits=s.stocks.outfits+(1 to TacticalLosses.apply(s.stocks.outfits.getValue(1),unit,boats)))
            }
            when(change) {
                "source sunk" -> lose(1,300)
                "ship sunk" -> lose(2,300)
                "returned" -> s.players=s.players+("recipient" to recipient.copy(grid=2487,cpPaused=false,motion=null))
                else -> s.players=s.players+("recipient" to recipient.copy(country=Power.ALLIANCE.country,
                    shipStyle=ShipStyleId.fromLegacy(Power.ALLIANCE),hull=FlagshipHull(89,now,hp=40)))
            }
            val before=s.stocks.outfits.getValue(1);val changed=s.players.getValue("recipient")
            val nav=Navigation(galaxy,s.nav,NavigationPolicy());val p=production(s)
            val out=mutableListOf<TacticalSupportResult>()
            settle(s,nav,p,now+120,out);settle(s,nav,p,now+120,out)
            // A sunk supplier loses its order with its hull, so only a surviving supplier reports a cancellation.
            if(change=="source sunk")assertTrue(out.isEmpty(),label) else assertTrue(out.single().cancelled,label)
            val after=s.stocks.outfits.getValue(1)
            assertEquals(OutfitSupplies.distribution(before),OutfitSupplies.distribution(after),label)
            assertEquals(before.supplies,after.supplies,label)
            assertEquals(before.activeShips!!.values.map {it.boats to it.damaged},after.activeShips!!.values.map {it.boats to it.damaged},label)
            assertTrue(after.activeShips.values.all {it.support==null},label)
            assertEquals(changed.supplies,s.players.getValue("recipient").supplies,label)
            assertEquals(changed.hull!!.hp,s.players.getValue("recipient").hull!!.hp,label)
        }
    }

    @Test fun fireAndSupplyDueTogetherSettleOnceAcrossASaveFailureAndReopening() {
        val s=state()
        val enemy=s.stocks.outfits.getValue(2);val point=TacticalPoint(2f,.5f)
        s.stocks=s.stocks.copy(outfits=s.stocks.outfits+(2 to enemy.copy(activeShips=ActiveShipUnits(enemy.activeShips!!.values.map {
            it.copy(tactical=NpcTacticalState(TacticalMotion(2488,now,TacticalPose(point,0f),0f,0f,listOf(point)),now,now))}))))
        val boats=enemy.activeShips.values.single().boats
        var nav=Navigation(galaxy,s.nav,NavigationPolicy());var p=production(s)
        val shot=NavigationRequest("pilot",10000,Power.EMPIRE,"current",1,captainCard=59,shipKind=0,
            tacticalShoot=TacticalShoot(listOf(1010000),TacticalWeapon.MISSILE.wire,1,99))
        assertNotNull(accept(s,nav,p,request(TacticalSupportAction.SUPPLY,1010000)).player)
        assertNull(TacticalCombat.accept(shot,session,galaxy,nav,p.snapshot(1)!!,s.commit,24).rejection)
        val players=s.players;val stocks=s.stocks
        val out=mutableListOf<TacticalSupportResult>()
        s.fail=true
        assertFailsWith<java.io.IOException> {settle(s,nav,p,now+120,out)}
        assertTrue(out.isEmpty());assertEquals(players,s.players);assertEquals(stocks,s.stocks)
        s.fail=false
        nav=Navigation(galaxy,s.nav,NavigationPolicy());p=production(s)
        val hits=settle(s,nav,p,now+120,out)
        val hit=hits.single().hit
        fun check() {
            val pilot=s.players.getValue("pilot");val supplier=s.stocks.outfits.getValue(1)
            assertEquals(10000,pilot.supplies)
            assertEquals(400+10000-1,pilot.supplies+supplier.supplies)
            assertEquals(boats-hit.destroyed,s.stocks.outfits.getValue(2).activeShips!!.values.single().boats)
            assertNull(pilot.fire!!.pending);assertNull(supplier.activeShips!!.values.first().support)
        }
        assertTrue(hit.destroyed>0);assertEquals(10000,out.single().targetSupplies);check()
        assertTrue(settle(s,nav,p,now+120,out).isEmpty());check()
        nav=Navigation(galaxy,s.nav,NavigationPolicy());p=production(s)
        assertTrue(settle(s,nav,p,now+240,out).isEmpty());check()
        assertEquals(1,out.size)
    }

    @Test fun aConfusedSupportShipCannotStartOrFinishACommand() {
        for(action in TacticalSupportAction.entries) {
            val s=state(repair=action==TacticalSupportAction.REPAIR)
            val command=request(action,2)
            val before=s.stocks
            val confused=before.tacticalCommands.copy(morale=mapOf(1 to 15))
            s.stocks=before.copy(tacticalCommands=confused)
            assertEquals(NavigationRejection.TARGET,
                accept(s,Navigation(galaxy,s.nav,NavigationPolicy()),production(s),command).rejection)
            s.stocks=before
            assertNotNull(accept(s,Navigation(galaxy,s.nav,NavigationPolicy()),production(s),command).player)
            s.stocks=s.stocks.copy(tacticalCommands=s.stocks.tacticalCommands.copy(morale=confused.morale))
            val out=mutableListOf<TacticalSupportResult>()
            settle(s,Navigation(galaxy,s.nav,NavigationPolicy()),production(s),now+120,out)
            assertTrue(out.single().cancelled)
            assertEquals(before.outfits.getValue(1),s.stocks.outfits.getValue(1))
        }
    }

    @Test fun supportCannotOverlapAQueuedPostureChangeOrRetreat() {
        for(retreat in listOf(false,true)) {
            val s=state()
            val command=request(TacticalSupportAction.SUPPLY,2)
            val before=s.stocks
            fun queueMovement(stocks:PlanetStocks):PlanetStocks {
                val outfit=stocks.outfits.getValue(1)
                val ships=outfit.activeShips!!.values.map {u->
                    if(u.id!=1)u
                    else if(retreat)u.copy(tactical=u.tactical!!.copy(retreat=TacticalRetreat(2487,now,120,3600)))
                    else u.copy(posture=TacticalPosture(2488,order=TacticalPostureOrder(
                        10000,TacticalShipMode.BATTLE,0,now,now+300)))
                }
                return stocks.copy(outfits=stocks.outfits+(1 to outfit.copy(activeShips=ActiveShipUnits(ships))))
            }
            s.stocks=queueMovement(before)
            assertEquals(NavigationRejection.BUSY,
                accept(s,Navigation(galaxy,s.nav,NavigationPolicy()),production(s),command).rejection)
            s.stocks=before
            assertNotNull(accept(s,Navigation(galaxy,s.nav,NavigationPolicy()),production(s),command).player)
            s.stocks=queueMovement(s.stocks)
            val out=mutableListOf<TacticalSupportResult>()
            settle(s,Navigation(galaxy,s.nav,NavigationPolicy()),production(s),now+120,out)
            assertTrue(out.single().cancelled)
            val outfit=s.stocks.outfits.getValue(1)
            assertNull(outfit.activeShips!!.values.first().support)
            assertEquals(OutfitSupplies.distribution(before.outfits.getValue(1)),OutfitSupplies.distribution(outfit))
        }
    }

    @Test fun aSupportOrderWithNothingLeftToTransferIsCancelledInsteadOfCompleted() {
        for(action in TacticalSupportAction.entries) {
            val s=state(repair=action==TacticalSupportAction.REPAIR)
            val pilot=s.players.getValue("pilot")
            val command=request(action,pilot.unitId)
            assertNotNull(accept(s,Navigation(galaxy,s.nav,NavigationPolicy()),production(s),command).player)
            val queued=s.players.getValue("pilot")
            val restored=if(action==TacticalSupportAction.SUPPLY)queued.copy(supplies=10000)
                else queued.copy(hull=queued.hull!!.copy(hp=100))
            s.players=s.players+("pilot" to restored)
            val nav=Navigation(galaxy,s.nav,NavigationPolicy())
            val production=production(s)
            val out=mutableListOf<TacticalSupportResult>()
            settle(s,nav,production,now+120,out)
            assertTrue(out.single().cancelled)
            assertEquals(10000,s.stocks.outfits.getValue(1).supplies)
            assertNull(s.stocks.outfits.getValue(1).activeShips!!.values.first().support)
            settle(s,nav,production,now+240,out)
            assertEquals(1,out.size)
        }
    }

    @Test fun supportRequiresAtLeastOneOperationalShipAtAdmissionAndSettlement() {
        for(action in TacticalSupportAction.entries) {
            val s=state(repair=action==TacticalSupportAction.REPAIR)
            val command=request(action,2)
            fun damageSource(stocks:PlanetStocks,operational:Int):PlanetStocks {
                val fleet=stocks.outfits.getValue(1)
                val ships=fleet.activeShips!!.values.map {u->
                    if(u.id==1)u.copy(damaged=u.boats-operational) else u
                }
                return stocks.copy(outfits=stocks.outfits+(1 to fleet.copy(activeShips=ActiveShipUnits(ships))))
            }
            val before=s.stocks
            s.stocks=damageSource(before,0)
            assertEquals(NavigationRejection.TARGET,
                accept(s,Navigation(galaxy,s.nav,NavigationPolicy()),production(s),command).rejection)
            s.stocks=damageSource(before,1)
            assertNotNull(accept(s,Navigation(galaxy,s.nav,NavigationPolicy()),production(s),command).player)
            s.stocks=damageSource(s.stocks,0)
            val out=mutableListOf<TacticalSupportResult>()
            settle(s,Navigation(galaxy,s.nav,NavigationPolicy()),production(s),now+120,out)
            assertTrue(out.single().cancelled)
            val fleet=s.stocks.outfits.getValue(1)
            assertNull(fleet.activeShips!!.values.first().support)
            assertEquals(before.outfits.getValue(1).activeShips!!.values.last(),fleet.activeShips.values.last())
            assertEquals(10000,fleet.supplies)
        }
    }

    @Test fun supplyBetweenUnitsOfTheSameFullTransportDoesNotChangeItsTotal() {
        val s=state()
        val transport=s.stocks.outfits.getValue(1).copy(kind=OutfitKind.TRANSPORT)
        val cargo=TransportPackage(1,transport.country,1000,1001,OutfitSupplies.capacity(transport)-transport.supplies,
            carrier=1,carrierBoats=TransportActions.boats(transport))
        s.stocks=s.stocks.copy(outfits=s.stocks.outfits+(1 to transport),
            warehouses=s.stocks.warehouses+(10 to s.stocks.warehouses.getValue(10).copy(kind=OutfitKind.TRANSPORT)),
            strategic=s.stocks.strategic.copy(transports=listOf(cargo),lastTransportId=1))
        val nav=Navigation(galaxy,s.nav,NavigationPolicy());val p=production(s)
        assertNotNull(accept(s,nav,p,request(TacticalSupportAction.SUPPLY,2)).player)
        val out=mutableListOf<TacticalSupportResult>();settle(s,nav,p,now+120,out)
        assertEquals(10000,s.stocks.outfits.getValue(1).supplies)
        assertEquals(mapOf(1 to 0,2 to 10000),OutfitSupplies.distribution(s.stocks.outfits.getValue(1)))
        assertEquals(listOf(cargo),s.stocks.strategic.transports)
        assertEquals(250,s.stocks.outfits.getValue(1).activeShips!!.values.last().boats)
        assertEquals(30,s.stocks.outfits.getValue(1).activeShips!!.values.last().damaged)
    }

    @Test fun explicitStopCancelsPendingSupportWithoutSpendingAndForeignStopIsRejected() {
        val s=state();val nav=Navigation(galaxy,s.nav,NavigationPolicy());val p=production(s)
        val command=request(TacticalSupportAction.SUPPLY,2)
        accept(s,nav,p,command)
        val stop=command.copy(tacticalSupport=null,tacticalStop=TacticalStop(listOf(1)))
        assertEquals(NavigationRejection.CARD,TacticalSupportOperations.stop(stop.copy(tacticalStop=TacticalStop(listOf(99))),
            session,galaxy,nav,p,p.snapshot(1)!!,s.commit).rejection)
        assertEquals(NavigationRejection.RANGE,TacticalSupportOperations.stop(stop,session,galaxy,nav,p,p.snapshot(1)!!,s.commit).rejection)
        assertNotNull(TacticalSupportOperations.stop(stop,session.copy(gameMillis=(now+8)*1000),galaxy,nav,p,p.snapshot(1)!!,s.commit).player)
        val out=mutableListOf<TacticalSupportResult>();settle(s,nav,p,now+240,out)
        assertTrue(out.isEmpty());assertEquals(10000,s.stocks.outfits.getValue(1).supplies)
        assertNull(s.stocks.outfits.getValue(1).activeShips!!.values.first().support)
    }

    @Test fun stopChecksTheCurrentCampEvenWhenTheOutfitStillNamesTheCommander() {
        for(followsRevolt in listOf(false,true)) {
            val s=state()
            val command=request(TacticalSupportAction.SUPPLY,2)
            assertNotNull(accept(s,Navigation(galaxy,s.nav,NavigationPolicy()),production(s),command).player)
            val plot=Plot(10000,Power.EMPIRE.country,0,revolt=5)
            val coup=CoupState(mapOf(10000 to plot),loyalty=if(followsRevolt)mapOf(1 to 100) else emptyMap())
            s.stocks=s.stocks.copy(social=s.stocks.social.copy(coup=coup))
            val nav=Navigation(galaxy,s.nav,NavigationPolicy())
            val p=production(s)
            val stocks=s.stocks
            val players=s.players
            val stop=command.copy(tacticalSupport=null,tacticalStop=TacticalStop(listOf(1)))
            val result=TacticalSupportOperations.stop(stop,session.copy(gameMillis=(now+8)*1000),
                galaxy,nav,p,p.snapshot(1)!!,s.commit)
            if(followsRevolt) {
                assertNotNull(result.player)
                assertNull(s.stocks.outfits.getValue(1).activeShips!!.values.first().support)
            } else {
                assertEquals(NavigationRejection.CARD,result.rejection)
                assertEquals(stocks,s.stocks)
                assertEquals(players,s.players)
            }
        }
    }

    @Test fun supplyAcrossFriendlyFleetsConservesCargoAndRestoresNpcReturn() {
        val s=state();val source=s.stocks.outfits.getValue(1)
        val receiver=source.activeShips!!.values.last()
        val remaining=ActiveShipUnits(source.activeShips.values.filter {it.id!=receiver.id})
        s.stocks=s.stocks.copy(outfits=s.stocks.outfits+(1 to source.copy(activeShips=remaining,
            units=UnitInventory(remaining.quantities())))+(3 to OutfitStock(3,2,OutfitKind.FLEET,1000,30,
            units=UnitInventory(mapOf(receiver.stack to 1)),activeShips=ActiveShipUnits(listOf(receiver)),position=OutfitPosition(2488))),
            warehouses=s.stocks.warehouses+(30 to OutfitWarehouse(30,2,OutfitKind.FLEET,1000,3)))
        val nav=Navigation(galaxy,s.nav,NavigationPolicy());val p=production(s)
        val enemy=s.stocks.outfits.getValue(2)
        assertNotNull(accept(s,nav,p,request(TacticalSupportAction.SUPPLY,2)).player)
        val moved=s.stocks.outfits.getValue(3).let { outfit ->
            outfit.copy(position=OutfitPosition(2487),
                activeShips=ActiveShipUnits(listOf(receiver.copy(tactical=null))))
        }
        val departed=State(s.players,s.stocks.copy(outfits=s.stocks.outfits+(3 to moved)))
        val departedNav=Navigation(galaxy,departed.nav,NavigationPolicy())
        val cancelled=mutableListOf<TacticalSupportResult>()
        settle(departed,departedNav,production(departed),now+120,cancelled)
        assertTrue(cancelled.single().cancelled)
        assertNull(departed.stocks.outfits.getValue(1).activeShips!!.values.single().support)
        assertEquals(10000,departed.stocks.outfits.getValue(1).supplies)
        assertEquals(moved,departed.stocks.outfits.getValue(3))

        val out=mutableListOf<TacticalSupportResult>();settle(s,nav,p,now+120,out)
        assertEquals(0,s.stocks.outfits.getValue(1).supplies)
        assertEquals(10000,s.stocks.outfits.getValue(3).supplies)
        assertEquals(10000,OutfitSupplies.distribution(s.stocks.outfits.getValue(3)).getValue(2))
        assertEquals(enemy,s.stocks.outfits.getValue(2))
        assertEquals(10000,s.stocks.outfits.values.sumOf {it.supplies})
        assertEquals(10000,out.single().targetSupplies)

        val peaceful=s.stocks.copy(outfits=s.stocks.outfits-2,warehouses=s.stocks.warehouses-20)
        val supplied=peaceful.outfits.getValue(3)
        val dry=peaceful.copy(outfits=peaceful.outfits+(3 to OutfitSupplies.withBalances(supplied,mapOf(2 to 0))))
        val movements=mutableListOf<NpcStrategicMovement>()
        fun advance(at:Long,stocks:PlanetStocks)=NpcStrategy.advance(
            session.copy(gameMillis=at*1000),galaxy,mutableMapOf(),stocks,movements)
        val dryFleet=advance(now+120,dry).outfits.getValue(3)
        assertNull(dryFleet.strategy?.destination)
        assertEquals(OutfitPosition(2488),dryFleet.position)
        assertTrue(movements.isEmpty())

        val reserved=advance(now+120,peaceful)
        assertEquals(2487,reserved.outfits.getValue(3).strategy?.destination)
        val returned=advance(now+3720,reserved)
        assertEquals(OutfitPosition(2487,1000),returned.outfits.getValue(3).position)
        assertEquals(10000-receiver.boats,returned.outfits.getValue(3).supplies)
        assertEquals(peaceful.bases,returned.bases)
        assertEquals(3,movements.single().outfit)
    }

    @Test fun tacticalSupplyRespectsCargoSpaceAtAdmissionAndAfterReload() {
        val s=state()
        val source=s.stocks.outfits.getValue(1)
        val ships=assertNotNull(source.activeShips)
        val giver=ActiveShipUnits(listOf(ships.values.first()))
        val receiver=ships.values.last().copy(stack=ships.values.first().stack)
        val receiverShips=ActiveShipUnits(listOf(receiver))
        val transport=OutfitStock(3,2,OutfitKind.TRANSPORT,1000,30,
            units=UnitInventory(receiverShips.quantities()),activeShips=receiverShips,position=OutfitPosition(2488))
        val capacity=OutfitSupplies.capacity(transport)
        val cargo=TransportPackage(1,transport.country,1000,1001,capacity-100,carrier=3,carrierBoats=receiver.boats)
        val initial=s.stocks.copy(outfits=s.stocks.outfits+(1 to source.copy(activeShips=giver,
            units=UnitInventory(giver.quantities())))+(3 to transport),
            warehouses=s.stocks.warehouses+(30 to OutfitWarehouse(30,2,OutfitKind.TRANSPORT,1000,3)),
            strategic=s.stocks.strategic.copy(transports=listOf(cargo),lastTransportId=1))
        fun full(stocks:PlanetStocks)=stocks.copy(strategic=stocks.strategic.copy(transports=listOf(cargo.copy(supplies=capacity))))
        val command=request(TacticalSupportAction.SUPPLY,receiver.id)

        s.stocks=full(initial)
        val fullProduction=production(s)
        val fullBefore=s.stocks
        assertEquals(NavigationRejection.TARGET,accept(s,Navigation(galaxy,s.nav,NavigationPolicy()),fullProduction,command).rejection)
        assertEquals(fullBefore,s.stocks)

        s.stocks=initial
        assertNotNull(accept(s,Navigation(galaxy,s.nav,NavigationPolicy()),production(s),command).player)
        val pending=s.stocks
        val filled=State(s.players,full(pending))
        val cancelled=mutableListOf<TacticalSupportResult>()
        settle(filled,Navigation(galaxy,filled.nav,NavigationPolicy()),production(filled),now+120,cancelled)
        assertTrue(cancelled.single().cancelled)
        assertEquals(10000,filled.stocks.outfits.getValue(1).supplies)
        assertEquals(transport,filled.stocks.outfits.getValue(3))
        assertEquals(full(pending).strategic.transports,filled.stocks.strategic.transports)

        val completed=mutableListOf<TacticalSupportResult>()
        settle(s,Navigation(galaxy,s.nav,NavigationPolicy()),production(s),now+120,completed)
        assertFalse(completed.single().cancelled)
        assertEquals(100,completed.single().targetSupplies)
        assertEquals(9900,s.stocks.outfits.getValue(1).supplies)
        assertEquals(100,s.stocks.outfits.getValue(3).supplies)
        assertEquals(listOf(cargo),s.stocks.strategic.transports)
    }

    @Test fun aSavedRepairCannotSpendSuppliesOnAGuardShip() {
        val s=state(repair=true)
        val source=s.stocks.outfits.getValue(1)
        val units=source.activeShips!!.values
        val repair=units.first()
        val target=units.last().copy(stack=UnitStack(checkNotNull(GuardShips.option(0)).baseKind))
        val fleetShips=ActiveShipUnits(listOf(repair))
        val guardShips=ActiveShipUnits(listOf(target))
        val fleet=source.copy(units=UnitInventory(fleetShips.quantities()),activeShips=fleetShips)
        val guard=OutfitStock(3,2,OutfitKind.PATROL,1000,30,units=UnitInventory(guardShips.quantities()),
            activeShips=guardShips,position=OutfitPosition(2488),guard=mapOf(target.id to 0))
        s.stocks=s.stocks.copy(outfits=s.stocks.outfits+mapOf(1 to fleet,3 to guard),
            warehouses=s.stocks.warehouses+(30 to OutfitWarehouse(30,2,OutfitKind.PATROL,1000)))
        assertEquals(NavigationRejection.TARGET,accept(s,Navigation(galaxy,s.nav,NavigationPolicy()),production(s),
            request(TacticalSupportAction.REPAIR,target.id)).rejection)
        val order=TacticalSupportOrder(TacticalSupportAction.REPAIR,10000,target.id,2488,now,now+120)
        s.stocks=s.stocks.copy(outfits=s.stocks.outfits+(1 to fleet.copy(
            activeShips=ActiveShipUnits(listOf(repair.copy(support=order))))))
        val out=mutableListOf<TacticalSupportResult>()
        settle(s,Navigation(galaxy,s.nav,NavigationPolicy()),production(s),now+120,out)
        assertTrue(out.single().cancelled)
        assertEquals(guard,s.stocks.outfits.getValue(3))
        assertEquals(fleet,s.stocks.outfits.getValue(1))
    }

    @Test fun partialRepairKeepsLostBoatsLostAndRejectsLessThanOneShipsCost() {
        val s=state(true)
        s.stocks=s.stocks.copy(outfits=s.stocks.outfits.mapValues {(id,o)->if(id==1)
            OutfitSupplies.withBalances(o,mapOf(1 to 280,2 to 0)) else o})
        val nav=Navigation(galaxy,s.nav,NavigationPolicy());val p=production(s)
        assertNotNull(accept(s,nav,p,request(TacticalSupportAction.REPAIR,2)).player)
        val out=mutableListOf<TacticalSupportResult>();settle(s,nav,p,now+120,out)
        val unit=s.stocks.outfits.getValue(1).activeShips!!.values.last()
        assertEquals(250,unit.boats);assertEquals(28,unit.damaged)
        assertEquals(0,s.stocks.outfits.getValue(1).supplies)
        assertEquals(78,out.single().damaged)
        assertEquals(NavigationRejection.SUPPLY,accept(s,nav,p,request(TacticalSupportAction.REPAIR,2),now+320).rejection)
    }

    @Test fun repairCostsManualSuppliesAndNeverRecreatesDestroyedBoats() {
        for(target in listOf(2,1010000)) {
            val s=state(true);val nav=Navigation(galaxy,s.nav,NavigationPolicy());val p=production(s)
            assertNotNull(accept(s,nav,p,request(TacticalSupportAction.REPAIR,target)).player)
            val out=mutableListOf<TacticalSupportResult>();settle(s,nav,p,now+120,out)
            val cost=UnitSpecifications.ships.single {it.kind==if(target==2)32 else 0}.number("修理消費物資(１隻):修理消費物資(１隻)")
            assertEquals(10000-cost*(if(target==2)30 else 1),s.stocks.outfits.getValue(1).supplies)
            assertEquals(if(target==2)50 else 0,out.single().damaged)
            if(target==2) {
                val unit=s.stocks.outfits.getValue(1).activeShips!!.values.last()
                assertEquals(250,unit.boats);assertEquals(0,unit.damaged)
            } else {assertEquals(100,s.players.getValue("pilot").hull!!.hp);assertEquals(400,s.players.getValue("pilot").supplies)}
        }
    }

    @Test fun failedSavePublishesNoCargoOrResultAndRetryExecutesOnce() {
        val s=state();val nav=Navigation(galaxy,s.nav,NavigationPolicy());val p=production(s)
        val before=s.stocks;s.fail=true
        assertFailsWith<java.io.IOException> {accept(s,nav,p,request(TacticalSupportAction.SUPPLY,1010000))}
        assertEquals(before,p.snapshot(1));s.fail=false
        accept(s,nav,p,request(TacticalSupportAction.SUPPLY,1010000))
        val accepted=s.stocks;val players=s.players;val out=mutableListOf<TacticalSupportResult>();s.fail=true
        assertFailsWith<java.io.IOException> {settle(s,nav,p,now+120,out)}
        assertEquals(accepted,p.snapshot(1));assertEquals(players,nav.snapshot(1));assertTrue(out.isEmpty())
        s.fail=false;settle(s,nav,p,now+120,out);settle(s,nav,p,now+120,out)
        assertEquals(1,out.size);assertEquals(400,s.stocks.outfits.getValue(1).supplies)
    }

    @Test fun invalidAuthorityHostilityHullAndRangeCannotTransferAndMovementCancelsPending() {
        for(change in listOf<(State)->Unit>(
            {s->s.stocks=s.stocks.copy(outfits=s.stocks.outfits.mapValues {(id,o)->if(id==1)o.copy(commanderId=10002) else o})},
            {s->s.players=s.players.mapValues {(_,v)->v.copy(motion=ai(100f).motion)}})) {
            val s=state();change(s);val nav=Navigation(galaxy,s.nav,NavigationPolicy());val p=production(s)
            assertEquals(NavigationRejection.TARGET,accept(s,nav,p,request(TacticalSupportAction.SUPPLY,1010000)).rejection)
        }
        val s=state();val nav=Navigation(galaxy,s.nav,NavigationPolicy());val p=production(s)
        assertEquals(NavigationRejection.TARGET,accept(s,nav,p,request(TacticalSupportAction.REPAIR,2)).rejection)
        assertEquals(NavigationRejection.TARGET,accept(s,nav,p,request(TacticalSupportAction.SUPPLY,99)).rejection)
        val far=state().also {it.players=it.players.mapValues {(_,v)->v.copy(motion=ai(100f).motion)}}
        val farNav=Navigation(galaxy,far.nav,NavigationPolicy());val farStock=production(far)
        assertEquals(NavigationRejection.TARGET,accept(far,farNav,farStock,request(TacticalSupportAction.SUPPLY,2)).rejection)
        assertEquals(NavigationRejection.SESSION,accept(s,nav,p,request(TacticalSupportAction.SUPPLY,2).copy(connection="stale")).rejection)
        assertNotNull(accept(s,nav,p,request(TacticalSupportAction.SUPPLY,2)).player)
        val current=p.snapshot(1)!!
        p.replace(current,current.copy(outfits=current.outfits.mapValues {(id,o)->if(id==1)o.copy(commanderId=10002) else o}))
        val out=mutableListOf<TacticalSupportResult>();settle(s,nav,p,now+120,out)
        assertTrue(out.single().cancelled);assertEquals(10000,out.single().character)
        assertNull(s.stocks.outfits.getValue(1).activeShips!!.values.first().support)
        assertEquals(10000,s.stocks.outfits.getValue(1).supplies)
    }

    @Test fun nativeSupportRadiusExcludesBoundaryAndCancelsWhenTargetLeaves() {
        for(y in listOf(1f,1.01f)) {
            val s=state().also {it.players=it.players.mapValues {(_,v)->v.copy(motion=ai(y).motion)}}
            val nav=Navigation(galaxy,s.nav,NavigationPolicy());val p=production(s)
            assertEquals(NavigationRejection.TARGET,accept(s,nav,p,request(TacticalSupportAction.SUPPLY,1010000)).rejection)
        }
        val s=state().also {it.players=it.players.mapValues {(_,v)->v.copy(motion=ai(0.999f).motion)}}
        val nav=Navigation(galaxy,s.nav,NavigationPolicy());val p=production(s)
        assertNotNull(accept(s,nav,p,request(TacticalSupportAction.SUPPLY,1010000)).player)
        val current=nav.snapshot(1).mapValues {(_,v)->v.copy(motion=ai(1f).motion)}
        nav.saveReplacement(nav.snapshot(1),current,1)
        val out=mutableListOf<TacticalSupportResult>();settle(s,nav,p,now+120,out)
        assertTrue(out.single().cancelled)
        assertEquals(10000,s.stocks.outfits.getValue(1).supplies)
        assertEquals(400,s.players.getValue("pilot").supplies)
    }
    @Test fun acceptedSupportCompletesOutsideCommandRangeButNewCommandsNeedRegrowth() {
        val s=state();val nav=Navigation(galaxy,s.nav,NavigationPolicy());val p=production(s)
        val request=request(TacticalSupportAction.SUPPLY,2)
        assertNotNull(accept(s,nav,p,request).player)
        assertEquals(0f,s.players.getValue("pilot").commandRange!!.radius(now))
        val previous=nav.snapshot(1)
        nav.saveReplacement(previous,previous.mapValues {(_,v)->v.copy(motion=ai(100f).motion)},1)
        val out=mutableListOf<TacticalSupportResult>();settle(s,nav,p,now+120,out)
        assertFalse(out.single().cancelled)
        assertEquals(mapOf(1 to 0,2 to 10000),OutfitSupplies.distribution(s.stocks.outfits.getValue(1)))
    }
    @Test fun combatGeneratedDamageCanBeRepairedWithoutRestoringDestroyedBoatsOrLostCargo() {
        val s=state(repair=true)
        val own=s.stocks.outfits.getValue(1)
        s.stocks=s.stocks.copy(outfits=s.stocks.outfits+(1 to own.copy(supplies=13000,activeShips=ActiveShipUnits(
            own.activeShips!!.values.map {if(it.id==2)it.copy(damaged=0,supplies=3000) else it}))))
        val victim=checkNotNull(TacticalCombat.target(2,2488,Camp(Power.ALLIANCE,false),s.stocks,galaxy,s.players))
        val hit=TacticalCombat.strike(session,galaxy,s.players.toMutableMap(),s.stocks,99,2488,1,now,2,TacticalWeapon.BEAM,
            TacticalWeaponMount(0,63,68,0),100,TacticalPose(TacticalPoint(0f,2f),0f),victim)
        s.stocks=hit.first
        val damaged=s.stocks.outfits.getValue(1).activeShips!!.values.last()
        assertTrue(damaged.damaged>0);assertEquals(248,damaged.boats);assertEquals(2976,damaged.supplies)
        val nav=Navigation(galaxy,s.nav,NavigationPolicy());val p=production(s)
        assertNotNull(accept(s,nav,p,request(TacticalSupportAction.REPAIR,2)).player)
        val out=mutableListOf<TacticalSupportResult>();settle(s,nav,p,now+120,out)
        val repaired=s.stocks.outfits.getValue(1).activeShips!!.values.last()
        assertEquals(0,repaired.damaged);assertEquals(damaged.boats,repaired.boats);assertEquals(damaged.supplies,repaired.supplies)
        assertEquals(52,out.single().damaged)
        assertEquals(9860,s.stocks.outfits.getValue(1).activeShips!!.values.first().supplies)
    }
}
