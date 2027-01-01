package org.logh7.engine

import java.util.Collections

data class PlanetStock(val baseId: Int, val owner: Allegiance, val camp: Int,
    val supplies: Int, val food: Int, val mineral: Int, val economy: PlanetEconomy? = null,
    val units: UnitInventory = UnitInventory(), val taxRate: Int? = null, val governorId: Int = 0, val garrisonCommanderId: Int = 0,
    val capitalAdministratorId: Int = 0, val capitalDefenseCommanderId: Int = 0, val guardInspectorId: Int = 0, val spareShips: SpareShipBoats = SpareShipBoats(),
    val treasury: Long = 0,
    /** Owner of automatic production progress; null denotes an untagged legacy checkpoint. */
    val productionCountry:CountryId?=null) {
    constructor(baseId:Int,power:Int,camp:Int,supplies:Int,food:Int,mineral:Int,economy:PlanetEconomy?=null,
        units:UnitInventory=UnitInventory(),taxRate:Int?=null,governorId:Int=0,garrisonCommanderId:Int=0,
        capitalAdministratorId:Int=0,capitalDefenseCommanderId:Int=0,guardInspectorId:Int=0,
        spareShips:SpareShipBoats=SpareShipBoats(),treasury:Long=0,productionCountry:CountryId?=null):this(baseId,Allegiance.fromLegacy(power),camp,
            supplies,food,mineral,economy,units,taxRate,governorId,garrisonCommanderId,capitalAdministratorId,
            capitalDefenseCommanderId,guardInspectorId,spareShips,treasury,productionCountry)
    val power:Int get()=owner.legacyPower()
    val country:CountryId? get()=owner.country
    fun belongsTo(country:CountryId)=owner==Allegiance.Country(country)
    init { require(baseId in 1..65535 && camp in 0..1 && supplies >= 0 && food >= 0 && mineral >= 0 &&
        (owner !is Allegiance.Independent || camp==0) &&
        (taxRate == null || taxRate in 0..100) && governorId >= 0 && (governorId == 0 || owner is Allegiance.Country && camp == 0) &&
        garrisonCommanderId >= 0 && (garrisonCommanderId == 0 || owner is Allegiance.Country && camp == 0) &&
        capitalAdministratorId>=0 && (capitalAdministratorId==0 || country==CountryId(3) && camp==0) &&
        capitalDefenseCommanderId>=0 && (capitalDefenseCommanderId==0 || owner is Allegiance.Country && camp==0) &&
        guardInspectorId>=0 && (guardInspectorId==0 || country==CountryId(2) && camp==0) && treasury>=0) }
}
data class PlanetStocks(val generation: Long, val producedDays: Long, val bases: Map<Int, PlanetStock>,
    val outfits: Map<Int, OutfitStock> = emptyMap(), val warehouses: Map<Int, OutfitWarehouse> = emptyMap(),
    val logisticsOfficers: Map<Int, LogisticsOffice> = emptyMap(), val deploymentInitialized: Boolean = false,
    val nextShipId: Int = 1, val nationalOffices:Map<NationalOffice,Int> = emptyMap(),
    val groundBattles:Map<Int,Long> = emptyMap(), val nationalTreasuries:Map<CountryId,Long> = emptyMap(),
    val strategic:StrategicState = StrategicState(),
    val tacticalCommands:TacticalCommandState=TacticalCommandState(),
    val flagshipMarket:FlagshipMarketState=FlagshipMarketState(),
    val outfitSequence:OutfitSequence=OutfitSequence(),val civic:CivicState=CivicState(),val budget:BudgetState=BudgetState(),
    val social:SocialState=SocialState(),
    /** 軍紀維持: outfit ID → stored discipline and when it was stored (OutfitDiscipline). */
    val discipline:Map<Int,OutfitDiscipline> = emptyMap(),
    /** Last game hour whose black-hole tidal loss was applied (BlackHoleTides); 0 before the first settlement. */
    val tidalHour:Long=0,
    /** Air (fighter) training level 1..3 per outfit from 空戦訓練; absent means 0. */
    val airTraining:Map<Int,Int> = emptyMap(),
    /** Voluntary deletion receipts by account and generated character ID for this generation. */
    val deletedCharacters: Map<String, Set<Int>> = emptyMap()) {
    init {
        require(generation > 0 && producedDays in 0..50000 && bases.size <= 350 && bases.all { (id, stock) -> id == stock.baseId })
        validateOutfitStocks(bases, outfits, warehouses, logisticsOfficers)
        require(nextShipId in 1..1_000_000)
        val ids = outfits.values.flatMap { it.activeShips?.values.orEmpty().map {u->u.id} + it.activeGround?.values.orEmpty().map {u->u.id} }
        require(ids.distinct().size == ids.size && ids.all { it < nextShipId }) { "Invalid active unit identity sequence" }
        require(outfits.values.all {it.activeGround?.values.orEmpty().all {u->u.base==0 || u.base in bases}}) {"Unknown ground base"}
        require(groundBattles.size<=350 && groundBattles.all {(base,at)->base in bases && at in 0..0xffffffffL})
        require(nationalOffices.values.all { it>0 }) { "Invalid national office holder" }
        require(nationalTreasuries.size<=1000 && nationalTreasuries.values.all {it>=0}) { "Invalid national treasury" }
        require(strategic.capitals.values.all {it in bases}) {"Unknown country capital"}
        require(flagshipMarket.offers.all {it.base in bases}) {"Unknown flagship exchange base"}
        require(civic.orders.values.all {it.base in bases}) {"Unknown civic order base"}
        require(budget.remittanceRates.keys.all {it in bases} && budget.quotes.values.all {it.base in bases}) {"Unknown budget base"}
        require(social.squares.keys.all {it in bases} && social.speeches.values.all {it.base in bases}) {"Unknown social base"}
        require(discipline.size<=1000 && discipline.keys.all {it>0}) {"Invalid outfit discipline"}
        require(tidalHour in 0..0xffffffffL/3600) {"Invalid tidal hour"}
        require(deletedCharacters.all { (account, ids) ->
            deletionAccount.matches(account) && ids.isNotEmpty() && ids.all { it >= 10_000 }
        }) { "Invalid character deletion receipts" }
        require(airTraining.size<=1000 && airTraining.all {(id,level)->id>0 && level in 1..3}) {"Invalid air training"}
    }
}
private val deletionAccount = Regex("[A-Za-z0-9._-]{1,30}")

interface PlanetStockStore : AutoCloseable {
    fun load(): PlanetStocks?
    fun save(stocks: PlanetStocks)
    override fun close() {}
}
fun interface WorldStateCommitter {
    fun saveWorld(navigation: Map<String, Navigator>, inventory: PlanetStocks?)
}
/** Only the supply interval is recovered; quantities, economy formulas and caps are designed policy. */
data class PlanetProductionPolicy(val suppliesPerDay: Int = 1000, val maximumStock: Int = Int.MAX_VALUE,
    val economy: PlanetEconomyPolicy = PlanetEconomyPolicy(), val units: UnitProductionPolicy = UnitProductionPolicy(),
    val tax: PlanetTaxRevenuePolicy = PlanetTaxRevenuePolicy(1,50),
    /** National treasury cost per living ship per day (FleetUpkeep); 0 disables upkeep. */
    val fleetUpkeepPerShip: Long = 800) {
    init { require(suppliesPerDay >= 0 && maximumStock > 0 && fleetUpkeepPerShip >= 0) }
}

/** World-actor-owned. Lazy settlement gives the same result regardless of query frequency or logins. */
internal class PlanetProduction(private val galaxy: Galaxy, private val store: PlanetStockStore?,
    private val startSeconds: Long, private val policy: PlanetProductionPolicy, generation: Long = 1,
    restored:PlanetStocks?=store?.load(),
    private val civicPlayers:(Long)->Collection<Navigator>? = {null},
    private val commitPersonnel:(PlanetStocks, PlanetStocks, Long, List<PersonnelActions.MonthlyPromotion>)->Boolean =
        { _, _, _, _ -> false }) {
    private val units = UnitProduction(galaxy, policy.units, policy.economy, policy.maximumStock)
    private val deployment = InitialOutfitDeployment(galaxy)
    private var current = restored?.also { restored ->
        require(restored.bases.keys == galaxy.bases.map { it.id }.toSet()) { "Inventory bases differ from the world seed" }
        require(restored.outfits.values.all { outfit -> outfit.position?.let { position ->
            position.baseId == 0 || galaxy.bases.single { it.id == position.baseId }.grid == position.grid
        } != false }) { "Restored outfit position differs from its current base" }
        restored.bases.values.forEach(BaseOfficePolicy(galaxy)::validate)
        require(restored.generation <= generation) { "Inventory belongs to a newer session" }
        val terms = ProductionUnits.definitions.associate { it.key to it.hours }
        require(restored.bases.values.all { stock -> stock.units.work.all { (key, hours) ->
            terms[key]?.let { hours in 0..it } == true
        } }) { "Invalid production progress" }
    }?.let(::detached)
    private fun detached(stocks: PlanetStocks) = stocks.copy(bases = Collections.unmodifiableMap(LinkedHashMap(stocks.bases)),
        outfits = Collections.unmodifiableMap(LinkedHashMap(stocks.outfits)),
        warehouses = Collections.unmodifiableMap(LinkedHashMap(stocks.warehouses)),
        logisticsOfficers = Collections.unmodifiableMap(LinkedHashMap(stocks.logisticsOfficers)),
        nationalOffices = Collections.unmodifiableMap(LinkedHashMap(stocks.nationalOffices)),
        groundBattles = Collections.unmodifiableMap(LinkedHashMap(stocks.groundBattles)),
        nationalTreasuries = Collections.unmodifiableMap(LinkedHashMap(stocks.nationalTreasuries)),
        strategic=stocks.strategic.detached(),tacticalCommands=stocks.tacticalCommands.detached(),
        flagshipMarket=stocks.flagshipMarket.detached(),civic=stocks.civic.detached(),budget=stocks.budget.detached(),social=stocks.social.detached(),
        deletedCharacters=Collections.unmodifiableMap(stocks.deletedCharacters.mapValues { (_, ids) ->
            Collections.unmodifiableSet(LinkedHashSet(ids))
        }))
    val maximumStock: Int get() = policy.maximumStock
    val defaultRemittanceRate:Int get()=policy.tax.remittanceRate
    /** Registered characters for periodic personnel rules; supplied by the gateway's character store.
     * Null means the supplier is not wired yet: production then stops just before the next 30-day
     * boundary instead of crossing it with nobody to process (startup catch-up runs before the gateway). */
    @Volatile var identities:(()->List<StrategicIdentity>)? = {emptyList()}
    fun snapshot(generation: Long) = current?.takeIf { it.generation == generation }
    fun infantryProduction(base:Int,country:CountryId):List<Int> =
        units.forCountry(base,country).filterNot {it.unit.ship}.map {it.unit.kind}
    private fun productionStopped(stocks:PlanetStocks,bombs:List<Bomb>,base:Int,dayEnd:Long)=
        EspionageActions.disabled(stocks,base,dayEnd) || bombs.any {EspionageActions.stopsProductionAt(it,dayEnd)}

    private fun settleResources(stock:PlanetStock,base:BaseCondition,stocks:PlanetStocks,
        dayEnd:Long,countries:CountryCatalog):PlanetStock {
        val economy=stock.nextDay(base,policy)
        val shipyard=ProductionActions.shipyard(galaxy,stocks,base.baseId,dayEnd)
        val planned=economy.supplies-stock.supplies
        val (built,manufactured)=if(base.habitability==0 && planned>0 && stock.country?.value in countries.countries &&
            (units.forCountry(base.baseId,stock.country,countries).isNotEmpty() || stock.units.work.isNotEmpty())) {
            val ratio=policy.economy.suppliesPerMineral
            val mineralUsed=((planned.toLong()+ratio-1)/ratio).toInt()
            val unconverted=economy.copy(supplies=stock.supplies,mineral=economy.mineral+mineralUsed)
            units.advanceWithSupplyBudget(unconverted,stock,shipyard,countries,planned)
        } else units.advance(economy,stock,shipyard,countries) to planned
        return GoalActions.lean(built,manufactured,stocks.social.goals.focus[base.baseId],policy.maximumStock)
    }

    /** Strategic planning checks production potential, without spending the next day's rations or fuel. */
    fun supplyForecast(stocks:PlanetStocks):(PlanetStock)->Boolean {
        val dayEnd=startSeconds+(stocks.producedDays+1)*86400L
        val bombs by lazy {stocks.social.justice.bombs.values.groupBy(Bomb::base)}
        fun stopped(base:Int)=productionStopped(stocks,bombs[base].orEmpty(),base,dayEnd)
        val rations by lazy {
            val capitals=CapitalProvisioning.capitals(galaxy,stocks)
            val countries=CountryCatalogLoader.current()
            val food=capitals.values.associateWith {id->
                val capital=stocks.bases.getValue(id)
                if(stopped(id) || capital.economy==null)capital.food
                else settleResources(capital,galaxy.conditions.getValue(id),stocks,dayEnd,countries).food
            }.toMutableMap()
            buildMap {
                for((id,stock) in stocks.bases.toSortedMap()) {
                    val source=capitals[stock.country] ?: continue
                    if(stopped(id))continue
                    val (_,amount)=CapitalProvisioning.topUp(stock,galaxy.conditions.getValue(id),policy,
                        capitals,food.getValue(source)) ?: continue
                    put(id,amount)
                    food[source]=food.getValue(source)-amount
                }
            }
        }
        return forecast@{stock->
            if(stock.economy==null || stopped(stock.baseId))return@forecast false
            val base=galaxy.conditions.getValue(stock.baseId)
            if(stock.nextDay(base,policy).supplies>stock.supplies)return@forecast true
            if(base.habitability!=0)return@forecast false
            val ration=rations[stock.baseId] ?: return@forecast false
            stock.copy(food=stock.food+ration).nextDay(base,policy).supplies>stock.supplies
        }
    }
    fun settle(session:SessionState)=settle(session.generation,session.gameMillis/1000,session.eliminated.keys)
    fun settle(generation: Long, seconds: Long,eliminated:Set<CountryId> = emptySet()): PlanetStocks {
        require(generation > 0 && seconds in startSeconds..0xffffffffL)
        val previous = current
        require(previous == null || previous.generation <= generation) { "Inventory belongs to a newer session" }
        val reached = (seconds - startSeconds) / 86400
        val generationStocks = previous?.takeIf { it.generation == generation } ?: InitialGovernment.seed(galaxy,
            PlanetStocks(generation, 0, galaxy.conditions.mapValues { (_, base) ->
                PlanetStock(base.baseId, galaxy.initialOwners.getValue(base.baseId), base.camp, base.supplies, base.food, 100_000)
            }), startSeconds)
        val initial = ActiveShips.initialize(deployment.initialize(generationStocks))
        // Upgrade old rows at their existing watermark; never replay already-produced days.
        val initialized = if (initial.bases.values.all { it.economy != null }) initial else initial.copy(bases = initial.bases.mapValues { (id, stock) ->
            if (stock.economy != null) stock else galaxy.conditions.getValue(id).let { base ->
                stock.copy(economy = PlanetEconomy(base.population, base.adultPopulation, base.approval, base.peace))
            }
        })
        val supplier=identities
        val days=if(supplier!=null)reached else minOf(reached,maxOf(initialized.producedDays,
            (initialized.producedDays/PoliticianLadder.PERIOD_DAYS+1)*PoliticianLadder.PERIOD_DAYS-1))
        // A non-durable test clock may rewind. Keep stock and the watermark; never produce a day twice.
        val national = initialized.nationalTreasuries.toMutableMap()
        // U-20: the 封土 card text (constmsg, evidence:client) gives a fief's taxes to its lord,
        // so the whole collected amount goes to the lord's private money, not the treasuries.
        val lordBalances = linkedMapOf<Int, Long>()
        val capitals = CapitalProvisioning.capitals(galaxy, initialized)
        val result = if (days <= initialized.producedDays) initialized else {
            val bases=initialized.bases.toMutableMap()
            // Settle capitals first each day; recipients share only today's real surplus in stable base-id order.
            val order=(capitals.values.sorted()+bases.keys.sorted()).distinct()
            val countryDefinitions=CountryCatalogLoader.current()
            val bombs=initialized.social.justice.bombs.values.groupBy(Bomb::base)
            var upkeepProjection=initialized
            repeat(Math.toIntExact(days - initialized.producedDays)) {day->
                val dayEnd=Math.addExact(startSeconds,Math.multiplyExact(initialized.producedDays+day+1,86400L))
                // Reserve every eligible base's resident ration before spending capital food on recruiting.
                val remainingRations=mutableMapOf<Int,Long>()
                val rations=buildMap {
                    for((id,stock) in bases) {
                        val source=CapitalProvisioning.source(stock,galaxy.conditions.getValue(id),capitals) ?: continue
                        if(productionStopped(initialized,bombs[id].orEmpty(),id,dayEnd))continue
                        val amount=CapitalProvisioning.missingRation(stock,policy)
                        if(amount==0)continue
                        put(id,amount)
                        remainingRations[source]=remainingRations.getOrDefault(source,0L)+amount
                    }
                }
                for(id in order) {
                    val previousDay=bases.getValue(id)
                    val base=galaxy.conditions.getValue(id)
                    // Production catches up before combat explodes pending bombs, so include their historical intervals.
                    val stopped=productionStopped(initialized,bombs[id].orEmpty(),id,dayEnd)
                    val revenue=PlanetTaxRevenue.assess(previousDay,base,policy.tax,BudgetActions.rate(initialized,id,policy.tax.remittanceRate))
                    val lord=initialized.strategic.fiefs[id]?.takeIf {character->
                        val death=initialized.strategic.people[character]?.deceasedAt ?: 0L
                        // evidence:guess — resume remittance after death. Same-tick production precedes combat.
                        death==0L || dayEnd<=death
                    }
                    if(lord!=null) {
                        val held=lordBalances[lord] ?: initialized.strategic.people[lord]?.money ?: 0L
                        // Cap each credit so catch-up never sums income that a daily settlement would discard.
                        lordBalances[lord]=minOf(0xffffffffL,held+revenue.collected)
                    } else if(revenue.central>0) {
                        val country=checkNotNull(previousDay.country)
                        national[country]=Math.addExact(national[country] ?: 0,revenue.central)
                    }
                    val source=CapitalProvisioning.source(previousDay,base,capitals)?.let(bases::getValue)
                    val settled = when {
                        stopped -> previousDay
                        source==null -> settleResources(previousDay,base,initialized,dayEnd,countryDefinitions)
                        else -> {
                            val demand=rations.getOrDefault(id,0)
                            val later=remainingRations.getOrDefault(source.baseId,0L)-demand
                            remainingRations[source.baseId]=later
                            val ration=minOf(demand,source.food)
                            val fed=previousDay.copy(food=previousDay.food+ration)
                            val surplus=(source.food-ration-later).coerceAtLeast(0)
                            val extra=if(surplus>0 &&
                                (units.forCountry(id,fed.country,countryDefinitions).any {!it.unit.ship} ||
                                    fed.units.work.keys.any {it.startsWith('T')}))
                                minOf(surplus,(policy.maximumStock.toLong()-fed.food).coerceAtLeast(0)).toInt() else 0
                            val built=settleResources(fed.copy(food=fed.food+extra),base,initialized,dayEnd,countryDefinitions)
                            val unused=minOf(extra,built.food)
                            bases[source.baseId]=source.copy(food=source.food-ration-(extra-unused))
                            built.copy(food=built.food-unused)
                        }
                    }
                    bases[id] = settled.copy(treasury = Math.addExact(previousDay.treasury, if (lord != null) 0 else revenue.local))
                }
                // Carry projected losses across daily bills; actual ship losses keep their separate backlog cap.
                if(policy.fleetUpkeepPerShip>0) {
                    upkeepProjection=BlackHoleTides.settle(galaxy,upkeepProjection,dayEnd)
                    FleetUpkeep.pay(upkeepProjection,national,policy.fleetUpkeepPerShip)
                }
            }
            initialized.copy(producedDays=days,bases=bases,nationalTreasuries=national).let {produced ->
                if(lordBalances.isEmpty())produced else produced.copy(strategic=produced.strategic.copy(people=produced.strategic.people+
                    lordBalances.mapValues {(lord,balance)->(produced.strategic.people[lord] ?: StrategicPerson()).copy(money=balance)}))
            }
        }
        // Personnel rules run once per crossed 30-day boundary, in order.
        var monthly=result
        val promoted=mutableListOf<PersonnelActions.MonthlyPromotion>()
        val players=civicPlayers(generation)
        val firstMonth=initialized.producedDays/PoliticianLadder.PERIOD_DAYS+1;val lastMonth=days/PoliticianLadder.PERIOD_DAYS
        if(days>initialized.producedDays && lastMonth>=firstMonth) {
            if (Power.EMPIRE.country !in eliminated) monthly=InitialGovernment.restoreMilitaryOffices(galaxy,monthly)
            val people=checkNotNull(supplier)()
            if(people.isNotEmpty())for(month in firstMonth..lastMonth) {
                val at=startSeconds+month*PoliticianLadder.PERIOD_DAYS*Justice.DAY
                val empire=Power.EMPIRE.country
                val minister=OrganizationalOfficePolicy(galaxy).holders(monthly,InitialGovernment.EMPIRE_MILITARY_MINISTER,empire)
                    .singleOrNull()?.character
                val actingNpcMinister=InitialGovernment.roster(monthly).any { it.id==minister && it.country==empire &&
                    ProposalActions.rank(monthly,it.id,empire,it.rank)==2 && !BattleDeath.deceased(monthly,it.id) &&
                    !monthly.social.justice.detained(it.id) && !CoupActions.rebel(monthly,it.id,empire) }
                monthly=PersonnelActions.promoteMonthly(monthly,people,eliminated,at,promoted,actingNpcMinister=actingNpcMinister)
                monthly=AbilityAging.monthly(PoliticianLadder.monthly(galaxy,monthly,people,month),people,month)
            }
            // The current positions are known only for the latest crossed review.
            monthly=NpcGovernmentAppointments.settle(galaxy,monthly,people,players.orEmpty(),eliminated)
        }
        // A throne vacated by death or removal is filled at the next settlement (SuccessionActions).
        if(monthly.social.succession.anyVacant())supplier?.invoke()?.let {monthly=SuccessionActions.accede(galaxy,monthly,it,seconds)}
        val settled=CivicActions.settle(galaxy,SuccessionActions.ranked(StrategyActions.settle(monthly,seconds,galaxy,players,eliminated=eliminated),supplier?.invoke().orEmpty(),g=galaxy),seconds,players,eliminated=eliminated)
        val withCargo = TransportActions.settleCargo(settled,previous)
        if (withCargo == previous) return checkNotNull(previous)
        val next = detached(withCargo)
        if (previous == null || previous.generation != generation || !commitPersonnel(previous, next, seconds, promoted))
            store?.save(next)
        current = next
        return next
    }

    /** Called only by the world actor after authorization; both sides share one durable replacement. */
    fun replace(expected: PlanetStocks, next: PlanetStocks): PlanetStocks {
        val result = prepareReplacement(expected, next)
        store?.save(result)
        publishCommitted(expected, result)
        return result
    }
    fun prepareReplacement(expected: PlanetStocks, next: PlanetStocks, cargoBaseline:PlanetStocks=expected): PlanetStocks {
        check(current === expected) { "Inventory changed during transaction" }
        require(next.generation == expected.generation && next.producedDays == expected.producedDays)
        require(next.bases.keys == expected.bases.keys)
        require(next.outfits.values.all { outfit -> outfit.position?.let { position ->
            position.baseId == 0 || galaxy.bases.single { it.id == position.baseId }.grid == position.grid
        } != false }) { "Outfit position differs from its current base" }
        return detached(TacticalCommandState.withoutGoneUnits(TransportActions.settleCargo(next,cargoBaseline)))
    }
    fun publishCommitted(expected: PlanetStocks, next: PlanetStocks) {
        check(current === expected)
        current = next
    }
}
