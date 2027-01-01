package org.logh7.engine

import kotlinx.coroutines.*
import org.junit.jupiter.api.Test
import java.io.IOException
import kotlin.test.*

class WorldTerritoryTest {
    private val rules=SessionRules.load()
    private val galaxy=Galaxy((0..7).map {i->GalaxySystem(3+i,if(i<4)2487+i else 2015+i-4,4,"System$i",if(i<4)2 else 3)},
        (0..7).map {i->GalaxyBase(1000+i,if(i<4)2487+i else 2015+i-4,80,0,
            when(i){0->"オーディン";4->"ハイネセン";else->"Planet$i"},0,20f,86400,0,0f,2f)},
        mapOf(Power.EMPIRE to 2487,Power.ALLIANCE to 2015))
    private fun stocks()=PlanetStocks(1,0,galaxy.bases.associate {base->
        base.id to PlanetStock(base.id,galaxy.conditions.getValue(base.id).power,0,100,100,100)
    },deploymentInitialized=true)
    private fun capture(original:PlanetStocks,id:Int)=original.copy(bases=original.bases+
        (id to original.bases.getValue(id).copy(owner=Allegiance.fromLegacy(2))))

    @Test fun capitalOwnerIsTheDefeatedPowerAndCapitalTakesPrecedenceOverTerritoryReduction() {
        val territory=WorldTerritory(galaxy);assertNull(territory.ending(stocks()))
        assertEquals(mapOf(CountryId(2) to 4,CountryId(3) to 4),territory.controlled(stocks()))
        val action=territory.ending(capture(stocks(),1004))!!
        assertEquals(mapOf(CountryId(3) to CountryId(2)),action.capitals)
        val end=SessionSimulation(rules).updateCountryTerritory(action.systems,action.capitals,action.reductionEligible).filterIsInstance<WorldEvent.Ended>().single()
        assertEquals(EndReason.CAPITAL_CAPTURED,end.end.reason)
        assertEquals(setOf(Power.ALLIANCE),end.end.affected)
    }
    @Test fun reducedRegularSystemsUseCurrentOwnershipWithoutCountingFleetsOrNeutralAndInsurgentBases() {
        val territory=WorldTerritory(galaxy)
        val result=territory.ending(capture(stocks(),1005))!!
        assertTrue(result.capitals.isEmpty());assertEquals(3,result.systems[CountryId(3)])
        for((power,camp) in listOf(0 to 0,3 to 1)) {
            val original=stocks();val changed=original.copy(bases=original.bases+
                (1005 to original.bases.getValue(1005).copy(owner=Allegiance.fromLegacy(power),camp=camp)))
            assertEquals(3,territory.controlled(changed)[CountryId(3)])
        }
    }
    @Test fun mixedSystemIsControlledByNeitherSideUntilEveryBaseBelongsToTheSameRegularCamp() {
        val extra=galaxy.bases.last().copy(id=2000)
        val world=Galaxy(galaxy.systems,galaxy.bases+extra,galaxy.starts)
        val original=stocks().copy(bases=stocks().bases+(2000 to PlanetStock(2000,2,0,100,100,100)))
        val territory=WorldTerritory(world)
        assertEquals(3,territory.controlled(original)[CountryId(3)])
        assertEquals(4,territory.controlled(original)[CountryId(2)])
        val unified=capture(original,1007)
        assertEquals(5,territory.controlled(unified)[CountryId(2)])
    }
    @Test fun smallLocalScenarioDoesNotEndForItsInitialSizeButStillRecognizesCapitalCapture() {
        val small=Galaxy(galaxy.systems.filter {it.grid in galaxy.starts.values},
            galaxy.bases.filter {Capital.of(it)!=null},galaxy.starts)
        val original=stocks().copy(bases=stocks().bases.filterKeys {it in setOf(1000,1004)})
        val territory=WorldTerritory(small)
        assertNull(territory.ending(original))
        assertEquals(mapOf(CountryId(3) to CountryId(2)),territory.ending(capture(original,1004))!!.capitals)
    }
    private class SessionStore(val rules:SessionRules):SessionDurability {
        var value=DurableWorldState(SessionSimulation(rules).exportState())
        var failTerritory=false
        val actions=mutableListOf<SessionAction>()
        override fun load()=value
        override fun commit(action:SessionAction,transition:SessionTransition) {
            if(failTerritory && action is SessionAction.CountryTerritory)throw IOException("end journal unavailable")
            value=transition.state;actions+=action
        }
        override fun close() {}
    }

    @Test fun configuredCapitalAndActualCountryRemainIndependentOfNamesAndNativeAppearance() {
        val third=CountryId(42)
        val bases=listOf(galaxy.bases[0],galaxy.bases[4],galaxy.bases[1],galaxy.bases[5]).map {it.copy(name="Renamed")}
        val small=Galaxy(galaxy.systems.filter {system->bases.any {it.grid==system.grid}},bases,galaxy.starts,
            countryStarts=mapOf(third to bases[2].grid))
        val originals=stocks().bases.filterKeys {id->bases.any {it.id==id}}
        val initial=PlanetStocks(1,0,originals+(bases[2].id to originals.getValue(bases[2].id).copy(owner=Allegiance.Country(third))),
            strategic=StrategicState(capitals=mapOf(CountryId(2) to bases[0].id,CountryId(3) to bases[1].id,third to bases[2].id)))
        val territory=WorldTerritory(small)
        val registration=assertNotNull(territory.ending(initial))
        assertTrue(registration.capitals.isEmpty())
        assertEquals(1,registration.systems[third])
        val session=SessionSimulation(rules)
        session.updateCountryTerritory(registration.systems,registration.capitals,registration.reductionEligible)
        val captured=initial.copy(bases=initial.bases+(bases[2].id to initial.bases.getValue(bases[2].id).copy(owner=Allegiance.Country(CountryId(2)))))
        val action=assertNotNull(territory.ending(captured,session.snapshot().countries,session.snapshot().eliminated.keys))
        assertEquals(mapOf(third to CountryId(2)),action.capitals)
        assertEquals(0,action.systems[third])
        session.updateCountryTerritory(action.systems,action.capitals,action.reductionEligible)
        assertNull(session.snapshot().ended)
        assertNull(territory.ending(captured,session.snapshot().countries,session.snapshot().eliminated.keys))
    }

    @Test fun movedCapitalOverridesTheSeedCapitalAndCoupOrNeutralOwnersDoNotInventACaptor() {
        val bases=listOf(galaxy.bases[0],galaxy.bases[1],galaxy.bases[4])
        val small=Galaxy(galaxy.systems.filter {system->bases.any {it.grid==system.grid}},bases,galaxy.starts)
        val original=PlanetStocks(1,0,stocks().bases.filterKeys {id->bases.any {it.id==id}},
            strategic=StrategicState(capitals=mapOf(CountryId(2) to 1001,CountryId(3) to 1004)))
        val territory=WorldTerritory(small)
        val oldLost=original.copy(bases=original.bases+(1000 to original.bases.getValue(1000).copy(owner=Allegiance.Country(CountryId(3)))))
        assertNull(territory.ending(oldLost))
        for((owner,camp) in listOf(Allegiance.Neutral to 0,Allegiance.Country(CountryId(3)) to 1)) {
            assertNull(territory.ending(oldLost.copy(bases=oldLost.bases+(1001 to oldLost.bases.getValue(1001).copy(owner=owner,camp=camp)))))
        }
        val lost=oldLost.copy(bases=oldLost.bases+(1001 to oldLost.bases.getValue(1001).copy(owner=Allegiance.Country(CountryId(3)))))
        assertEquals(mapOf(CountryId(2) to CountryId(3)),territory.ending(lost)!!.capitals)
    }
    private class StockStore(var value:PlanetStocks):PlanetStockStore {
        override fun load()=value
        override fun save(stocks:PlanetStocks){value=stocks}
    }
    @Test fun committedCapitalIsReconciledBeforeAdmissionAndOnlyOnce()=runBlocking {
        val store=SessionStore(rules);val inventory=StockStore(capture(stocks(),1004))
        val events=mutableListOf<WorldEvent>()
        val engine=WorldEngine(this,rules,ticking=false,durability=store,galaxy=galaxy,stockStore=inventory,onEvent=events::add)
        val joined=CompletableDeferred<Admission>()
        engine.submit(WorldCommand.Join("late",Power.EMPIRE,false,joined,"connection",1))
        assertEquals(Admission.ENDED,joined.await())
        assertEquals(EndReason.CAPITAL_CAPTURED,engine.snapshot().session!!.ended!!.reason)
        engine.submit(WorldCommand.AdvanceTo(1000));engine.drainAndClose()
        assertEquals(1,store.actions.filterIsInstance<SessionAction.CountryTerritory>().size)
        assertEquals(1,events.filterIsInstance<WorldEvent.Ended>().size)
        assertTrue(engine.snapshot().navigators.isEmpty())
    }
    @Test fun failedEndingJournalFencesAdmissionsAndRecoveringTheWorldRetriesTheMissingDecision()=runBlocking {
        val store=SessionStore(rules).also {it.failTerritory=true}
        val inventory=StockStore(capture(stocks(),1004));val events=mutableListOf<WorldEvent>()
        var engine=WorldEngine(this,rules,ticking=false,durability=store,galaxy=galaxy,stockStore=inventory,onEvent=events::add)
        val join=CompletableDeferred<Admission>()
        engine.submit(WorldCommand.Join("late",Power.EMPIRE,false,join,"connection",1))
        assertFailsWith<IOException> {join.await()}
        assertEquals(EngineHealth.STORAGE_FAILED,engine.health());assertNull(store.value.session.ended)
        assertTrue(events.isEmpty());engine.drainAndClose()
        store.failTerritory=false
        engine=WorldEngine(this,rules,ticking=false,durability=store,galaxy=galaxy,stockStore=inventory,onEvent=events::add)
        val retry=CompletableDeferred<Admission>()
        engine.submit(WorldCommand.Join("late",Power.EMPIRE,false,retry,"new",1))
        assertEquals(Admission.ENDED,retry.await());engine.drainAndClose()
        assertEquals(setOf(Power.ALLIANCE),store.value.session.ended!!.affected)
        assertEquals(1,store.actions.filterIsInstance<SessionAction.CountryTerritory>().size)
        assertEquals(1,events.filterIsInstance<WorldEvent.Ended>().size)
    }
    @Test fun liveOccupationEndsOnTheSameActorPassWithoutOverwritingThePublishedResult()=runBlocking {
        val troop=ActiveGroundUnits(listOf(ActiveGroundUnit(1,UnitStack(0),base=1004)))
        val outfit=OutfitStock(1,2,OutfitKind.GROUND,1000,101,units=UnitInventory(troops=troop.quantities()),activeGround=troop)
        val original=stocks().copy(outfits=mapOf(1 to outfit),warehouses=mapOf(101 to OutfitWarehouse(101,2,OutfitKind.PATROL,1000)),nextShipId=2)
        val inventory=StockStore(original);val store=SessionStore(rules);var saved=0
        val commit=WorldStateCommitter {_,next->inventory.value=checkNotNull(next);saved++}
        val engine=WorldEngine(this,rules,ticking=false,durability=store,galaxy=galaxy,stockStore=inventory,
            worldStateCommitter=commit)
        val observed=mutableListOf<Pair<SessionResult?,SessionEnd?>>()
        engine.observeOccupations {observed+=engine.snapshot().result to store.value.session.ended}
        engine.submit(WorldCommand.AdvanceTo(0))
        val joined=CompletableDeferred<Admission>()
        engine.submit(WorldCommand.Join("late",Power.EMPIRE,false,joined,"connection",1))
        assertEquals(Admission.ENDED,joined.await());engine.drainAndClose()
        assertEquals(2,inventory.value.bases.getValue(1004).power)
        assertEquals(EndReason.CAPITAL_CAPTURED,engine.snapshot().session!!.ended!!.reason)
        assertEquals(1,saved)
        // A facility occupant must receive ending, not begin an unfinishable forced-undock UI.
        assertEquals(1,observed.size)
        assertEquals(EndReason.CAPITAL_CAPTURED,assertNotNull(observed.single().first).end.reason)
        assertEquals(observed.single().first!!.end,observed.single().second)
        val report=assertNotNull(engine.snapshot().result)
        assertEquals(engine.snapshot().session!!.ended,report.end)
        assertEquals(SessionGrade.LIMITED,report.powers.getValue(Power.EMPIRE).grade)
        assertEquals(SessionGrade.DEFEAT,report.powers.getValue(Power.ALLIANCE).grade)
        assertTrue(store.actions[0] is SessionAction.Advance)
        assertTrue(store.actions[1] is SessionAction.CountryTerritory)
    }
    @Test fun capitalsLostInTheSameSettlementEndOnceWithoutAnInventedWinner()=runBlocking {
        val initial=stocks()
        val crossed=capture(initial,1004).let {it.copy(bases=it.bases+
            (1000 to it.bases.getValue(1000).copy(owner=Allegiance.fromLegacy(3))))}
        val store=SessionStore(rules);val events=mutableListOf<WorldEvent>()
        val engine=WorldEngine(this,rules,ticking=false,durability=store,galaxy=galaxy,stockStore=StockStore(crossed),onEvent=events::add)
        engine.submit(WorldCommand.AdvanceTo(0));engine.submit(WorldCommand.AdvanceTo(1000));engine.drainAndClose()
        val end=events.filterIsInstance<WorldEvent.Ended>().single().end
        assertEquals(EndReason.CAPITAL_CAPTURED,end.reason)
        assertEquals(setOf(CountryId(2),CountryId(3)),end.affectedCountries)
        assertEquals(emptySet<CountryId>(),end.remainingCountries)
        val result=assertNotNull(engine.snapshot().result)
        assertTrue(result.countries.values.all {it.grade==SessionGrade.UNRESOLVED})
        assertEquals(1,store.actions.filterIsInstance<SessionAction.CountryTerritory>().size)
    }
    @Test fun aCapitalStillBesiegedAtTheDeadlineKeepsTheTimeLimitResult()=runBlocking {
        val short=rules.copy(end=rules.start.copy(day=rules.start.day+1))
        val troop=ActiveGroundUnits(listOf(ActiveGroundUnit(1,UnitStack(0),base=1004)))
        val outfit=OutfitStock(1,2,OutfitKind.GROUND,1000,101,units=UnitInventory(troops=troop.quantities()),activeGround=troop)
        val inventory=StockStore(stocks().copy(outfits=mapOf(1 to outfit),
            warehouses=mapOf(101 to OutfitWarehouse(101,2,OutfitKind.PATROL,1000)),nextShipId=2))
        val events=mutableListOf<WorldEvent>()
        val engine=WorldEngine(this,short,ticking=false,durability=SessionStore(short),galaxy=galaxy,stockStore=inventory,
            worldStateCommitter=WorldStateCommitter {_,next->inventory.value=checkNotNull(next)},onEvent=events::add)
        val finish=86_400_000L/short.speed
        // The ground is clear, so the next ordinary settlement would take the capital; the deadline arrives in the same one.
        engine.submit(WorldCommand.AdvanceTo(finish));engine.submit(WorldCommand.AdvanceTo(finish+1000));engine.drainAndClose()
        assertEquals(EndReason.TIME_LIMIT,events.filterIsInstance<WorldEvent.Ended>().single().end.reason)
        assertEquals(3,inventory.value.bases.getValue(1004).power)
        assertEquals(EndReason.TIME_LIMIT,assertNotNull(engine.snapshot().result).end.reason)
    }
    @Test fun unfinishedBattleClocksDoNotSpinTheEndedWorldBeforeItsRestart()=runBlocking {
        // The five-second exchange comes due on the deadline itself: the session ends first and the exchange never runs.
        val quick=rules.copy(restartDelayRealMillis=1500,end=rules.start.copy(minute=rules.start.minute+2))
        val enemy=ActiveGroundUnits(listOf(ActiveGroundUnit(1,UnitStack(4),base=1001)))
        val own=ActiveGroundUnits(listOf(ActiveGroundUnit(2,UnitStack(0),base=1001)))
        fun ground(id:Int,power:Int,base:Int,troops:ActiveGroundUnits)=OutfitStock(id,power,OutfitKind.GROUND,base,100+id,
            units=UnitInventory(troops=troops.quantities()),activeGround=troops)
        val inventory=StockStore(stocks().copy(outfits=mapOf(1 to ground(1,3,1005,enemy),2 to ground(2,2,1000,own)),
            warehouses=mapOf(101 to OutfitWarehouse(101,3,OutfitKind.PATROL,1005),102 to OutfitWarehouse(102,2,OutfitKind.PATROL,1000)),
            nextShipId=3,groundBattles=mapOf(1001 to quick.endSeconds-5*quick.speed)))
        val store=SessionStore(quick)
        val job=CoroutineScope(SupervisorJob()+Dispatchers.Default)
        val restarted=CompletableDeferred<Unit>()
        val engine=WorldEngine(job,quick,durability=store,galaxy=galaxy,stockStore=inventory,
            worldStateCommitter=WorldStateCommitter {_,next->inventory.value=checkNotNull(next)},
            onEvent={if(it is WorldEvent.Restarted)restarted.complete(Unit)})
        try {withTimeout(30_000) {restarted.await()}} finally {engine.drainAndClose();job.cancel()}
        // Each ended tick is a durable journal commit, so only the regular interval may pass before the restart.
        val finish=(quick.endSeconds-quick.startSeconds)*1000/quick.speed
        val ticks=store.actions.filterIsInstance<SessionAction.Advance>().map {it.elapsed}.filter {it>=finish}
        val waiting=ticks.count {it<ticks.first()+1500}
        assertTrue(waiting<=1500/minOf(quick.strategyTickRealMillis,quick.tacticsTickRealMillis)+2,"$waiting ended ticks")
    }
    @Test fun anEndedWorldRefusesARestartUntilItsAwardsCanBeReplayed()=runBlocking {
        val store=SessionStore(rules)
        val first=WorldEngine(this,rules,ticking=false,durability=store,galaxy=galaxy,stockStore=StockStore(capture(stocks(),1004)))
        first.submit(WorldCommand.AdvanceTo(0));first.drainAndClose()
        assertNotNull(store.value.session.ended)
        val engine=WorldEngine(this,rules,ticking=false,durability=store,galaxy=galaxy,stockStore=StockStore(capture(stocks(),1004)),
            awaitIdentities=true)
        suspend fun restart()=CompletableDeferred<Boolean>().also {engine.submit(WorldCommand.RequestRestart(it))}.await()
        assertFalse(restart())
        engine.submit(WorldCommand.Restart);engine.submit(WorldCommand.AdvanceTo(rules.restartDelayRealMillis))
        assertFalse(restart())
        assertEquals(1,store.value.session.generation)
        engine.provideIdentities {emptyList()}
        assertTrue(restart());engine.drainAndClose()
        assertEquals(2,store.value.session.generation)
    }
    @Test fun inMemorySessionUsesTheSameTerritoryRuleAndRestartDelay()=runBlocking {
        val engine=WorldEngine(this,rules,ticking=false,galaxy=galaxy,stockStore=StockStore(capture(stocks(),1005)))
        val join=CompletableDeferred<Admission>()
        engine.submit(WorldCommand.Join("late",Power.EMPIRE,false,join,"connection",1))
        assertEquals(Admission.ENDED,join.await())
        assertEquals(EndReason.SYSTEMS_REDUCED,engine.snapshot().session!!.ended!!.reason)
        engine.submit(WorldCommand.AdvanceTo(rules.restartDelayRealMillis));engine.drainAndClose()
        assertEquals(2,engine.snapshot().session!!.generation);assertNull(engine.snapshot().session!!.ended);assertNull(engine.snapshot().result)
    }
}
