package org.logh7.engine

import org.junit.jupiter.api.Test
import kotlin.test.*

/** U-31 궤도 대지 공격: 전술 중·사정·물자 조건과 수비대 피해·치안 하락. 작성: Peppone Choi. */
class OrbitalStrikeActionsTest {
    private val rules=SessionRules.load()
    private val base=GalaxyBase(1000,2487,80,0,"Battle",0,20f,86400,0,0f,2f)
    private val galaxy=Galaxy(listOf(GalaxySystem(3,2487,4,"Home",3)),listOf(base),Power.entries.associateWith {2487})
    private val session=SessionSimulation(rules).also {it.join("a",Power.EMPIRE,false,"a")}.exportState()
    private val now=session.gameMillis/1000
    private fun stocks(strength:Int=1000):PlanetStocks {
        val defenders=ActiveGroundUnits(listOf(ActiveGroundUnit(1,UnitStack(4),base=1000,strength=strength),ActiveGroundUnit(2,UnitStack(4),base=1000)))
        return PlanetStocks(1,0,mapOf(1000 to PlanetStock(1000,3,0,100,200,300,PlanetEconomy(1000,500,50,40))),
            mapOf(1 to OutfitStock(1,3,OutfitKind.GROUND,1000,101,units=UnitInventory(troops=defenders.quantities()),activeGround=defenders)),
            mapOf(101 to OutfitWarehouse(101,3,OutfitKind.GROUND,1000)),deploymentInitialized=true,nextShipId=3)
    }
    private fun player(distance:Float,cpPaused:Boolean=true):Navigator {
        val centre=TacticalBasePosition.at(base,now,stocks())
        val at=TacticalPoint(centre.x+base.diameter+distance,centre.y)
        return Navigator(1,10000,Power.EMPIRE,2487,1000,1000,1000,mode=5,cpPaused=cpPaused,
            motion=TacticalMotion(2487,now,TacticalPose(at,0f),0f,0f,listOf(at)))
    }
    private fun act(p:Navigator,s:PlanetStocks=stocks(),phase:Int=0,base:Int=0,attackers:Int=0,supplies:Int=0,
        state:SessionState=session,world:Galaxy=galaxy)=
        SocialActions.evaluate(world,SocialRequest(StrategyActionRequest("a","a",10000,Power.EMPIRE,1,
            OrbitalStrikeActions.STRIKE,0,1,base=base,argument=attackers,value=supplies),phase=phase),state,p,s,listOf(p))

    @Test fun quotedStrikeLeavesStateAloneAndRejectsChangedTerms() {
        val s=stocks();val p=player(10f);val cost=OrbitalStrikeActions.SUPPLIES
        val quote=act(p,s,phase=OrbitalStrikeActions.QUOTE_PHASE)
        assertNull(quote.rejection);assertFalse(quote.changed)
        assertEquals(1000,quote.found);assertEquals(1,quote.outcome)
        assertSame(s,quote.stocks);assertSame(p,quote.player)
        val stale=listOf(act(p,s,base=1001,attackers=1,supplies=cost),
            act(p,s,base=1000,attackers=2,supplies=cost),act(p,s,base=1000,attackers=1,supplies=cost+1))
        for(result in stale) {
            assertEquals(SocialRejection.QUOTE_CHANGED,result.rejection)
            assertSame(s,result.stocks);assertSame(p,result.player)
        }
        val actual=act(p,s,base=quote.found,attackers=quote.outcome,supplies=cost)
        assertTrue(actual.changed)
        assertEquals(p.supplies-cost,actual.player?.supplies)
    }

    @Test fun deceasedOrEliminatedCommanderCannotQuoteOrExecuteAStrikeFromSavedTactics() {
        val p=player(10f)
        val live=stocks()
        val quote=act(p,live,phase=OrbitalStrikeActions.QUOTE_PHASE)
        assertNull(quote.rejection)
        val dead=live.copy(strategic=live.strategic.copy(people=mapOf(p.characterId to StrategicPerson(deceasedAt=1))))
        val defeated=session.copy(eliminated=mapOf(Power.EMPIRE.country to
            CountryDefeat(EndReason.CAPITAL_CAPTURED,now,Power.ALLIANCE.country)))
        for((s,state,reason) in listOf(Triple(dead,session,SocialRejection.IDENTITY),Triple(live,defeated,SocialRejection.SESSION))) {
            val newQuote=act(p,s,phase=OrbitalStrikeActions.QUOTE_PHASE,state=state)
            val execution=act(p,s,base=quote.found,attackers=quote.outcome,supplies=OrbitalStrikeActions.SUPPLIES,state=state)
            for(result in listOf(newQuote,execution)) {
                assertEquals(reason,result.rejection)
                assertFalse(result.changed)
                assertSame(s,result.stocks)
                assertSame(p,result.player)
            }
        }
    }

    @Test fun additionalCountryBombardmentUsesActualDefendersAndOnlyItsOwnEscorts() {
        val p=player(10f).copy(country=CountryId(42))
        val initial=stocks()
        val at=assertNotNull(p.motion)
        val fleets=listOf(42,43).mapIndexed {index,country->
            val ships=ActiveShipUnits(listOf(ActiveShipUnit(3+index,UnitStack(32),
                tactical=NpcTacticalState(at,now,now))))
            index+2 to OutfitStock(index+2,CountryId(country),OutfitKind.FLEET,1000,102+index,10000,
                UnitInventory(ships.quantities()),activeShips=ships,position=OutfitPosition(2487),shipStyle=ShipStyleId("empire"))
        }.toMap()
        val s=initial.copy(bases=initial.bases.mapValues {(_,b)->b.copy(owner=Allegiance.Country(CountryId(43)))},
            outfits=initial.outfits.mapValues {(_,o)->o.copy(country=CountryId(43))}+fleets,
            warehouses=initial.warehouses.mapValues {(_,w)->w.copy(country=CountryId(43))}+
                fleets.values.associate {o->o.warehouseId to OutfitWarehouse(o.warehouseId,o.country,OutfitKind.FLEET,1000,o.id,shipStyle=o.shipStyle)},nextShipId=5)
        val countrySession=session.copy(participants=session.participants.mapValues {(_,m)->m.copy(country=CountryId(42))})
        val request=SocialRequest(StrategyActionRequest("a","a",10000,Power.EMPIRE,1,OrbitalStrikeActions.STRIKE,0,1)
            .copy(country=CountryId(42)))
        val result=SocialActions.evaluate(galaxy,request,countrySession,p,s,listOf(p))
        assertNull(result.rejection);assertEquals(2,result.outcome)
        assertTrue(assertNotNull(result.stocks).outfits.getValue(1).activeGround!!.values.all {it.strength==700})
        val own=s.copy(bases=s.bases.mapValues {(_,b)->b.copy(owner=Allegiance.Country(CountryId(42)))})
        assertEquals(SocialRejection.TARGET,SocialActions.evaluate(galaxy,request,countrySession,p,own,listOf(p)).rejection)
    }

    @Test fun anchoringOrStationingTheFlagshipInvalidatesAnOrbitalStrikeQuote() {
        val s=stocks()
        val p=player(10f)
        val quote=act(p,s,phase=OrbitalStrikeActions.QUOTE_PHASE)
        assertNull(quote.rejection)
        for(mode in listOf(TacticalShipMode.ANCHORED,TacticalShipMode.STATIONED)) {
            val docked=p.copy(posture=TacticalPosture(p.grid,mode,base.id))
            val requested=act(docked,s,phase=OrbitalStrikeActions.QUOTE_PHASE)
            val confirmed=act(docked,s,base=quote.found,attackers=quote.outcome,supplies=OrbitalStrikeActions.SUPPLIES)
            for(result in listOf(requested,confirmed)) {
                assertEquals(SocialRejection.LOCATION,result.rejection)
                assertSame(s,result.stocks)
                assertSame(docked,result.player)
            }
        }
    }

    @Test fun escortsWithoutRoutesUseTheirMobileFortressBerthForQuotesAndDamage() {
        val fortress=base.copy(kind=1,mobile=true)
        val berth=fortress.copy(id=1001,name="Berth")
        val world=Galaxy(galaxy.systems,listOf(fortress,berth),galaxy.starts)
        fun at(point:TacticalPoint)=TacticalMotion(base.grid,now,TacticalPose(point,0f),0f,0f,listOf(point))
        for(mode in listOf(TacticalShipMode.ANCHORED,TacticalShipMode.STATIONED))for(berthInRange in listOf(true,false)) {
            val initial=stocks()
            val escort=ActiveShipUnit(3,UnitStack(32),posture=TacticalPosture(base.grid,mode,berth.id))
            val fleet=OutfitStock(2,2,OutfitKind.FLEET,berth.id,102,commanderId=10000,
                units=UnitInventory(mapOf(escort.stack to 1)),activeShips=ActiveShipUnits(listOf(escort)),position=OutfitPosition(base.grid))
            val deployed=initial.copy(bases=initial.bases+(berth.id to PlanetStock(berth.id,2,0,100,200,300)),
                outfits=initial.outfits+(fleet.id to fleet),warehouses=initial.warehouses+(102 to
                    OutfitWarehouse(102,2,OutfitKind.FLEET,berth.id,fleet.id)),nextShipId=4)
            val p=player(10f)
            val fallback=TacticalDeployment.initial(escort.id,base.grid,listOf(p),deployed,world).position
            val target=if(berthInRange)TacticalPoint(0f,40f) else fallback
            val docked=TacticalPoint(target.x+if(berthInRange)4f else 60f,target.y)
            val pilot=p.copy(motion=at(TacticalPoint(target.x+10f,target.y)))
            val s=deployed.copy(tacticalCommands=TacticalCommandState(fortresses=mapOf(
                fortress.id to TacticalFortressMotion(base.grid,at(target)), berth.id to TacticalFortressMotion(base.grid,at(docked)))))

            val quote=act(pilot,s,phase=OrbitalStrikeActions.QUOTE_PHASE,world=world)
            val attackers=if(berthInRange)2 else 1
            assertNull(quote.rejection);assertEquals(attackers,quote.outcome)
            assertSame(s,quote.stocks)
            val hit=act(pilot,s,base=quote.found,attackers=quote.outcome,supplies=OrbitalStrikeActions.SUPPLIES,world=world)
            assertNull(hit.rejection);assertEquals(attackers,hit.outcome)
            assertEquals(pilot.supplies-OrbitalStrikeActions.SUPPLIES,hit.player?.supplies)
            assertTrue(assertNotNull(hit.stocks).outfits.getValue(1).activeGround!!.values.all {
                it.strength==1000-attackers*OrbitalStrikeActions.DAMAGE
            })
        }
    }

    @Test fun aFlagshipInRangeBombardsTheEnemyGarrisonAndOrder() {
        val initial=stocks(strength=100).copy(tacticalCommands=TacticalCommandState(
            morale=mapOf(1 to 70,2 to 80),groundTargets=mapOf(1 to 2,2 to 1,3 to 2)))
        val r=act(player(10f),initial)
        assertNull(r.rejection,"${r.rejection}");assertEquals(1,r.outcome);assertEquals(1000,r.found);assertEquals(1,r.report)
        val s=assertNotNull(r.stocks)
        val left=s.outfits.getValue(1).activeGround!!.values.single()
        assertEquals(2,left.id);assertEquals(1000-OrbitalStrikeActions.DAMAGE,left.strength)
        assertEquals(1,s.outfits.getValue(1).units.troops[UnitStack(4)])
        assertEquals(mapOf(2 to 80),s.tacticalCommands.morale)
        assertEquals(mapOf(3 to 2),s.tacticalCommands.groundTargets)
        assertEquals(38,s.bases.getValue(1000).economy?.peace)
        assertEquals(10_000-OrbitalStrikeActions.SUPPLIES,r.player?.supplies)
    }
    @Test fun outOfRangeOutsideTacticsOrWithoutSuppliesIsRefused() {
        assertEquals(SocialRejection.TARGET,act(player(OrbitalStrikeActions.RANGE+5f)).rejection)
        assertEquals(SocialRejection.LOCATION,act(Navigator(1,10000,Power.EMPIRE,2487,1000,1000,1000,mode=5)).rejection)
        assertEquals(SocialRejection.MAXIMUM,act(player(10f).copy(supplies=50)).rejection)
        val own=stocks().let {it.copy(bases=it.bases+(1000 to it.bases.getValue(1000).copy(owner=Allegiance.fromLegacy(2))))}
        assertEquals(SocialRejection.TARGET,act(player(10f),own).rejection,"own planets are not targets")
    }
    @Test fun shipUnitsTheCharacterCommandsNearThePlanetJoinTheAttack() {
        val centre=TacticalBasePosition.at(base,now,stocks())
        fun ship(id:Int,dx:Float):ActiveShipUnit {
            val at=TacticalPoint(centre.x+base.diameter+dx,centre.y)
            return ActiveShipUnit(id,UnitStack(0),tactical=NpcTacticalState(TacticalMotion(2487,now,TacticalPose(at,0f),0f,0f,listOf(at)),now,now))
        }
        val disabled=ship(13,5f).let {it.copy(damaged=it.boats)}
        val ships=ActiveShipUnits(listOf(ship(11,5f),ship(12,OrbitalStrikeActions.RANGE+30f),disabled,ship(14,5f)))
        val fleet=OutfitStock(2,2,OutfitKind.FLEET,1000,102,commanderId=10000,units=UnitInventory(ships.quantities()),activeShips=ships,
            position=OutfitPosition(2487))
        val s=stocks().let {it.copy(outfits=it.outfits+(2 to fleet),warehouses=it.warehouses+(102 to OutfitWarehouse(102,2,OutfitKind.FLEET,1000,2)),nextShipId=15,
            tacticalCommands=TacticalCommandState(morale=mapOf(14 to 20)))}
        val p=player(10f)
        val quote=act(p,s,phase=OrbitalStrikeActions.QUOTE_PHASE)
        assertNull(quote.rejection)
        assertEquals(2,quote.outcome,"only the operational, in-range escort joins the flagship")
        val changed=s.copy(tacticalCommands=s.tacticalCommands.copy(morale=mapOf(11 to 20,14 to 20)))
        val stale=act(p,changed,base=quote.found,attackers=quote.outcome,supplies=OrbitalStrikeActions.SUPPLIES)
        assertEquals(SocialRejection.QUOTE_CHANGED,stale.rejection)
        assertSame(p,stale.player)
        assertSame(changed,stale.stocks)
        val r=act(p,s,base=quote.found,attackers=quote.outcome,supplies=OrbitalStrikeActions.SUPPLIES)
        assertNull(r.rejection,"${r.rejection}");assertEquals(2,r.outcome,"the flagship and the one unit in range")
        assertTrue(assertNotNull(r.stocks).outfits.getValue(1).activeGround!!.values.all {it.strength==1000-2*OrbitalStrikeActions.DAMAGE})

        val previousGrid=ship(11,5f).let {u->
            val tactical=checkNotNull(u.tactical)
            u.copy(tactical=tactical.copy(motion=tactical.motion.copy(grid=2486)))
        }
        val arrived=s.copy(outfits=s.outfits+(2 to fleet.copy(activeShips=ActiveShipUnits(
            ships.values.map {if(it.id==11)previousGrid else it}))))
        val arrivalQuote=act(p,arrived,phase=OrbitalStrikeActions.QUOTE_PHASE)
        assertNull(arrivalQuote.rejection)
        assertEquals(1,arrivalQuote.outcome,"the escort's old-grid pose is not its arrival position")
        assertEquals(SocialRejection.QUOTE_CHANGED,
            act(p,arrived,base=quote.found,attackers=quote.outcome,supplies=OrbitalStrikeActions.SUPPLIES).rejection)
        val arrivalStrike=act(p,arrived,base=arrivalQuote.found,attackers=arrivalQuote.outcome,supplies=OrbitalStrikeActions.SUPPLIES)
        assertNull(arrivalStrike.rejection)
        assertTrue(assertNotNull(arrivalStrike.stocks).outfits.getValue(1).activeGround!!.values.all {
            it.strength==1000-OrbitalStrikeActions.DAMAGE
        })
    }
    @Test fun occupationOrALandingAfterTheQuoteSpendsNothingAndKeepsTheGarrison() {
        val s=stocks();val p=player(10f)
        val quote=act(p,s,phase=OrbitalStrikeActions.QUOTE_PHASE)
        assertNull(quote.rejection)
        val occupied=s.copy(bases=s.bases+(1000 to s.bases.getValue(1000).copy(owner=Allegiance.fromLegacy(2))))
        val troops=ActiveGroundUnits(listOf(ActiveGroundUnit(3,UnitStack(0),base=1000)))
        val landed=s.copy(outfits=s.outfits+(2 to OutfitStock(2,2,OutfitKind.GROUND,1000,102,
            units=UnitInventory(troops=troops.quantities()),activeGround=troops)),
            warehouses=s.warehouses+(102 to OutfitWarehouse(102,2,OutfitKind.GROUND,1000)),nextShipId=4)
        for((current,reason) in listOf(occupied to SocialRejection.TARGET,landed to SocialRejection.COOLDOWN)) {
            val result=act(p,current,base=quote.found,attackers=quote.outcome,supplies=OrbitalStrikeActions.SUPPLIES)
            assertEquals(reason,result.rejection);assertFalse(result.changed)
            assertSame(current,result.stocks);assertSame(p,result.player)
        }
    }

    @Test fun aGarrisonSavedOnlyAsQuantitiesGetsIdentitiesAndIsDamaged() {
        val legacy=OutfitStock(3,3,OutfitKind.GROUND,1000,101,units=UnitInventory(troops=mapOf(UnitStack(4) to 2)))
        val s=stocks().let {it.copy(outfits=it.outfits-1+(3 to legacy))}
        val r=act(player(10f),s)
        assertNull(r.rejection,"${r.rejection}")
        val roster=assertNotNull(r.stocks).outfits.getValue(3).activeGround!!.values
        assertEquals(2,roster.size);assertTrue(roster.all {it.base==1000 && it.strength==1000-OrbitalStrikeActions.DAMAGE})
        assertEquals(s.nextShipId+2,r.stocks!!.nextShipId)
    }
    @Test fun aPlanetUnderGroundBattleCannotBeBombarded() {
        // User decision 2026-11-02: orbital fire prepares a landing; it does not support a running ground battle.
        val s=stocks().let {it.copy(groundBattles=mapOf(1000 to now))}
        assertEquals(SocialRejection.COOLDOWN,act(player(10f),s).rejection)
    }
    @Test fun savedTroopsOfAnEliminatedThirdCountryDoNotStartAGroundBattle() {
        val p=player(10f)
        val third=CountryId(42)
        val before=stocks()
        val troops=ActiveGroundUnits(listOf(ActiveGroundUnit(3,UnitStack(0),base=1000)))
        val s=before.copy(outfits=before.outfits+(2 to OutfitStock(2,third,OutfitKind.GROUND,1000,102,
            units=UnitInventory(troops=troops.quantities()),activeGround=troops,shipStyle=ShipStyleId("empire"))),
            warehouses=before.warehouses+(102 to OutfitWarehouse(102,third,OutfitKind.GROUND,1000,shipStyle=ShipStyleId("empire"))),nextShipId=4)
        assertEquals(SocialRejection.COOLDOWN,act(p,s).rejection)
        val defeated=session.copy(eliminated=mapOf(third to CountryDefeat(EndReason.CAPITAL_CAPTURED,now,Power.EMPIRE.country)))
        fun request(phase:Int,base:Int=0,attackers:Int=0,supplies:Int=0)=SocialActions.evaluate(galaxy,
            SocialRequest(StrategyActionRequest("a","a",10000,Power.EMPIRE,1,OrbitalStrikeActions.STRIKE,0,1,
                base=base,argument=attackers,value=supplies),phase=phase),defeated,p,s,listOf(p))
        val quote=request(OrbitalStrikeActions.QUOTE_PHASE)
        assertNull(quote.rejection)
        val result=request(0,quote.found,quote.outcome,OrbitalStrikeActions.SUPPLIES)
        assertNull(result.rejection)
        val after=assertNotNull(result.stocks)
        assertEquals(s.outfits.getValue(2),after.outfits.getValue(2))
        assertEquals(1000-OrbitalStrikeActions.DAMAGE,after.outfits.getValue(1).activeGround!!.values.first().strength)
    }

    @Test fun anEliminatedCountryCannotRemainTheTargetOfAnOrbitalStrike() {
        val p=player(10f)
        val defeatedCountry=Power.ALLIANCE.country
        val defeated=session.copy(eliminated=mapOf(defeatedCountry to
            CountryDefeat(EndReason.CAPITAL_CAPTURED,now,Power.EMPIRE.country)))
        val other=base.copy(id=1001,name="Other",diameter=1f)
        val world=Galaxy(galaxy.systems,listOf(base,other),galaxy.starts)
        val initial=stocks()
        val withAlternative=initial.copy(bases=initial.bases+(other.id to
            initial.bases.getValue(base.id).copy(baseId=other.id,owner=Allegiance.Country(CountryId(42)))))
        val phase=OrbitalStrikeActions.QUOTE_PHASE
        val quoted=act(p,withAlternative,phase=phase,world=world)
        assertNull(quoted.rejection)
        assertEquals(base.id,quoted.found)
        assertEquals(SocialRejection.TARGET,act(p,initial,phase=phase,state=defeated).rejection)
        assertEquals(other.id,act(p,withAlternative,phase=phase,state=defeated,world=world).found)
        val stale=act(p,withAlternative,base=quoted.found,attackers=quoted.outcome,
            supplies=OrbitalStrikeActions.SUPPLIES,state=defeated,world=world)
        assertEquals(SocialRejection.QUOTE_CHANGED,stale.rejection)
        assertSame(p,stale.player)
        assertSame(withAlternative,stale.stocks)
    }

    @Test fun onlyThePlanetHoldersCampDefends() {
        // A rebel-held planet (camp 1): the regular side's troops landed there are not its garrison.
        val s=stocks().let {it.copy(bases=it.bases+(1000 to it.bases.getValue(1000).copy(camp=1)))}
        val r=act(player(10f),s)
        assertNull(r.rejection,"${r.rejection}");assertEquals(0,r.report)
        assertEquals(s.outfits.getValue(1),assertNotNull(r.stocks).outfits.getValue(1))
    }
}
