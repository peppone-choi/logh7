package org.logh7.engine

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.util.concurrent.atomic.AtomicReference

data class WorldSnapshot(val revision: Long, val acceptedCommands: Long, val session: SessionSnapshot? = null, val rejectedCommands: Long = 0,
    val navigators: Map<String, Navigator> = emptyMap(), val planetStocks: PlanetStocks? = null, val result:SessionResult?=null)
data class OfflineDockArrival(val captain: Navigator, val seconds: Long,
    val followers: Set<Int>, val recipients: Map<Int, String>)

sealed interface WorldCommand {
    data object Probe : WorldCommand
    data class ReadHomeIntelligence(val account:String,val connection:String,val generation:Long,
        val character:Int,val base:Int,val result:CompletableDeferred<HomeIntelligenceReport?>) : WorldCommand
    data class DeleteGeneratedCharacter(val account: String, val generation: Long, val character: Int,
        val registeredRank: Int, val result: CompletableDeferred<CharacterDeletionResult>) : WorldCommand
    data class AdvanceTo(val elapsedRealMillis: Long) : WorldCommand
    data class Join(val account: String, val country: CountryId?, val original: Boolean, val result: CompletableDeferred<Admission>, val connection: String? = null, val generation: Long? = null,
        /** The character store's current profile; seeds the strategic record when CP experience first raises an ability. */
        val profile: StrategicPerson? = null, val characterId: Int? = null) : WorldCommand {
        constructor(account:String,power:Power,original:Boolean,result:CompletableDeferred<Admission>,
            connection:String?=null,generation:Long?=null,profile:StrategicPerson?=null):
            this(account,power.country,original,result,connection,generation,profile)
    }
    data class Disconnect(val account: String, val connection: String? = null) : WorldCommand
    data class Exclude(val account: String) : WorldCommand
    data class OpenBattle(val id: String) : WorldCommand
    data class CloseBattle(val id: String) : WorldCommand
    data class Territory(val systems: Map<Power, Int>, val capturedCapitals: Set<Power>) : WorldCommand
    data object Restart : WorldCommand
    data class RequestRestart(val result: CompletableDeferred<Boolean>) : WorldCommand
    data class AdminEditBase(val request:AdminBaseEdit,val result:CompletableDeferred<AdminBaseEditResult>) : WorldCommand
    data class Navigate(val request: NavigationRequest, val result: CompletableDeferred<NavigationResult>) : WorldCommand
    data class Stock(val generation: Long, val result: CompletableDeferred<PlanetStocks>) : WorldCommand
    data class Logistics(val request: LogisticsRequest, val result: CompletableDeferred<LogisticsResult>) : WorldCommand
    data class AppointGarrison(val request: GarrisonAppointmentRequest,val result: CompletableDeferred<GarrisonAppointmentResult>) : WorldCommand
    data class DismissOffice(val request:OfficeDismissalRequest,val result:CompletableDeferred<OfficeDismissalResult>) : WorldCommand
    data class ResignOffice(val request:OfficeResignationRequest,val result:CompletableDeferred<OfficeResignationResult>) : WorldCommand
    data class Tax(val request: TaxRequest, val result: CompletableDeferred<TaxResult>) : WorldCommand
    data class Budget(val request:BudgetRequest,val result:CompletableDeferred<BudgetResult>) : WorldCommand
    data class Social(val request:SocialRequest,val result:CompletableDeferred<SocialResult>) : WorldCommand
    data class Reorganize(val request: ReorganizationRequest, val result: CompletableDeferred<ReorganizationResult>) : WorldCommand
    data class SupplyOutfit(val request: CompletenessSupplyRequest, val result: CompletableDeferred<CompletenessSupplyResult>) : WorldCommand
    data class TransferGround(val request: GroundTransferRequest, val result: CompletableDeferred<GroundTransferResult>) : WorldCommand
    data class SupplementOutfit(val request: SupplementRequest, val result: CompletableDeferred<SupplementResult>) : WorldCommand
    data class AssignStock(val request: StockAssignmentRequest, val result: CompletableDeferred<StockAssignmentResult>) : WorldCommand
    data class StrategyAction(val request:StrategyActionRequest,val result:CompletableDeferred<StrategyActionResult>) : WorldCommand
    data class FormOutfit(val request:OutfitFormationRequest,val result:CompletableDeferred<OutfitFormationResult>) : WorldCommand
    /** Runs [action] on the actor between commits (live backups); nothing commits until it returns. */
    data class Quiesce<T>(val action: () -> T, val result: CompletableDeferred<T>) : WorldCommand
}
interface CommandSink { suspend fun submit(command: WorldCommand) }
enum class EngineHealth { STARTING, RUNNING, STORAGE_FAILED, STOPPED }
interface SnapshotSource {
    fun snapshot(): WorldSnapshot
    fun health(): EngineHealth = EngineHealth.RUNNING
}

/** Only this actor owns and mutates world state. */
class WorldEngine(scope: CoroutineScope, private val rules: SessionRules = SessionRules.load(), private val ticking: Boolean = true,
    private val monotonicMillis: () -> Long = { System.nanoTime() / 1_000_000 },
    private val onEvent: (WorldEvent) -> Unit = {}, private val generationStore: SessionGenerationStore = MemorySessionGenerationStore(),
    private val durability: SessionDurability? = null,
    private val timings: ActorTimings? = null,
    private val metricNanos: () -> Long = System::nanoTime,
    private val galaxy: Galaxy? = null, private val navigationStore: NavigationStore? = null,
    navigationPolicy: NavigationPolicy = NavigationPolicy(), private val stockStore: PlanetStockStore? = null,
    productionPolicy: PlanetProductionPolicy = PlanetProductionPolicy(),
    private val worldStateCommitter: WorldStateCommitter? = null,
    private val npcPolicy:NpcTacticalPolicy=NpcTacticalPolicy(),
    /** The app wires recovery and character identities after construction; hold the clock until then. */
    private val awaitIdentities:Boolean=false,
    private val founding:CountryFoundingRegistry?=null) : CommandSink, SnapshotSource, AutoCloseable {
    val foundingEnabled:Boolean get()=founding!=null && worldStateCommitter!=null
    val clockSpeed: Long get() = rules.speed
    private data class Queued(val command: WorldCommand, val submittedNanos: Long? = null,
        val backpressured: Boolean = false, val scheduledTickNanos: Long? = null,
        val applied: CompletableDeferred<Unit>? = null, val advanceNow:Boolean=false)
    private val queue = Channel<Queued>(1024)
    private val tickPulse = Channel<Unit>(Channel.CONFLATED)
    private val tacticalTickAt = AtomicReference<Long?>(null)
    private val combatObservers = java.util.concurrent.CopyOnWriteArrayList<(TacticalImpact) -> Unit>()
    private val budgetObservers=java.util.concurrent.CopyOnWriteArrayList<(BudgetChange)->Unit>()
    fun provideIdentities(supplier:()->List<StrategicIdentity>):AutoCloseable {
        production?.identities=supplier
        tickPulse.trySend(Unit)
        return AutoCloseable {production?.identities={emptyList()}}
    }
    @Volatile private var originalBerthClaims:(Long)->List<OriginalBerthClaim> = {emptyList()}
    fun provideOriginalBerthClaims(supplier:(Long)->List<OriginalBerthClaim>):AutoCloseable {
        originalBerthClaims=supplier
        return AutoCloseable {originalBerthClaims={emptyList()}}
    }
    private val coupBaseObservers=java.util.concurrent.CopyOnWriteArrayList<(PlanetStocks,List<Int>)->Unit>()
    fun observeCoupBases(observer:(PlanetStocks,List<Int>)->Unit):AutoCloseable {
        coupBaseObservers+=observer;return AutoCloseable {coupBaseObservers.remove(observer)}
    }
    private val baseFacilityObservers = java.util.concurrent.CopyOnWriteArrayList<(PlanetStocks, List<Int>, Long) -> Unit>()
    fun observeBaseFacilities(observer: (PlanetStocks, List<Int>, Long) -> Unit): AutoCloseable {
        baseFacilityObservers += observer
        return AutoCloseable { baseFacilityObservers.remove(observer) }
    }

    private val coupDockCancellationObservers = java.util.concurrent.CopyOnWriteArrayList<(List<Navigator>) -> Unit>()
    fun observeCoupDockCancellations(observer: (List<Navigator>) -> Unit): AutoCloseable {
        coupDockCancellationObservers += observer
        return AutoCloseable { coupDockCancellationObservers.remove(observer) }
    }

    private fun publishCoupDockCancellations(players: List<Navigator>) {
        if (players.isEmpty()) return
        for (observer in coupDockCancellationObservers) try { observer(players) }
        catch (failure: Exception) { System.err.println("Coup dock cancellation delivery failed: ${failure.javaClass.simpleName}") }
    }

    private val offlineDockObservers = java.util.concurrent.CopyOnWriteArrayList<(OfflineDockArrival) -> Unit>()
    fun observeOfflineDockArrivals(observer: (OfflineDockArrival) -> Unit): AutoCloseable {
        offlineDockObservers += observer
        return AutoCloseable { offlineDockObservers.remove(observer) }
    }

    private val resultObservers=java.util.concurrent.CopyOnWriteArrayList<(WorldSnapshot)->Unit>()
    /** U-27: each published snapshot carrying a session result; observers must be idempotent per generation. */
    fun observeSessionResults(observer:(WorldSnapshot)->Unit):AutoCloseable {
        resultObservers+=observer;return AutoCloseable {resultObservers.remove(observer)}
    }
    fun observeBudget(observer:(BudgetChange)->Unit):AutoCloseable {
        budgetObservers+=observer;return AutoCloseable {budgetObservers.remove(observer)}
    }
    private val civicObservers=java.util.concurrent.CopyOnWriteArrayList<(CivicChange)->Unit>()
    fun observeCivic(observer:(CivicChange)->Unit):AutoCloseable {
        civicObservers+=observer;return AutoCloseable {civicObservers.remove(observer)}
    }
    private val successionObservers=java.util.concurrent.CopyOnWriteArrayList<(SuccessionNotice)->Unit>()
    fun observeSuccession(observer:(SuccessionNotice)->Unit):AutoCloseable {
        successionObservers+=observer;return AutoCloseable {successionObservers.remove(observer)}
    }
    private val tidalObservers=java.util.concurrent.CopyOnWriteArrayList<(TidalLoss)->Unit>()
    fun observeTides(observer:(TidalLoss)->Unit):AutoCloseable {
        tidalObservers+=observer;return AutoCloseable {tidalObservers.remove(observer)}
    }
    private val movementObservers = java.util.concurrent.CopyOnWriteArrayList<(TacticalMovement) -> Unit>()
    private val occupationObservers=java.util.concurrent.CopyOnWriteArrayList<(BaseOccupation)->Unit>()
    private val tacticalOfficeObservers = java.util.concurrent.CopyOnWriteArrayList<(Long, Set<Int>) -> Unit>()
    fun observeTacticalOfficeRefresh(observer: (Long, Set<Int>) -> Unit): AutoCloseable {
        tacticalOfficeObservers += observer
        return AutoCloseable { tacticalOfficeObservers.remove(observer) }
    }

    private val characterRefreshObservers=java.util.concurrent.CopyOnWriteArrayList<(List<Int>)->Unit>()
    /** Character IDs whose abilities/experience changed by CP-experience settlement. */
    fun observeCharacterRefresh(observer:(List<Int>)->Unit):AutoCloseable {
        characterRefreshObservers+=observer;return AutoCloseable {characterRefreshObservers.remove(observer)}
    }
    private val fortressSinkingObservers=java.util.concurrent.CopyOnWriteArrayList<(Navigator)->Unit>()
    /** The committed replacement navigator of each flagship sunk inside a breached fortress (FortressArmor). */
    fun observeFortressSinking(observer:(Navigator)->Unit):AutoCloseable {
        fortressSinkingObservers+=observer;return AutoCloseable {fortressSinkingObservers.remove(observer)}
    }
    fun observeOccupations(observer:(BaseOccupation)->Unit):AutoCloseable {
        occupationObservers+=observer;return AutoCloseable {occupationObservers.remove(observer)}
    }
    private val strategicMovementObservers=java.util.concurrent.CopyOnWriteArrayList<(NpcStrategicMovement)->Unit>()
    fun observeStrategicMovements(observer:(NpcStrategicMovement)->Unit):AutoCloseable {
        strategicMovementObservers+=observer;return AutoCloseable {strategicMovementObservers.remove(observer)}
    }
    private val groundBattleObservers=java.util.concurrent.CopyOnWriteArrayList<(GroundBattleResult)->Unit>()
    fun observeGroundBattles(observer:(GroundBattleResult)->Unit):AutoCloseable {
        groundBattleObservers+=observer;return AutoCloseable {groundBattleObservers.remove(observer)}
    }
    private val groundObservers=java.util.concurrent.CopyOnWriteArrayList<(TacticalGroundResult)->Unit>()
    fun observeGround(observer:(TacticalGroundResult)->Unit):AutoCloseable {
        groundObservers+=observer;return AutoCloseable {groundObservers.remove(observer)}
    }
    private val postureObservers=java.util.concurrent.CopyOnWriteArrayList<(TacticalPostureResult)->Unit>()
    private val commandObservers=java.util.concurrent.CopyOnWriteArrayList<(TacticalCommandResult)->Unit>()
    fun observeTacticalCommands(observer:(TacticalCommandResult)->Unit):AutoCloseable {
        commandObservers+=observer;return AutoCloseable {commandObservers.remove(observer)}
    }
    private fun publishTacticalCommands(events:List<TacticalCommandResult>) {
        for(event in events)for(observer in commandObservers)try {observer(event)}
        catch(failure:Exception){System.err.println("Tactical command delivery failed: ${failure.javaClass.simpleName}")}
    }
    fun observePostures(observer:(TacticalPostureResult)->Unit):AutoCloseable {
        postureObservers+=observer
        return AutoCloseable {postureObservers.remove(observer)}
    }
    private val supportObservers = java.util.concurrent.CopyOnWriteArrayList<(TacticalSupportResult) -> Unit>()
    fun observeSupport(observer:(TacticalSupportResult)->Unit):AutoCloseable {
        supportObservers+=observer
        return AutoCloseable {supportObservers.remove(observer)}
    }
    private fun publishSupport(results:List<TacticalSupportResult>) {
        for(result in results)for(observer in supportObservers)try {observer(result)}
        catch(failure:Exception){System.err.println("Tactical support delivery failed: ${failure.javaClass.simpleName}")}
    }
    private val tacticalEndObservers=java.util.concurrent.CopyOnWriteArrayList<(TacticalEnd)->Unit>()
    fun observeTacticalEnds(observer:(TacticalEnd)->Unit):AutoCloseable {
        tacticalEndObservers+=observer
        return AutoCloseable {tacticalEndObservers.remove(observer)}
    }
    fun observeMovements(observer:(TacticalMovement)->Unit):AutoCloseable {
        movementObservers+=observer
        return AutoCloseable {movementObservers.remove(observer)}
    }
    /** Register before accepting gateway clients; reconnects bootstrap from durable unit state. */
    fun observeCombat(observer: (TacticalImpact) -> Unit): AutoCloseable {
        combatObservers += observer
        return AutoCloseable { combatObservers.remove(observer) }
    }
    private fun publishCombat(impacts: List<TacticalImpact>) {
        for (impact in impacts) for (observer in combatObservers) try { observer(impact) }
        catch (failure: Exception) {
            // Delivery cannot roll back an already committed shot or poison durable world storage.
            System.err.println("Combat delivery failed: ${failure.javaClass.simpleName}")
        }
    }
    private fun settleCombat(session: SessionState, base: WorldSnapshot, afterCommit:()->Unit = {}) {
        if (navigation == null || production == null || galaxy == null) return
        val oldStocks=published.get().planetStocks?.takeIf {it.generation==session.generation}
        val experienced=settleExperience(session)
        val before=navigation.snapshot(session.generation)
        val previousStocks = production.snapshot(session.generation)
        val previousSocial = previousStocks?.social
        val movements=mutableListOf<TacticalMovement>()
        val strategicMovements=mutableListOf<NpcStrategicMovement>()
        val support=mutableListOf<TacticalSupportResult>()
        val postures=mutableListOf<TacticalPostureResult>()
        val ground=mutableListOf<TacticalGroundResult>()
        val groundBattles=mutableListOf<GroundBattleResult>()
        val occupations=mutableListOf<BaseOccupation>()
        val commands=mutableListOf<TacticalCommandResult>()
        val fortressSunk=mutableListOf<Navigator>()
        val cancelledDocking = mutableListOf<Navigator>()
        val impacts = TacticalCombat.settle(session,galaxy,navigation,production,worldStateCommitter,
            npcPolicy.copy(enabled=npcPolicy.enabled && worldStateCommitter!=null),rules.speed,movements::add,support::add,postures::add,ground::add,groundBattles::add,occupations::add,strategicMovements::add,commands::add,fortressSunk::add,
            settleOfficeRecovery = { old, updated, players -> settleOfficeRecovery(session.gameMillis / 1000, old, updated, players) },
            assignmentBlocked = { stocks, payload -> assignmentBlocked(session, stocks, payload) },
            npcWarehouseBlocked = { stocks, outfit ->
                logistics.blocksSupply(session, stocks, setOf(outfit)) ||
                    formations.blocksBase(session, stocks.outfits.getValue(outfit).baseId)
            },
            originalBerthClaims = if(npcPolicy.enabled && npcPolicy.strategic && worldStateCommitter!=null && session.ended==null)
                originalBerthClaims(session.generation) else emptyList(),
            onCoupDockCancellations = { cancelledDocking.addAll(it) })
        // A later recapture must not restore a warehouse reservation from before occupation.
        occupations.forEach {logistics.occupationCommitted(it.base)}
        // Publish this committed transaction before a later movement/retreat save can fail.
        publish(base.copy(navigators=navigation.snapshot(session.generation),planetStocks=production.snapshot(session.generation)),
            deferredCharacterRefresh=experienced.toSet())
        // Reconcile durable capital/session endings before observers can start a native
        // forced-undock transition that cannot finish once gameplay requests are frozen.
        afterCommit()
        // Deliver the return before other observers refresh the viewer from the new snapshot.
        for(event in fortressSunk)for(observer in fortressSinkingObservers)try {observer(event)}
        catch(failure:Exception){System.err.println("Fortress sinking delivery failed: ${failure.javaClass.simpleName}")}
        publishCoupDockCancellations(cancelledDocking)
        if(experienced.isNotEmpty())for(observer in characterRefreshObservers)try {observer(experienced)}
        catch(failure:Exception){System.err.println("Character refresh delivery failed: ${failure.javaClass.simpleName}")}
        for(event in strategicMovements)for(observer in strategicMovementObservers)try {observer(event)}
        catch(failure:Exception){System.err.println("NPC strategic movement delivery failed: ${failure.javaClass.simpleName}")}
        publishCombat(impacts)
        publishSupport(support)
        publishTacticalCommands(commands)
        for(event in ground)for(observer in groundObservers)try {observer(event)}
        catch(failure:Exception){System.err.println("Tactical ground delivery failed: ${failure.javaClass.simpleName}")}
        for(event in groundBattles)for(observer in groundBattleObservers)try {observer(event)}
        catch(failure:Exception){System.err.println("Ground battle delivery failed: ${failure.javaClass.simpleName}")}
        for(event in occupations)for(observer in occupationObservers)try {observer(event)}
        catch(failure:Exception){System.err.println("Occupation delivery failed: ${failure.javaClass.simpleName}")}
        for(movement in movements)for(observer in movementObservers)try {observer(movement)}
        catch(failure:Exception){System.err.println("Tactical movement delivery failed: ${failure.javaClass.simpleName}")}
        for(event in postures)for(observer in postureObservers)try {observer(event)}
        catch(failure:Exception){System.err.println("Tactical posture delivery failed: ${failure.javaClass.simpleName}")}
        // The impact already exits the defeated client's battlefield, including same-grid returns.
        // Other viewers still need the generic end after the final hit.
        for((account,player) in navigation.snapshot(session.generation)) {
            val old=before[account] ?: continue
            val connection=session.participants[account]?.connection ?: continue
            if(!old.cpPaused || player.cpPaused || old.grid!=player.grid ||
                impacts.any {it.departed==player && it.recipients[player.characterId]==connection})continue
            val event=TacticalEnd(session.generation,player.characterId,player.grid,connection)
            for(observer in tacticalEndObservers)try {observer(event)}
            catch(failure:Exception){System.err.println("Tactical end delivery failed: ${failure.javaClass.simpleName}")}
        }
        // Keep the previous battlefield membership until damage and exit notifications have been delivered.
        val settledStocks=production.snapshot(session.generation)
        val changedMerit=if(oldStocks==null)emptyList() else settledStocks?.strategic?.people.orEmpty()
            .filter { (id,person)->person.merit!=(oldStocks.strategic.people[id]?.merit ?: 0L) }.keys.toList()
        val coupOffices=changedCoupOffices(previousStocks,settledStocks)
        val changedByCoup=if(previousSocial?.coup==settledStocks?.social?.coup) emptyList() else
            navigation.snapshot(session.generation).mapNotNull { (account, player) ->
                val connection=session.participants[account]?.connection ?: return@mapNotNull null
                val id=player.characterId
                // A defeat notice still carries the previous cards, so it does not replace an office refresh.
                id.takeIf { (id in coupOffices || player.returnBase==0 && (before[account]?.returnBase ?: 0)>0 &&
                    impacts.none {it.departed==player && it.recipients[id]==connection}) &&
                    id !in experienced &&
                    occupations.none {it.recipients[id]==connection} && fortressSunk.none {it==player} }
            }
        val officeTargets=if(previousSocial==null || settledStocks==null) emptySet() else
            ProposalActions.approvedOfficeTargets(previousSocial.proposals,settledStocks.social.proposals)
        if (previousStocks != null && settledStocks != null) {
            val defeated = impacts.mapNotNull { it.departed?.characterId } + fortressSunk.map { it.characterId }
            publishTacticalOfficeRefresh(previousStocks, settledStocks, defeated)
        }
        val released=previousSocial?.justice?.detentions?.keys.orEmpty()-settledStocks?.social?.justice?.detentions?.keys.orEmpty()
        val changedCharacters=(changedMerit+changedByCoup+released+officeTargets).distinct()
        if(changedCharacters.isNotEmpty())for(observer in characterRefreshObservers)try {observer(changedCharacters)}
        catch(failure:Exception){System.err.println("Character refresh delivery failed: ${failure.javaClass.simpleName}")}
    }
    // Validate definitions before any recovery write; actual IDs never become native display identities.
    private fun validateWorldCountry(id:CountryId?) {
        if(id==null)return
        val catalog=CountryCatalogLoader.current()
        val definition=checkNotNull(catalog.countries[id.value]) {"Unknown world country ${id.value}"}
        check(definition.nativePower in 2..3 && definition.nativeCamp==0 &&
            catalog.shipStyle(id).value in setOf("empire","alliance") && OrganizationOffices.system(id,catalog) in 2..3) {
            "Unsupported world country ${id.value}"
        }
    }
    private val initialWorld = try {
        galaxy?.initialOwners?.values?.forEach {validateWorldCountry(it.country)}
        galaxy?.countryStarts?.keys?.forEach(::validateWorldCountry)
        val stocks=stockStore?.load()?.also {stocks->
            stocks.bases.values.forEach {validateWorldCountry(it.country)}
            stocks.outfits.values.forEach {validateWorldCountry(it.country);it.shipStyle.nativePower}
            stocks.warehouses.values.forEach {validateWorldCountry(it.country);it.shipStyle.nativePower}
            stocks.strategic.offices.forEach {validateWorldCountry(it.country)}
            stocks.strategic.capitals.forEach {(id,base)->validateWorldCountry(id);check(galaxy?.bases?.any {it.id==base}==true) {"Unknown country capital"}}
        }
        val players=if(galaxy==null)emptyMap() else navigationStore?.load().orEmpty()
        players.values.forEach {player->
            validateWorldCountry(player.country)
            player.shipStyle.nativePower
        }
        stocks to players
    } catch(failure:Exception) {
        listOfNotNull(durability,navigationStore,stockStore).forEach {store->
            try {store.close()} catch(closing:Exception) {failure.addSuppressed(closing)}
        }
        throw failure
    }
    private val simulation = SessionSimulation(rules, generationStore.current())
    private val navigation = galaxy?.let {
        Navigation(it, navigationStore, navigationPolicy, rules.cpIntervalSeconds, rules.speed, initialWorld.second,
            worldManagesRetreats = true, recoveryPenalty = ::officeRecoveryPenalty)
    }
    private var durableState = durability?.let { store ->
        try {
            var restored = store.load()
            // A restored membership must still reference a registered actual country before connection recovery.
            if(galaxy!=null) {
                restored.session.participants.values.forEach {validateWorldCountry(it.country)}
                restored.session.countries.forEach(::validateWorldCountry)
            }
            // A founding world checkpoint may have committed just before the participant journal.
            if(founding!=null)for((account,player) in initialWorld.second) {
                val country=player.country ?: continue
                val member=restored.session.participants[account] ?: continue
                val stocks=initialWorld.first ?: continue
                if(restored.session.ended!=null || player.generation!=restored.session.generation ||
                    stocks.generation!=player.generation || member.original || member.country!=null ||
                    country !in stocks.strategic.capitals || !founding.matches(country,player.generation,player.characterId,account))continue
                val action=SessionAction.Defect(account,country)
                val next=transitionSession(rules,restored,action)
                check(!next.rejected) {"Founding membership recovery was rejected"}
                store.commit(action,next);restored=next.state
            }
            if (restored.session.participants.values.any { it.online || it.connection != null }) {
                val recovered = transitionSession(rules, restored, SessionAction.RecoverConnections)
                store.commit(SessionAction.RecoverConnections, recovered)
                recovered.state
            } else restored
        } catch (failure: Exception) {
            listOfNotNull(store,navigationStore,stockStore).forEach {
                try {it.close()} catch(closing:Exception) {failure.addSuppressed(closing)}
            }
            throw failure
        }
    }
    private val initialElapsed = durableState?.elapsed ?: 0L
    private val production = galaxy?.let { PlanetProduction(it, stockStore, rules.startSeconds, productionPolicy,
        durableState?.session?.generation ?: simulation.snapshot().generation,initialWorld.first,
        {generation->navigation?.snapshot(generation)?.values}, ::commitProductionPersonnel)
        .also {if(awaitIdentities)it.identities=null} }
    private val territory=galaxy?.let(::WorldTerritory)
    private val officePolicy = galaxy?.let { OrganizationalOfficePolicy(it) }
    private var countedOffices: PlanetStocks? = null
    private var officeCounts = emptyMap<Pair<Int, CountryId>, Int>()

    private fun officesIn(stocks: PlanetStocks): Map<Pair<Int, CountryId>, Int> {
        if (countedOffices !== stocks) {
            officeCounts = checkNotNull(officePolicy).all(stocks).groupingBy { it.character to it.country }.eachCount()
            countedOffices = stocks
        }
        return officeCounts
    }

    private fun officeRecoveryPenalty(player: Navigator): Int {
        val country = player.country ?: return 0
        val stocks = production?.snapshot(player.generation) ?: return 0
        return OfficeCpRecovery.penalty(officesIn(stocks)[player.characterId to country] ?: 0)
    }

    /** Commit automatic flagship upgrades together with rank and office changes. */
    private fun commitProductionPersonnel(old: PlanetStocks, updated: PlanetStocks, now: Long,
        promoted: List<PersonnelActions.MonthlyPromotion>): Boolean {
        val committer = worldStateCommitter ?: return false
        val movement = navigation ?: return false
        val previous = movement.snapshot(old.generation)
        val recovered = settleOfficeRecovery(now, old, updated, previous)
        val byCharacter=promoted.groupBy {it.character}
        val next = if(byCharacter.isEmpty())recovered else recovered.mapValues {(_, player)->
            byCharacter[player.characterId].orEmpty().fold(player) { current,promotion->
                if(promotion.country==current.country)
                    PersonnelActions.upgradeFlagship(current,promotion.rank,promotion.at) else current
            }
        }
        if (previous == next) return false
        committer.saveWorld(next, updated)
        movement.publishCommitted(previous, next, old.generation)
        return true
    }

    private fun tacticalOfficeAuthorityChanged(old: PlanetStocks, updated: PlanetStocks, outfit: OutfitStock): Boolean {
        val replacement = updated.outfits[outfit.id] ?: return false
        return outfit.activeShips?.values.orEmpty().any {
            TacticalAuthority.commander(outfit, it, old) != TacticalAuthority.commander(replacement, it, updated)
        }
    }

    private fun changedTacticalOfficeOutfits(old: PlanetStocks, updated: PlanetStocks, formerMember: Int): Set<Int> =
        old.outfits.values.filter { outfit ->
            // A detached outfit has no members; only its ships' delegated commander names the former one.
            (formerMember in outfit.members() || outfit.activeShips?.values.orEmpty().any {
                TacticalAuthority.commander(outfit, it, old) == formerMember
            }) && tacticalOfficeAuthorityChanged(old, updated, outfit)
        }.map { it.id }.toSet()

    private fun publishTacticalOfficeRefresh(old: PlanetStocks, updated: PlanetStocks, defeated: List<Int> = emptyList()) {
        if (tacticalOfficeObservers.isEmpty()) return
        val outfits = ProposalActions.approvedOfficeRemovals(old.social.proposals, updated.social.proposals)
            .flatMapTo(linkedSetOf()) { changedTacticalOfficeOutfits(old, updated, it) }
        ProposalActions.approvedOutfitAppointments(old.social.proposals, updated.social.proposals).filterTo(outfits) { id ->
            old.outfits[id]?.let { tacticalOfficeAuthorityChanged(old, updated, it) } == true
        }
        val deceased = defeated.filterTo(hashSetOf()) { !BattleDeath.deceased(old, it) && BattleDeath.deceased(updated, it) }
        if (deceased.isNotEmpty()) {
            for (outfit in old.outfits.values) {
                if (outfit.activeShips?.values.orEmpty().any { TacticalAuthority.commander(outfit, it, old) in deceased } &&
                    tacticalOfficeAuthorityChanged(old, updated, outfit)) outfits += outfit.id
            }
        }
        if (outfits.isEmpty()) return
        for (observer in tacticalOfficeObservers) try { observer(updated.generation, outfits) }
        catch (failure: Exception) { System.err.println("Tactical office refresh delivery failed: ${failure.javaClass.simpleName}") }
    }

    /** Holders whose cards a revolt, its success or its suppression gave or took in this commit. */
    private fun changedCoupOffices(old: PlanetStocks?, updated: PlanetStocks?): Set<Int> {
        if (officePolicy == null || old == null || updated == null || old.social.coup == updated.social.coup) return emptySet()
        val before = officePolicy.all(old).toSet()
        val after = officePolicy.all(updated).toSet()
        return ((before - after) + (after - before)).map { it.character }.toSet()
    }

    private fun settleOfficeRecovery(now: Long, old: PlanetStocks, updated: PlanetStocks,
        players: Map<String, Navigator>): Map<String, Navigator> {
        if (old.strategic.offices == updated.strategic.offices && old.bases == updated.bases &&
            old.outfits == updated.outfits && old.nationalOffices == updated.nationalOffices &&
            old.logisticsOfficers == updated.logisticsOfficers && old.strategic.capitals == updated.strategic.capitals) return players
        val before = officesIn(old)
        val after = officesIn(updated)
        val previousPlayers = navigation?.snapshot(old.generation).orEmpty()
        val identities by lazy { production?.identities?.invoke().orEmpty().associateBy { it.id } }
        return players.mapValues { (account, player) ->
            val oldCountry = previousPlayers[account]?.country
            val oldPenalty = OfficeCpRecovery.penalty(before[player.characterId to oldCountry] ?: 0)
            if (oldPenalty == OfficeCpRecovery.penalty(after[player.characterId to player.country] ?: 0)) return@mapValues player
            val abilities = old.strategic.people[player.characterId]?.abilities ?: profiles[account]?.abilities
                ?: identities[player.characterId]?.abilities ?: return@mapValues player
            checkNotNull(navigation).recoverCp(player, abilities[1], abilities[2], now, oldPenalty)
        }
    }
    private val published = AtomicReference(durableState?.snapshot(rules) ?: WorldSnapshot(0, 0, simulation.snapshot()))
    private val origin = monotonicMillis()
    private var elapsed = initialElapsed
    private val logistics = OutfitLogistics(monotonicMillis,galaxy)
    private val formations=OutfitFormationService(clock=monotonicMillis)

    private fun assignmentBlocked(session: SessionState, stocks: PlanetStocks, payload: StockAssignmentProposal): Boolean =
        formations.blocksBase(session, payload.base) || logistics.blocksSupply(session, stocks, stocks.outfits.keys)
    private fun settlePersonalRetreats(session: SessionState) {
        val navigation = navigation ?: return
        val before = navigation.snapshot(session.generation)
        val stocks = production?.snapshot(session.generation)
        val next = navigation.previewRetreats(session, stocks, before)
        if (next == before) return
        val updated = stocks?.let { initial ->
            next.entries.fold(initial) { inventory, (account, arrived) ->
                if (before.getValue(account).grid == arrived.grid) inventory
                else StrategicOperations.startOnWarp(inventory, arrived.grid, session.gameMillis / 1000,
                    listOf(arrived), null, session.eliminated.keys)
            }
        }
        if (updated != null && updated !== stocks) {
            val committer = worldStateCommitter ?: return
            val production = checkNotNull(production)
            val prepared = production.prepareReplacement(checkNotNull(stocks), updated)
            committer.saveWorld(next, prepared)
            navigation.publishCommitted(before, next, session.generation)
            production.publishCommitted(stocks, prepared)
        } else {
            navigation.saveReplacement(before, next, session.generation)
        }
    }

    private fun settlePersonalRetreatsForRequest(request: NavigationRequest, session: SessionState) {
        if (navigation?.sessionRejection(request, session) == null &&
            !BattleDeath.deceased(production?.snapshot(session.generation), request.characterId))
            settlePersonalRetreats(session)
    }

    private fun recoverNavigation(request:NavigationRequest,session:SessionState):NavigationResult? {
        val navigation=navigation ?: return null
        settlePersonalRetreatsForRequest(request, session)
        val stocks=production?.snapshot(session.generation)
        if(BattleDeath.deceased(stocks,request.characterId))return navigation.apply(request,session,stocks)
        val player=navigation.snapshot(session.generation)[request.account]
        val now=session.gameMillis/1000
        // Strategy command recovery still has to use live forces when settling a pending retreat.
        if(player?.warpReadyAt?.let {it<=now}!=true && player?.dockReadyAt?.let {it<=now}!=true)
            return navigation.apply(request,session,retreatStocks=stocks)
        val galaxy=galaxy ?: return navigation.apply(request,session,retreatStocks=stocks)
        val production=production ?: return navigation.apply(request,session)
        val result=FleetNavigation.apply(request,session,galaxy,navigation,production,
            production.settle(session),worldStateCommitter) {
            logistics.blocksMovement(session,it,production.snapshot(session.generation))
        }
        // A deferred fleet arrival leaves the authenticated actor's pending work in place.
        // Let the strategic command's own policy return BUSY without charging it.
        return if(result.rejection==NavigationRejection.BUSY || result.rejection==NavigationRejection.CRUISE)
            result.copy(player=result.previous) else result
    }
    /** Due fuel/docking/warp work of an offline captain completes on the world clock (checklist §3, `evidence:guess`). */
    private fun dueOfflineWork(session:SessionState,account:String,player:Navigator):Boolean {
        val member=session.participants[account] ?: return false
        if(member.online || player.cpPaused || player.generation!=session.generation)return false
        val now=session.gameMillis/1000
        (player.dockReadyAt ?: player.warpReadyAt)?.let {return it<=now}
        return player.strategy?.jobs.orEmpty().any {it.completesAtGameMillis/1000<=now} ||
            (player.strategy==null && player.fuelReadyAt?.let {it<=now}==true)
    }
    private fun offlineAbilities(account:String,player:Navigator,stocks:PlanetStocks?,
        registered:()->List<Int>?):List<Int>? =
        (stocks?.strategic?.people?.get(player.characterId)?.abilities ?: profiles[account]?.abilities
            ?: registered())?.takeIf {it.size>2}
    /**
     * Runs the login settlement path for each offline captain whose job is due, so the fleet moves with the
     * flagship and observers see the arrival without waiting for a reconnect. A deferred fleet (a member is busy)
     * keeps its job and is retried on a later tick; only future deadlines schedule ticks, so it cannot spin.
     */
    private data class OfflineArrivals(val warps: List<NpcStrategicMovement> = emptyList(), val docks: List<OfflineDockArrival> = emptyList())

    private fun settleOfflineNavigation(session:SessionState): OfflineArrivals {
        val navigation=navigation ?: return OfflineArrivals()
        if(session.ended!=null)return OfflineArrivals()
        val movements=mutableListOf<NpcStrategicMovement>()
        val dockArrivals = mutableListOf<OfflineDockArrival>()
        val identities by lazy {production?.identities?.invoke().orEmpty().associateBy {it.id}}
        for((account,player) in navigation.snapshot(session.generation).toSortedMap()) {
            if(!dueOfflineWork(session,account,player))continue
            val member=session.participants.getValue(account)
            // CP recovery needs the captain's saved abilities or last join profile. Otherwise a warp waits for login:
            // arriving in contact resets the recovery clock, which would forfeit the CP earned before arrival.
            val abilities=offlineAbilities(account,player,production?.snapshot(session.generation)) {
                identities[player.characterId]?.abilities
            }
            if(abilities==null && player.warpTarget!=null)continue
            val beforeDock = player.dockTarget?.let { navigation.snapshot(session.generation) }
            val result=recoverNavigation(NavigationRequest(account,player.characterId,player.country,member.connection.orEmpty(),
                session.generation,politics=abilities?.get(1) ?: 50,administration=abilities?.get(2) ?: 50,
                offlineSettle=true,offlineAbilities=abilities!=null),session) ?: continue
            val arrived=navigation.snapshot(session.generation)[account] ?: continue
            if(result.completedWarp && arrived.grid!=player.grid)movements+=offlineArrival(session,player,arrived)
            if (result.completedDock && arrived.baseId == player.dockTarget && arrived.baseId != player.baseId && beforeDock != null) {
                val current = navigation.snapshot(session.generation)
                val followers = current.mapNotNull { (peer, next) ->
                    next.characterId.takeIf { peer != account && next.grid == arrived.grid && next.baseId == arrived.baseId &&
                        beforeDock[peer]?.baseId != next.baseId }
                }.toSet()
                val recipients = session.participants.mapNotNull { (peer, participant) ->
                    val viewer = current[peer] ?: return@mapNotNull null
                    participant.connection?.takeIf { participant.online && viewer.grid == arrived.grid }
                        ?.let { viewer.characterId to it }
                }.toMap()
                if (recipients.isNotEmpty()) dockArrivals += OfflineDockArrival(arrived, session.gameMillis / 1000, followers, recipients)
            }
        }
        return OfflineArrivals(movements, dockArrivals)
    }

    private fun publishOfflineArrivals(arrivals: OfflineArrivals) {
        for(event in arrivals.warps)for(observer in strategicMovementObservers)try {observer(event)}
        catch(failure:Exception){System.err.println("Offline arrival delivery failed: ${failure.javaClass.simpleName}")}
        for (event in arrivals.docks) for (observer in offlineDockObservers) try { observer(event) }
        catch (failure: Exception) { System.err.println("Offline docking delivery failed: ${failure.javaClass.simpleName}") }
    }
    private fun offlineArrival(session:SessionState,before:Navigator,after:Navigator):NpcStrategicMovement {
        val stocks=production?.snapshot(session.generation)
        val outfit = if (galaxy != null && stocks != null) FleetNavigation.commandedOutfit(after, stocks, galaxy) else null
        val units=outfit?.activeShips?.values.orEmpty().filter {it.boats>0}.map {it.id}.take(300)
        val audience=session.participants.mapNotNull {(account,member)->
            navigation?.snapshot(session.generation)?.get(account)?.takeIf {member.online && member.connection!=null}
                ?.let {it.characterId to checkNotNull(member.connection)}}.toMap()
        return NpcStrategicMovement(session.generation,if(units.isEmpty())0 else outfit!!.id,before.grid,after.grid,
            session.gameMillis/1000,units,audience)
    }
    /** A commit or post-commit processing failure has blocked further durable mutations. */
    @Volatile private var storageFailed = false
    private val profiles = java.util.concurrent.ConcurrentHashMap<String, StrategicPerson>()
    /** Converts accumulated strategic CP into ability experience in one world transaction (CpExperience). */
    private fun settleExperience(session: SessionState): List<Int> {
        val committer = worldStateCommitter ?: return emptyList()
        if (navigation == null || production == null || storageFailed) return emptyList()
        val stocks = production.snapshot(session.generation) ?: return emptyList()
        val players = navigation.snapshot(session.generation)
        val identities by lazy { production.identities?.invoke().orEmpty().associateBy { it.id } }
        val (next, after) = CpExperience.settle(players, stocks) { account ->
            profiles[account]?.let { return@settle it }
            val player = players.getValue(account)
            val existing = stocks.strategic.people[player.characterId]?.takeIf { it.abilities == null } ?: return@settle null
            val identity = identities[player.characterId]?.takeIf { it.country == player.country } ?: return@settle null
            existing.copy(abilities = identity.abilities)
        } ?: return emptyList()
        val prepared = production.prepareReplacement(stocks, after)
        try { committer.saveWorld(next, prepared) }
        catch (failure: java.io.IOException) { storageFailed = true; System.err.println("CP experience commit failed: ${failure.javaClass.simpleName}"); return emptyList() }
        navigation.publishCommitted(players, next, session.generation); production.publishCommitted(stocks, prepared)
        return next.filter { (account, p) -> players[account] != p }.values.map { it.characterId }
    }
    private fun replacingCharacter(join: WorldCommand.Join, session: SessionState): Boolean {
        val participant = session.participants[join.account] ?: return false
        if (participant.online || participant.country != join.country || participant.original == join.original ||
            join.characterId == null || join.generation != null && join.generation != session.generation) return false
        val stocks = production?.snapshot(session.generation)
        val predecessor = navigation?.snapshot(session.generation)?.get(join.account)
        if (predecessor == null) return !stocks?.deletedCharacters?.get(join.account).isNullOrEmpty()
        return predecessor.characterId != join.characterId && BattleDeath.deceased(stocks, predecessor.characterId)
    }

    private fun publish(snapshot:WorldSnapshot,deferredCharacterRefresh:Set<Int> = emptySet()) {
        val previous = published.get()
        val old=previous.planetStocks
        val inventory=snapshot.planetStocks
        // Retire ineligible logistics reservations before a later appointment can restore the holder's access.
        if(inventory!=null && inventory!==old)logistics.expireIneligible(inventory)
        if (galaxy != null && inventory != null) formations.expireIneligible(galaxy, snapshot.navigators, inventory)
        val result=if(snapshot.session?.ended!=null && snapshot.planetStocks!=null && galaxy!=null)
            SessionResults.fromWorld(galaxy,snapshot) else null
        val previousResult=previous.result
        published.set(snapshot.copy(result=result))
        if (inventory != null && old != null && old.generation == inventory.generation &&
            tacticalOfficeObservers.isNotEmpty() && old.tacticalCommands.entryAuthority != inventory.tacticalCommands.entryAuthority) {
            val outfits = inventory.outfits.values.filter { outfit ->
                old.outfits[outfit.id]?.let { tacticalOfficeAuthorityChanged(old, inventory, it) } == true
            }.map { it.id }.toSet()
            if (outfits.isNotEmpty()) for (observer in tacticalOfficeObservers) try { observer(inventory.generation, outfits) }
            catch (failure: Exception) { System.err.println("Tactical office refresh delivery failed: ${failure.javaClass.simpleName}") }
        }
        if(result!=null && previousResult==null)published.get().let {s->resultObservers.forEach {it(s)}}
        if(inventory!=null && old!=null && old.generation==inventory.generation && old.social.coup!=inventory.social.coup) {
            val bases=inventory.bases.keys.filter {id->old.bases[id]?.camp!=inventory.bases.getValue(id).camp}
            if(bases.isNotEmpty())for(observer in coupBaseObservers)try {observer(inventory,bases)}
            catch(failure:Exception){System.err.println("Coup base refresh failed: ${failure.javaClass.simpleName}")}
        }
        val beforeSeconds = previous.session?.gameSeconds
        val afterSeconds = snapshot.session?.gameSeconds
        if (baseFacilityObservers.isNotEmpty() && galaxy != null && old != null && inventory != null &&
            old.generation == inventory.generation && beforeSeconds != null && afterSeconds != null) {
            val before = old.social.production
            val after = inventory.social.production
            val bases = (before.destroyed + after.destroyed + before.built.keys + after.built.keys).filter { id ->
                ProductionActions.shipyardPresent(galaxy, old, id, beforeSeconds) !=
                    ProductionActions.shipyardPresent(galaxy, inventory, id, afterSeconds)
            }
            if (bases.isNotEmpty()) for (observer in baseFacilityObservers) try {
                observer(inventory, bases, afterSeconds)
            } catch (failure: Exception) {
                System.err.println("Base facility refresh failed: ${failure.javaClass.simpleName}")
            }
        }
        // An imperial vacancy can be resolved on any settlement, before the next monthly personnel changes.
        if(inventory!=null && old!=null && inventory!==old && old.generation==inventory.generation) {
            val monthly=inventory.producedDays/PoliticianLadder.PERIOD_DAYS>old.producedDays/PoliticianLadder.PERIOD_DAYS
            val priorEmperors by lazy { officePolicy?.all(old).orEmpty().filter {it.card==1}.map {it.character}.toSet() }
            val changedPeople=inventory.strategic.people.keys.filter {id ->
                val before=old.strategic.people[id]
                val after=inventory.strategic.people[id]
                val rankChanged=before?.rank!=after?.rank
                val throneChanged=rankChanged && (before?.rank==0 ||
                    (after?.rank==0 && id !in priorEmperors))
                throneChanged || monthly && (rankChanged || before?.militaryRank!=after?.militaryRank || before?.abilities!=after?.abilities)
            }
            val changed=(if(monthly) {
                val oldChairs=old.strategic.offices.filter {it.card==PoliticianLadder.CHAIRMAN_CARD}.toSet()
                val newChairs=inventory.strategic.offices.filter {it.card==PoliticianLadder.CHAIRMAN_CARD}.toSet()
                val appointments=officePolicy?.takeIf { InitialGovernment.roster(inventory).isNotEmpty() }?.let {policy ->
                    val before=NpcGovernmentAppointments.refreshedCards.flatMap {policy.holders(old,it)}.toSet()
                    val after=NpcGovernmentAppointments.refreshedCards.flatMap {policy.holders(inventory,it)}.toSet()
                    (before-after)+(after-before)
                }.orEmpty()
                (changedPeople+((oldChairs-newChairs)+(newChairs-oldChairs)+appointments).map {it.character}).distinct()
            } else changedPeople).filterNot {it in deferredCharacterRefresh}
            if(changed.isNotEmpty())for(observer in characterRefreshObservers)try {observer(changed)}
            catch(failure:Exception){System.err.println("Character refresh delivery failed: ${failure.javaClass.simpleName}")}
        }
        if(inventory!=null && old!=null && old.generation==inventory.generation &&
            (old.budget!=inventory.budget || old.nationalTreasuries!=inventory.nationalTreasuries ||
                old.bases.any {(id,b)->b.treasury!=inventory.bases[id]?.treasury})) {
            val bases=inventory.bases.keys.filter {old.bases[it]?.treasury!=inventory.bases[it]?.treasury ||
                old.budget.remittanceRates[it]!=inventory.budget.remittanceRates[it]}.toSet()
            val event=BudgetChange(inventory,bases,production?.defaultRemittanceRate ?: 50)
            for(observer in budgetObservers)try {observer(event)}
            catch(failure:Exception){System.err.println("Budget delivery failed: ${failure.javaClass.simpleName}")}
        }
        if(inventory!=null && old!=null && old.generation==inventory.generation && old.civic!=inventory.civic) {
            val affected=(old.civic.orders.keys+inventory.civic.orders.keys).filter {old.civic.orders[it]!=inventory.civic.orders[it]}
                .flatMap {id->listOfNotNull(old.civic.orders[id]?.base,inventory.civic.orders[id]?.base)}.toSet()
            val event=CivicChange(inventory.generation,inventory,affected)
            for(observer in civicObservers)try {observer(event)}
            catch(failure:Exception){System.err.println("Civic delivery failed: ${failure.javaClass.simpleName}")}
        }
        if(inventory!=null && old!=null)for(event in SuccessionActions.notices(old,inventory,snapshot.session?.gameSeconds ?: 0L)) {
            for(observer in successionObservers)try {observer(event)}
            catch(failure:Exception){System.err.println("Succession delivery failed: ${failure.javaClass.simpleName}")}
        }
        if(inventory!=null && old!=null && tidalObservers.isNotEmpty()) {
            val losses=BlackHoleTides.losses(old,inventory,snapshot.session?.gameSeconds ?: 0L,galaxy)
            if(losses.isNotEmpty()) {
                val session=durableState?.session ?: simulation.exportState()
                val refreshedGrids=mutableSetOf<Int>()
                for(loss in losses) {
                    val grid=loss.grid
                    val recipients=if(grid==null || session.generation!=loss.generation || !refreshedGrids.add(grid))emptyMap()
                    else session.participants.mapNotNull {(account,member)->
                        val connection=member.connection?.takeIf {member.online} ?: return@mapNotNull null
                        val player=snapshot.navigators[account]?.takeIf {
                            it.generation==loss.generation && it.grid==grid && it.cpPaused && it.baseId==0 && it.mode==5
                        } ?: return@mapNotNull null
                        player.characterId to connection
                    }.toMap()
                    val event=loss.copy(tacticalRecipients=recipients)
                    for(observer in tidalObservers)try {observer(event)}
                    catch(failure:Exception){System.err.println("Tidal delivery failed: ${failure.javaClass.simpleName}")}
                }
            }
        }
        scheduleDeadline(snapshot)
    }

    private fun scheduleDeadline(snapshot:WorldSnapshot) {
        val session=durableState?.session ?: simulation.exportState()
        // The ended clock stands still, so unfinished battle deadlines would re-arm immediate ticks until the restart.
        if(session.ended!=null) {
            tacticalTickAt.set(null)
            tickPulse.trySend(Unit)
            return
        }
        val personal=snapshot.navigators.values.asSequence().filter {it.generation==session.generation && it.cpPaused && it.baseId==0 && it.hull!=null}
            .mapNotNull {it.motion?.takeIf {m->m.grid==it.grid}}
        val ships=snapshot.planetStocks?.takeIf {it.generation==session.generation}?.outfits?.values.orEmpty().asSequence()
            .flatMap {outfit->
                val position=galaxy?.let {outfit.positionIn(it)}
                if(position==null || position.baseId!=0)emptySequence() else
                    outfit.activeShips?.values.orEmpty().asSequence().filter {
                        it.boats>0 && (it.motionCommander==0 || it.motionCommander==TacticalAuthority.commander(outfit,it,checkNotNull(snapshot.planetStocks)))
                    }.mapNotNull {it.tactical?.motion?.takeIf {m->m.grid==position.grid}}
            }
        val nowSeconds=session.gameMillis/1000
        val shipOrderDeadlines=snapshot.navigators.values.flatMap {listOfNotNull(it.posture?.order?.readyAt,
            it.fire?.pending?.firesAt,it.attack?.nextAt?.takeIf {at->at>nowSeconds})} +
            snapshot.planetStocks?.outfits?.values.orEmpty().flatMap {o->o.activeShips?.values.orEmpty().flatMap {
                listOfNotNull(it.posture?.order?.readyAt,it.support?.readyAt,it.shot?.firesAt,
                    it.attack?.order?.nextAt?.takeIf {at->at>nowSeconds})}}
        val groundDeadlines=snapshot.planetStocks?.outfits?.values.orEmpty().flatMap {o->o.activeGround?.values.orEmpty().mapNotNull {it.order?.readyAt}}
        val commands=snapshot.planetStocks?.tacticalCommands
        val commandDeadlines=commands?.orders.orEmpty().map {it.readyAt}+commands?.air.orEmpty().values.map {it.nextAt}+
            commands?.fortresses.orEmpty().values.filter {it.motion.velocity>0}.map {
                minOf(it.reportedAt+rules.speed,it.motion.arrivalAt?.takeIf {at->at>it.reportedAt} ?: Long.MAX_VALUE)}+
            commands?.missions.orEmpty().values.filter {!it.completed && it.mission!=0}.map {it.checkedAt+TacticalMissionRules.CHECK_INTERVAL_GAME_SECONDS}+
            snapshot.planetStocks?.outfits?.values.orEmpty().flatMap {o->o.activeShips?.values.orEmpty().mapNotNull {
                it.tactical?.retreat?.let {r->(if(r.membershipChecked)r.completesAt else r.startsAt).takeIf {at->at>nowSeconds}}}}
        val aiDeadlines=snapshot.planetStocks?.let {stocks->snapshot.navigators.mapNotNull {(account,p)->
            if(TacticalOfflineAi.eligible(session,account,p,stocks))maxOf(session.gameMillis/1000+rules.speed,
                stocks.tacticalCommands.aiNextAt[p.characterId] ?: 0) else null}}.orEmpty()
        val civicDeadlines=snapshot.planetStocks?.civic?.active.orEmpty().map {it.readyAt}+
            snapshot.planetStocks?.strategic?.suppressions.orEmpty().mapNotNull {it.readyAt.takeIf {at->at>nowSeconds}}
        // Offline navigation jobs: future completions only (a deferred, already-due job must not re-arm an immediate tick).
        val mailDeadlines=snapshot.planetStocks?.social?.proposals?.mails.orEmpty().filter {it.pending}.flatMap {mail->
            val approvalAt=mail.createdAt+ProposalActions.ABSENT_ORDER_SECONDS
            listOfNotNull(mail.expiresAt,approvalAt.takeIf {mail.order && it<mail.expiresAt})
        }.filter {it>nowSeconds}
        // A ready retreat blocked by position or destination is retried by ordinary ticks.
        val retreatDeadlines=snapshot.navigators.values.mapNotNull {it.retreat?.completesAt?.takeIf {at->at>nowSeconds}}
        // A restored warp can be scheduled before the registry attaches. Execution still checks abilities.
        val navigationDeadlines=snapshot.navigators.filter {(account,p)->p.generation==session.generation && !p.cpPaused &&
            session.participants[account]?.online==false}.values.flatMap {p->
            (p.dockReadyAt ?: p.warpReadyAt)?.let(::listOf) ?:
                (p.strategy?.jobs.orEmpty().map {it.completesAtGameMillis/1000} + listOfNotNull(p.fuelReadyAt.takeIf {p.strategy==null}))
        }.filter {it>nowSeconds}
        val pirateDeadlines=if(galaxy==null || session.ended!=null)emptyList() else snapshot.planetStocks?.let {stocks->
            val pirates=stocks.social.pirates
            val fleetDeadlines=pirates.fleets.values.filter {it.alive}.map {fleet->
                if(PirateActions.engaged(galaxy,stocks,snapshot.navigators.values,fleet.grid,session.eliminated.keys))
                    fleet.firedAt+PirateActions.FIRE_SECONDS
                else fleet.since+PirateActions.SPAWN_DAYS*Justice.DAY
            }
            val harmAt=pirates.harmedThrough.takeIf {it>0 && fleetDeadlines.isNotEmpty()}?.plus(Justice.DAY)
            (fleetDeadlines+listOfNotNull(pirates.nextSpawnAt,harmAt)).filter {it>nowSeconds}
        }.orEmpty()
        val trade=snapshot.planetStocks?.social?.trade
        val tradeDeadlines=(trade?.routes.orEmpty().values.map {minOf(it.until,it.paidThrough+Justice.DAY)}+
            trade?.convoys.orEmpty().values+trade?.pacts.orEmpty().values+trade?.passages.orEmpty().values)
            .filter {it>nowSeconds}
        val npcWarpDeadline=if(npcPolicy.enabled && npcPolicy.strategic && worldStateCommitter!=null && session.ended==null)
            snapshot.planetStocks?.outfits?.values.orEmpty().mapNotNull {it.strategy?.arrivesAt?.takeIf {at->at>nowSeconds}}.minOrNull()
            else null
        val productionState = snapshot.planetStocks?.social?.production
        val shipProductionDeadlines = (productionState?.orders.orEmpty().values.map { it.readyAt } +
            productionState?.built.orEmpty().values).filter { it > nowSeconds }
        val operationDeadline=snapshot.planetStocks?.strategic?.operations.orEmpty().asSequence()
            .filter {it.live}.mapNotNull {it.issuedAt}.map(OperationPlanRules::endGameSeconds)
            .filter {it>nowSeconds}.minOrNull()
        val exchangeDeadline=snapshot.planetStocks?.flagshipMarket?.offers.orEmpty().asSequence()
            .map {it.expiresAt}.filter {it>nowSeconds}.minOrNull()
        val justiceDeadline=snapshot.planetStocks?.social?.justice?.deadlines().orEmpty()
            .filter {it>nowSeconds}.minOrNull()
        val coupDeadline=snapshot.planetStocks?.social?.coup?.plots.orEmpty().values.asSequence()
            .filter {it.revolt>0 && it.capitalSince>0}.map {it.capitalSince+CoupActions.CAPITAL_DAYS*Justice.DAY}
            .filter {it>nowSeconds}.minOrNull()
        val deadline=((personal+ships).mapNotNull {it.nextProgressAt}.toList()+shipOrderDeadlines+groundDeadlines+commandDeadlines+aiDeadlines+civicDeadlines+navigationDeadlines+retreatDeadlines+shipProductionDeadlines+pirateDeadlines+mailDeadlines+tradeDeadlines+listOfNotNull(npcWarpDeadline,operationDeadline,exchangeDeadline,coupDeadline,justiceDeadline)+snapshot.planetStocks?.groundBattles.orEmpty().values.map {it+5*rules.speed}).minOrNull()
        tacticalTickAt.set(deadline?.let {
            val remaining=maxOf(0,it*1000-session.gameMillis)
            val currentElapsed=durableState?.elapsed ?: elapsed
            Math.addExact(origin,Math.addExact(currentElapsed-initialElapsed,(remaining+rules.speed-1)/rules.speed))
        })
        tickPulse.trySend(Unit)
    }
    private val worker = scope.launch {
        var state = published.get()
        val generation=(durableState?.session ?: simulation.exportState()).generation
        scheduleDeadline(state.copy(navigators=navigation?.snapshot(generation).orEmpty(),
            planetStocks=production?.snapshot(generation)))
        var restartAt: Long? = null
        var storageFailure: Exception? = null
        fun restart(): List<WorldEvent> {
            check(storageFailure == null) { "Session storage is unavailable" }
            val snapshot = simulation.snapshot()
            check(snapshot.ended != null)
            val generation = generationStore.advance(snapshot.generation)
            simulation.restart(generation); restartAt = null
            return listOf(WorldEvent.Restarted(generation))
        }
        fun reconcileTerritory() {
            if(storageFailed)return
            val session=durableState?.session ?: simulation.exportState()
            if(session.ended!=null)return
            val inventory=production?.snapshot(session.generation) ?: return
            val action=territory?.ending(inventory,session.countries,session.eliminated.keys) ?: return
            val events=if(durability!=null) {
                val next=transitionSession(rules,checkNotNull(durableState),action)
                check(!next.rejected) {"Derived territory result was rejected"}
                // The world is already committed. A crash before this force is recovered by the
                // same derivation on the first command; no new movement/join is accepted first.
                try {durability.commit(action,next)} catch(failure:Exception) {
                    storageFailure=failure;storageFailed=true;throw failure
                }
                durableState=next.state
                state=next.state.snapshot(rules)
                next.events
            } else simulation.updateCountryTerritory(action.systems,action.capitals,action.reductionEligible).also {events->
                if(events.any {it is WorldEvent.Ended})restartAt=Math.addExact(elapsed,rules.restartDelayRealMillis)
                state=state.copy(revision=Math.addExact(state.revision,1),session=simulation.snapshot())
            }
            state=state.copy(navigators=navigation?.snapshot(session.generation).orEmpty(),planetStocks=inventory)
            publish(state)
            events.forEach {event->try {onEvent(event)} catch(failure:Exception) {
                System.err.println("Session end delivery failed: ${failure.javaClass.simpleName}")
            }}
        }
        try { for (queued in queue) { try {
            try {reconcileTerritory()} catch(failure:Exception) {
                storageFailure=failure;storageFailed=true
            }
            val command = if(queued.advanceNow) WorldCommand.AdvanceTo(
                maxOf(durableState?.elapsed ?: elapsed,if(ticking)Math.addExact(initialElapsed,monotonicMillis()-origin)
                    else durableState?.elapsed ?: elapsed)) else queued.command
            if(command is WorldCommand.AdvanceTo && awaitIdentities && production!=null && production.identities==null)continue
            // Until the gateway has replayed an ended session's awards and carry-over, the next generation must not replace it.
            if((command is WorldCommand.RequestRestart || command==WorldCommand.Restart) && awaitIdentities &&
                production!=null && production.identities==null) {
                if(command is WorldCommand.RequestRestart)command.result.complete(false)
                continue
            }
            if (command is WorldCommand.Join && command.characterId != null) {
                val generation = (durableState?.session ?: simulation.exportState()).generation
                val deleted = production?.snapshot(generation)?.deletedCharacters?.get(command.account).orEmpty()
                if (command.characterId in deleted) {
                    command.result.complete(Admission.IDENTITY_CHANGED)
                    continue
                }
            }
            if(command is WorldCommand.ReadHomeIntelligence) {
                val session=durableState?.session ?: simulation.exportState()
                val viewer=navigation?.snapshot(session.generation)?.get(command.account)
                val inventory=production?.snapshot(session.generation)
                command.result.complete(if(storageFailed || session.generation!=command.generation ||
                    viewer?.characterId!=command.character || inventory==null)null
                else EspionageActions.homeReport(inventory,session,command.account,command.connection,viewer,command.base))
                continue
            }
            if (command is WorldCommand.DeleteGeneratedCharacter) {
                try {
                    val session = durableState?.session ?: simulation.exportState()
                    val world = galaxy
                    val committer = worldStateCommitter
                    val inventory = production?.snapshot(session.generation)
                    val players = navigation?.snapshot(session.generation)
                    val player = players?.get(command.account)
                    val participant = session.participants[command.account]
                    val result = when {
                        storageFailed || world == null || committer == null || inventory == null || players == null ->
                            CharacterDeletionResult.UNAVAILABLE
                        session.generation != command.generation || session.ended != null ->
                            CharacterDeletionResult.INELIGIBLE
                        command.character in inventory.deletedCharacters[command.account].orEmpty() ->
                            CharacterDeletionResult.DELETED
                        player?.characterId != command.character || participant == null || participant.original ||
                            participant.country != player.country -> CharacterDeletionResult.INELIGIBLE
                        participant.online -> CharacterDeletionResult.BUSY
                        else -> VoluntaryCharacterDeletion.eligibility(world, inventory, player, command.registeredRank,
                            CountryCatalogLoader.current()) ?: run {
                            val after = VoluntaryCharacterDeletion.remove(inventory, command.account, command.character)
                            val prepared = checkNotNull(production).prepareReplacement(inventory, after)
                            val remaining = players - command.account
                            committer.saveWorld(remaining, prepared)
                            checkNotNull(navigation).publishCommitted(players, remaining, session.generation)
                            production.publishCommitted(inventory, prepared)
                            profiles.remove(command.account)
                            state = published.get().copy(navigators = remaining, planetStocks = prepared)
                            publish(state)
                            CharacterDeletionResult.DELETED
                        }
                    }
                    command.result.complete(result)
                } catch (failure: Exception) {
                    if (failure is java.io.IOException) { storageFailed = true; storageFailure = failure }
                    command.result.completeExceptionally(failure)
                }
                continue
            }
            if(command is WorldCommand.Quiesce<*>) {
                @Suppress("UNCHECKED_CAST") val quiesce=command as WorldCommand.Quiesce<Any?>
                try {quiesce.result.complete(quiesce.action())} catch(failure:Exception) {quiesce.result.completeExceptionally(failure)}
                continue
            }
            if(command is WorldCommand.AdminEditBase) {
                try {
                    if(storageFailed || production==null || navigation==null || worldStateCommitter==null) {
                        command.result.complete(AdminBaseEditResult(AdminEditOutcome.UNAVAILABLE));continue
                    }
                    val session=durableState?.session ?: simulation.exportState()
                    val inventory=production.settle(session)
                    var result=AdminWorldEditing.evaluate(inventory,command.request)
                    if(result.outcome==AdminEditOutcome.CHANGED) {
                        val prepared=production.prepareReplacement(inventory,checkNotNull(result.stocks))
                        worldStateCommitter.saveWorld(navigation.snapshot(session.generation),prepared)
                        production.publishCommitted(inventory,prepared)
                        result=result.copy(stocks=prepared)
                    }
                    state=published.get().copy(planetStocks=production.snapshot(session.generation))
                    publish(state);command.result.complete(result)
                } catch(failure:Exception) {
                    if(failure is java.io.IOException){storageFailed=true;storageFailure=failure}
                    command.result.completeExceptionally(failure)
                }
                continue
            }
            if(command is WorldCommand.FormOutfit) {
                try {
                    check(!storageFailed) {"World storage is unavailable"}
                    val r=command.request;val i=r.identity
                    val session=durableState?.session ?: simulation.exportState()
                    val recovered=recoverNavigation(NavigationRequest(i.account,i.characterId,i.country,i.connection,i.generation,
                        politics=i.politics,administration=i.administration),session)
                    val inventory=checkNotNull(production).settle(session)
                    val before=recovered?.player
                    val base=r.base.takeIf {it>0} ?: before?.baseId ?: 0
                    val scope=inventory.outfits.values.filter {it.baseId==base}.map {it.id}.toSet()+
                        (if(r.phase==FormationPhase.DELETE)setOf(r.target) else emptySet())
                    var result=if(r.phase!=FormationPhase.CANCEL && logistics.blocksSupply(session,inventory,scope))
                        OutfitFormationResult(before,inventory,StrategyActionRejection.BUSY,base=base)
                    else formations.evaluate(checkNotNull(galaxy),r.copy(identity=i.copy(
                        navigators=checkNotNull(navigation).snapshot(session.generation))),session,before,inventory)
                    if(result.changed) {
                        if(worldStateCommitter==null)result=OutfitFormationResult(before,inventory,StrategyActionRejection.STORAGE,base=base)
                        else {
                            val after=checkNotNull(result.player)
                            val prepared=production.prepareReplacement(inventory,checkNotNull(result.stocks))
                            worldStateCommitter.saveWorld(checkNotNull(navigation).snapshot(session.generation)+(i.account to after),prepared)
                            navigation.publishCommitted(i.account,checkNotNull(before),after)
                            production.publishCommitted(inventory,prepared)
                            formations.complete(r)
                            result=result.copy(stocks=prepared)
                        }
                    }
                    state=published.get().copy(navigators=navigation?.snapshot(session.generation).orEmpty(),planetStocks=production.snapshot(session.generation))
                    publish(state);command.result.complete(result.copy(recovery=recovered))
                } catch(failure:Exception) {
                    if(failure is java.io.IOException){storageFailed=true;storageFailure=failure}
                    command.result.completeExceptionally(failure)
                }
                continue
            }
            if(command is WorldCommand.StrategyAction) {
                try {
                    check(!storageFailed) {"World storage is unavailable"}
                    val request=command.request
                    val session=durableState?.session ?: simulation.exportState()
                    val isFounding=request.command==CountryFounding.COMMAND
                    val useSnapshot=request.repairPreview || request.command==IndependentBaseClaim.COMMAND || isFounding
                    val recovered=if(useSnapshot)null else recoverNavigation(NavigationRequest(request.account,request.characterId,request.country,
                        request.connection,request.generation,politics=request.politics,administration=request.administration),session)
                    val inventory=checkNotNull(production).settle(session)
                    val players=checkNotNull(navigation).snapshot(session.generation)
                    val player=if(useSnapshot)players[request.account] else recovered?.player
                    var result=if(isFounding && worldStateCommitter==null)
                        StrategyActionResult(player,inventory,StrategyActionRejection.STORAGE)
                    else StrategyActions.evaluate(checkNotNull(galaxy),request.copy(
                        navigators=players),session,player,inventory,founding=founding)
                    val civicReadOrCancel=request.command in CivicActions.supported && request.value!=0
                    if(!civicReadOrCancel && result.rejection==null && request.outfit>0 && logistics.blocksSupply(session,inventory,setOf(request.outfit)))
                        result=StrategyActionResult(player,inventory,StrategyActionRejection.BUSY)
                    if(result.rejection==null && request.command==24 && request.card !in setOf(30,171) &&
                        logistics.blocksSupply(session,inventory,setOf(request.base)))
                        result=StrategyActionResult(recovered?.player,inventory,StrategyActionRejection.BUSY)
                    if(result.changed) {
                        if(worldStateCommitter==null)result=StrategyActionResult(player,inventory,StrategyActionRejection.STORAGE)
                        else {
                            val after=checkNotNull(result.player)
                            val prepared=production.prepareReplacement(inventory,checkNotNull(result.stocks))
                            val previous=checkNotNull(navigation).snapshot(session.generation)
                            require(result.navigators.all {(account,player)->previous[account]?.let {
                                it.generation==player.generation && it.characterId==player.characterId && it.country==player.country}==true})
                            val next=settleOfficeRecovery(session.gameMillis / 1000, inventory, prepared,
                                previous+result.navigators+(request.account to after))
                            val membership=if(isFounding)SessionAction.Defect(request.account,checkNotNull(after.country)) else null
                            val transition=if(membership!=null && durability!=null)
                                transitionSession(rules,checkNotNull(durableState),membership).also {
                                    check(!it.rejected) {"Founding membership was rejected"}
                                } else null
                            worldStateCommitter.saveWorld(next,prepared)
                            if(membership!=null) {
                                if(transition!=null) {
                                    try {checkNotNull(durability).commit(membership,transition)} catch(failure:Exception) {
                                        throw java.io.IOException("Founding membership must be recovered",failure)
                                    }
                                    durableState=transition.state
                                } else simulation.defect(membership.account,membership.country)
                            }
                            navigation.publishCommitted(previous,next,session.generation)
                            production.publishCommitted(inventory,prepared)
                            val formerMember = when (request.command) {
                                0, 1, 2 -> request.target
                                84, 85 -> request.characterId
                                else -> 0
                            }
                            val tacticalOfficeOutfits = if (formerMember == 0) emptySet() else
                                changedTacticalOfficeOutfits(inventory, prepared, formerMember)
                            result=result.copy(player=next.getValue(request.account),stocks=prepared,
                                navigators=result.navigators.mapValues { (account, _) -> next.getValue(account) },
                                tacticalOfficeOutfits = tacticalOfficeOutfits)
                            if(isFounding)reconcileTerritory()
                        }
                    }
                    state=(if(isFounding) durableState?.snapshot(rules) ?: state.copy(session=simulation.snapshot())
                        else published.get()).copy(navigators=navigation?.snapshot(session.generation).orEmpty(),
                        planetStocks=production.snapshot(session.generation))
                    publish(state);command.result.complete(result.copy(recovery=recovered))
                } catch(failure:Exception) {
                    if(failure is java.io.IOException){storageFailed=true;storageFailure=failure}
                    if(failure is java.io.IOException &&
                        command.request.command in setOf(IndependentBaseClaim.COMMAND,CountryFounding.COMMAND))
                        command.result.complete(StrategyActionResult(null,null,StrategyActionRejection.STORAGE))
                    else command.result.completeExceptionally(failure)
                }
                continue
            }
            if (command is WorldCommand.AssignStock) {
                try {
                    check(!storageFailed) { "World storage is unavailable" }
                    val request = command.request
                    val session = durableState?.session ?: simulation.exportState()
                    val recovered = recoverNavigation(NavigationRequest(request.account, request.characterId, request.country,
                        request.connection, request.generation, politics = request.politics, administration = request.administration), session)
                    val inventory = checkNotNull(production).settle(session)
                    val before = recovered?.player
                    val result = run assignment@{
                        fun reject(reason: LogisticsRejection) = StockAssignmentResult(before, inventory, reason)
                        if(formations.blocksBase(session,request.base))return@assignment reject(LogisticsRejection.BUSY)
                        if (before == null) return@assignment reject(LogisticsRejection.IDENTITY)
                        if (worldStateCommitter == null) return@assignment reject(LogisticsRejection.STORAGE)
                        val transfer = try { StockAssignment.transfer(request, inventory) }
                            catch (_: IllegalArgumentException) { return@assignment reject(LogisticsRejection.STOCK) }
                            catch (_: NoSuchElementException) { return@assignment reject(LogisticsRejection.OUTFIT) }
                        val prepare = LogisticsRequest(request.account, request.connection, request.characterId, request.country,
                            request.generation, request.outfit, LogisticsMode.ALLOCATION, LogisticsPhase.PREPARE)
                        val reservation = logistics.apply(prepare, session, before, production)
                        reservation.rejection?.let { return@assignment reject(it) }
                        val commit = prepare.copy(phase = LogisticsPhase.COMMIT, reservation = checkNotNull(reservation.reservation),
                            transfer = transfer, supplies = request.supplies)
                        val preview = logistics.apply(commit, session, before, production, persist = false)
                        if (preview.rejection != null) {
                            logistics.apply(commit.copy(phase = LogisticsPhase.CANCEL), session, before, production)
                            return@assignment reject(preview.rejection)
                        }
                        val next = checkNotNull(preview.stocks)
                        if (next == inventory) return@assignment StockAssignmentResult(before, inventory)
                        val payment = org.logh7.engine.strategy.CpPayment.charge(
                            org.logh7.engine.strategy.CpBalance(before.pcp.toLong(), before.mcp.toLong()),
                            StockAssignment.COST.toLong(), org.logh7.engine.strategy.CpPool.MCP)
                        if (payment !is org.logh7.engine.strategy.PaymentResult.Paid) return@assignment reject(LogisticsRejection.CP)
                        val after = before.paidWith(payment.balance)
                        val prepared = production.prepareReplacement(inventory, next)
                        worldStateCommitter.saveWorld(checkNotNull(navigation).snapshot(session.generation) + (request.account to after), prepared)
                        navigation.publishCommitted(request.account, before, after)
                        production.publishCommitted(inventory, prepared)
                        StockAssignmentResult(after, prepared, changed = true)
                    }
                    state = published.get().copy(navigators = navigation?.snapshot(session.generation).orEmpty(),
                        planetStocks = production.snapshot(session.generation))
                    publish(state)
                    command.result.complete(result.copy(recovery = recovered))
                } catch (failure: Exception) {
                    if (failure is java.io.IOException) { storageFailed = true; storageFailure = failure }
                    command.result.completeExceptionally(failure)
                }
                continue
            }
            if (command is WorldCommand.TransferGround) {
                try {
                    check(!storageFailed) { "World storage is unavailable" }
                    val request = command.request
                    val session = durableState?.session ?: simulation.exportState()
                    val recovered = recoverNavigation(NavigationRequest(request.account, request.characterId, request.country,
                        request.connection, request.generation, politics = request.politics, administration = request.administration), session)
                    val inventory = checkNotNull(production).settle(session)
                    var result = GroundTransfer.evaluate(request, session, recovered?.player, inventory)
                    if (result.rejection == null && logistics.blocksSupply(session, inventory, setOf(request.outfit)))
                        result = GroundTransferResult(recovered?.player, inventory, LogisticsRejection.BUSY)
                    if (result.changed) {
                        if (worldStateCommitter == null) result = GroundTransferResult(recovered?.player, inventory, LogisticsRejection.STORAGE)
                        else {
                            val before = checkNotNull(recovered?.player)
                            val after = checkNotNull(result.player)
                            val prepared = production.prepareReplacement(inventory, checkNotNull(result.stocks))
                            worldStateCommitter.saveWorld(checkNotNull(navigation).snapshot(session.generation) + (request.account to after), prepared)
                            navigation.publishCommitted(request.account, before, after)
                            production.publishCommitted(inventory, prepared)
                            result = result.copy(stocks = prepared)
                        }
                    }
                    state = published.get().copy(navigators = navigation?.snapshot(session.generation).orEmpty(),
                        planetStocks = production.snapshot(session.generation))
                    publish(state)
                    command.result.complete(result.copy(recovery = recovered))
                } catch (failure: Exception) {
                    if (failure is java.io.IOException) { storageFailed = true; storageFailure = failure }
                    command.result.completeExceptionally(failure)
                }
                continue
            }
            if (command is WorldCommand.SupplementOutfit) {
                try {
                    check(!storageFailed) { "World storage is unavailable" }
                    val request = command.request
                    val session = durableState?.session ?: simulation.exportState()
                    val recovered = recoverNavigation(NavigationRequest(request.account, request.characterId, request.country,
                        request.connection, request.generation, politics = request.politics, administration = request.administration), session)
                    val inventory = checkNotNull(production).settle(session)
                    var result = Supplement.evaluate(request, session, recovered?.player, inventory)
                    if (result.rejection == null && logistics.blocksSupply(session, inventory, setOf(request.outfit)))
                        result = SupplementResult(recovered?.player, inventory, LogisticsRejection.BUSY)
                    if (result.changed) {
                        if (worldStateCommitter == null) result = SupplementResult(recovered?.player, inventory, LogisticsRejection.STORAGE)
                        else {
                            val before = checkNotNull(recovered?.player)
                            val after = checkNotNull(result.player)
                            val prepared = production.prepareReplacement(inventory, checkNotNull(result.stocks))
                            worldStateCommitter.saveWorld(checkNotNull(navigation).snapshot(session.generation) + (request.account to after), prepared)
                            navigation.publishCommitted(request.account, before, after)
                            production.publishCommitted(inventory, prepared)
                            result = result.copy(stocks = prepared)
                        }
                    }
                    state = published.get().copy(navigators = navigation?.snapshot(session.generation).orEmpty(),
                        planetStocks = production.snapshot(session.generation))
                    publish(state)
                    command.result.complete(result.copy(recovery = recovered))
                } catch (failure: Exception) {
                    if (failure is java.io.IOException) { storageFailed = true; storageFailure = failure }
                    command.result.completeExceptionally(failure)
                }
                continue
            }
            if (command is WorldCommand.SupplyOutfit) {
                try {
                    check(!storageFailed) { "World storage is unavailable" }
                    val request = command.request
                    val session = durableState?.session ?: simulation.exportState()
                    val recovered = recoverNavigation(NavigationRequest(request.account, request.characterId, request.country,
                        request.connection, request.generation, politics = request.politics, administration = request.administration), session)
                    val inventory = checkNotNull(production).settle(session)
                    var result = CompletenessSupply.evaluate(request, session, recovered?.player, inventory)
                    if (result.rejection == null && logistics.blocksSupply(session, inventory, setOf(result.source, request.to)))
                        result = CompletenessSupplyResult(recovered?.player, inventory, LogisticsRejection.BUSY)
                    if (result.changed) {
                        if (worldStateCommitter == null) result = CompletenessSupplyResult(recovered?.player, inventory, LogisticsRejection.STORAGE)
                        else {
                            val before = checkNotNull(recovered?.player)
                            val after = checkNotNull(result.player)
                            val prepared = production.prepareReplacement(inventory, checkNotNull(result.stocks))
                            worldStateCommitter.saveWorld(checkNotNull(navigation).snapshot(session.generation) + (request.account to after), prepared)
                            navigation.publishCommitted(request.account, before, after)
                            production.publishCommitted(inventory, prepared)
                            result = result.copy(stocks = prepared)
                        }
                    }
                    state = published.get().copy(navigators = navigation?.snapshot(session.generation).orEmpty(),
                        planetStocks = production.snapshot(session.generation))
                    publish(state)
                    command.result.complete(result.copy(recovery = recovered))
                } catch (failure: Exception) {
                    if (failure is java.io.IOException) { storageFailed = true; storageFailure = failure }
                    command.result.completeExceptionally(failure)
                }
                continue
            }
            if (command is WorldCommand.Reorganize) {
                try {
                    check(!storageFailed) { "World storage is unavailable" }
                    val request = command.request
                    val session = durableState?.session ?: simulation.exportState()
                    val recovered = recoverNavigation(NavigationRequest(request.account, request.characterId, request.country,
                        request.connection, request.generation, politics = request.politics, administration = request.administration), session)
                    val inventory = checkNotNull(production).settle(session)
                    val before = recovered?.player
                    val result = run native@{
                        fun reject(reason: LogisticsRejection) = ReorganizationResult(before, inventory, reason)
                        if (request.mode !in 0..1 || request.mode == 0 && request.troops.isNotEmpty())
                            return@native reject(LogisticsRejection.MODE)
                        if (before == null) return@native reject(LogisticsRejection.IDENTITY)
                        if (worldStateCommitter == null) return@native reject(LogisticsRejection.STORAGE)
                        val transfer = try { Reorganization.transfer(request, inventory) }
                            catch (_: IllegalArgumentException) { return@native reject(LogisticsRejection.STOCK) }
                            catch (_: NoSuchElementException) { return@native reject(LogisticsRejection.OUTFIT) }
                        val prepare = LogisticsRequest(request.account, request.connection, request.characterId, request.country,
                            request.generation, request.outfit, LogisticsMode.REORGANIZATION, LogisticsPhase.PREPARE)
                        val reservation = logistics.apply(prepare, session, before, production)
                        reservation.rejection?.let { return@native reject(it) }
                        if (request.mode == 0) {
                            try {
                                val capacity=Reorganization.capacity(inventory,request.outfit,transfer)
                                val rejection=if(capacity.transportRoleOverflow)LogisticsRejection.STOCK else null
                                return@native ReorganizationResult(before,inventory,rejection,capacity=capacity)
                            } catch (_: IllegalArgumentException) { return@native reject(LogisticsRejection.STOCK) }
                            finally {
                                logistics.apply(prepare.copy(phase=LogisticsPhase.CANCEL,
                                    reservation=checkNotNull(reservation.reservation)),session,before,production)
                            }
                        }
                        val commit = prepare.copy(phase = LogisticsPhase.COMMIT, reservation = checkNotNull(reservation.reservation), transfer = transfer)
                        val preview = logistics.apply(commit, session, before, production, persist = false)
                        if (preview.rejection != null) {
                            logistics.apply(commit.copy(phase = LogisticsPhase.CANCEL), session, before, production)
                            return@native reject(preview.rejection)
                        }
                        val next = checkNotNull(preview.stocks)
                        if (next == inventory) return@native ReorganizationResult(before, inventory)
                        val payment = org.logh7.engine.strategy.CpPayment.charge(
                            org.logh7.engine.strategy.CpBalance(before.pcp.toLong(), before.mcp.toLong()),
                            Reorganization.COST.toLong(), org.logh7.engine.strategy.CpPool.MCP)
                        if (payment !is org.logh7.engine.strategy.PaymentResult.Paid) return@native reject(LogisticsRejection.CP)
                        val after = before.paidWith(payment.balance)
                        val prepared = production.prepareReplacement(inventory, next)
                        worldStateCommitter.saveWorld(checkNotNull(navigation).snapshot(session.generation) + (request.account to after), prepared)
                        navigation.publishCommitted(request.account, before, after)
                        production.publishCommitted(inventory, prepared)
                        ReorganizationResult(after, prepared, changed = true)
                    }
                    state = published.get().copy(navigators = navigation?.snapshot(session.generation).orEmpty(),
                        planetStocks = production.snapshot(session.generation))
                    publish(state)
                    command.result.complete(result.copy(recovery = recovered))
                } catch (failure: Exception) {
                    if (failure is java.io.IOException) { storageFailed = true; storageFailure = failure }
                    command.result.completeExceptionally(failure)
                }
                continue
            }
            if (command is WorldCommand.AppointGarrison) {
                try {
                    check(!storageFailed) { "World storage is unavailable" }
                    val request = command.request
                    val session = durableState?.session ?: simulation.exportState()
                    val recovered = recoverNavigation(NavigationRequest(request.account, request.characterId, request.country,
                        request.connection, request.generation, politics = request.politics, administration = request.administration), session)
                    val inventory = checkNotNull(production) { "World production is disabled" }.settle(session)
                    val previous = navigation?.snapshot(session.generation).orEmpty()
                    val target = previous.values.singleOrNull { it.characterId == request.target }
                    val resolved = if (target == null) request else request.copy(targetCountry = target.country)
                    var result = GarrisonAppointment.evaluate(checkNotNull(galaxy), resolved, session, recovered?.player, inventory)
                    if (result.changed) {
                        if (worldStateCommitter == null) result = GarrisonAppointmentResult(recovered?.player, inventory, AppointmentRejection.STORAGE)
                        else {
                            val after = checkNotNull(result.player)
                            val prepared = production.prepareReplacement(inventory, checkNotNull(result.stocks))
                            checkNotNull(navigation)
                            val next = settleOfficeRecovery(session.gameMillis / 1000, inventory, prepared, previous + (request.account to after))
                            worldStateCommitter.saveWorld(next, prepared)
                            navigation.publishCommitted(previous, next, session.generation)
                            production.publishCommitted(inventory, prepared)
                            result = result.copy(player = next.getValue(request.account), stocks = prepared)
                        }
                    }
                    state = published.get().copy(navigators = navigation?.snapshot(session.generation).orEmpty(),
                        planetStocks = production.snapshot(session.generation))
                    publish(state)
                    command.result.complete(result.copy(recovery = recovered,targetPlayer=navigation?.snapshot(session.generation)?.values?.singleOrNull { it.characterId==request.target }))
                } catch (failure: Exception) {
                    if (failure is java.io.IOException) { storageFailed = true; storageFailure = failure }
                    command.result.completeExceptionally(failure)
                }
                continue
            }
            if (command is WorldCommand.DismissOffice) {
                try {
                    check(!storageFailed) { "World storage is unavailable" }
                    val request = command.request
                    val session = durableState?.session ?: simulation.exportState()
                    val recovered = recoverNavigation(NavigationRequest(request.account, request.characterId, request.country,
                        request.connection, request.generation, politics = request.politics, administration = request.administration), session)
                    val inventory = checkNotNull(production) { "World production is disabled" }.settle(session)
                    var result = OfficeDismissal.evaluate(checkNotNull(galaxy), request, session, recovered?.player, inventory)
                    if (result.changed) {
                        if (worldStateCommitter == null) result = OfficeDismissalResult(recovered?.player, inventory, DismissalRejection.STORAGE)
                        else {
                            val after = checkNotNull(result.player)
                            val prepared = production.prepareReplacement(inventory, checkNotNull(result.stocks))
                            val previous = checkNotNull(navigation).snapshot(session.generation)
                            val next = settleOfficeRecovery(session.gameMillis / 1000, inventory, prepared, previous + (request.account to after))
                            worldStateCommitter.saveWorld(next, prepared)
                            navigation.publishCommitted(previous, next, session.generation)
                            production.publishCommitted(inventory, prepared)
                            result = result.copy(player = next.getValue(request.account), stocks = prepared)
                        }
                    }
                    state = published.get().copy(navigators = navigation?.snapshot(session.generation).orEmpty(),
                        planetStocks = production.snapshot(session.generation))
                    publish(state)
                    command.result.complete(result.copy(recovery = recovered,targetPlayer=navigation?.snapshot(session.generation)?.values?.singleOrNull { it.characterId==request.target }))
                } catch (failure: Exception) {
                    if (failure is java.io.IOException) { storageFailed = true; storageFailure = failure }
                    command.result.completeExceptionally(failure)
                }
                continue
            }
            if (command is WorldCommand.ResignOffice) {
                try {
                    check(!storageFailed) { "World storage is unavailable" }
                    val request=command.request
                    val session=durableState?.session ?: simulation.exportState()
                    val recovered=recoverNavigation(NavigationRequest(request.account,request.characterId,request.country,
                        request.connection,request.generation,politics=request.politics,administration=request.administration),session)
                    val inventory=checkNotNull(production) { "World production is disabled" }.settle(session)
                    var result=OfficeResignation.evaluate(checkNotNull(galaxy),request,session,recovered?.player,inventory)
                    if(result.changed) {
                        if(worldStateCommitter==null) result=OfficeResignationResult(recovered?.player,inventory,ResignationRejection.STORAGE)
                        else {
                            val after=checkNotNull(result.player)
                            val prepared=production.prepareReplacement(inventory,checkNotNull(result.stocks))
                            val previous=checkNotNull(navigation).snapshot(session.generation)
                            val next=settleOfficeRecovery(session.gameMillis / 1000,inventory,prepared,previous+(request.account to after))
                            worldStateCommitter.saveWorld(next,prepared)
                            navigation.publishCommitted(previous,next,session.generation)
                            production.publishCommitted(inventory,prepared)
                            result=result.copy(player=next.getValue(request.account),stocks=prepared)
                        }
                    }
                    state=published.get().copy(navigators=navigation?.snapshot(session.generation).orEmpty(),planetStocks=production.snapshot(session.generation))
                    publish(state);command.result.complete(result.copy(recovery=recovered))
                } catch(failure:Exception) {
                    if(failure is java.io.IOException) {storageFailed=true;storageFailure=failure}
                    command.result.completeExceptionally(failure)
                }
                continue
            }
            if(command is WorldCommand.Social) {
                try {
                    check(!storageFailed) {"World storage is unavailable"}
                    val request=command.request
                    val r=if(request.identity.command in ProposalActions.commands)
                        request.copy(identity=request.identity.copy(identities=production?.identities?.invoke().orEmpty()
                            .ifEmpty {request.identity.identities})) else request
                    val i=r.identity;val session=durableState?.session ?: simulation.exportState()
                    val tradeQuote=TradeActions.quotes(i.command,i.value) && r.phase==TradeActions.QUOTE_PHASE
                    val productionQuote=i.command in ProductionActions.commands && r.phase==ProductionActions.QUOTE_PHASE
                    val strikeQuote=i.command==OrbitalStrikeActions.STRIKE && r.phase==OrbitalStrikeActions.QUOTE_PHASE
                    if(tradeQuote || productionQuote || strikeQuote) {
                        val inventory=production?.snapshot(session.generation)
                        val navigators=navigation?.snapshot(session.generation).orEmpty()
                        val player=navigators[i.account]
                        command.result.complete(if(inventory==null)SocialResult(player,null,SocialRejection.SESSION)
                            else SocialActions.evaluate(checkNotNull(galaxy),r,session,player,inventory,
                                if(strikeQuote)navigators.values else emptyList()))
                        continue
                    }
                    val recovered=recoverNavigation(NavigationRequest(i.account,i.characterId,i.country,i.connection,i.generation,
                        politics=i.politics,administration=i.administration),session)
                    val inventory=checkNotNull(production).settle(session)
                    val accounts=navigation?.snapshot(session.generation).orEmpty().let {s->recovered?.player?.let {s+(i.account to it)} ?: s}
                    var result=SocialActions.evaluate(checkNotNull(galaxy),r,session,recovered?.player,inventory,
                        navigation?.snapshot(session.generation)?.values.orEmpty(),accounts,
                        assignmentBlocked = { stocks, payload -> assignmentBlocked(session, stocks, payload) })
                    // Keep the startup membership fence on live defection too, until the remaining world APIs migrate.
                    if(result.defected?.value?.let {it !in 2..3}==true)
                        result=SocialResult(recovered?.player,inventory,SocialRejection.CARD)
                    val cancelledDocking = mutableListOf<Navigator>()
                    if(result.changed) {
                        if(worldStateCommitter==null)result=SocialResult(recovered?.player,inventory,SocialRejection.STORAGE)
                        else {
                            val after=checkNotNull(result.player)
                            val prepared=production.prepareReplacement(inventory,checkNotNull(result.stocks))
                            val previous=checkNotNull(navigation).snapshot(session.generation)
                            require(result.navigators.all {(account,player)->account!=i.account && previous[account]?.let {
                                it.generation==player.generation && it.characterId==player.characterId}==true})
                            val recoveredPlayers=settleOfficeRecovery(session.gameMillis / 1000,inventory,prepared,
                                previous+result.navigators+(i.account to after))
                            val next=if(inventory.social.coup!=prepared.social.coup)recoveredPlayers.mapValues {(_,player)->
                                val after = navigation.clearLostDockReservation(player, inventory, prepared)
                                val updated = navigation.clearInvalidReturnBase(after,prepared)
                                if (after != player) cancelledDocking += updated
                                updated
                            } else recoveredPlayers
                            val coupOffices = changedCoupOffices(inventory, prepared)
                            val refreshed = next.filter { (account, player) ->
                                account != i.account && (account in result.navigators || player.characterId in coupOffices ||
                                    player.returnBase != recoveredPlayers.getValue(account).returnBase)
                            }
                            worldStateCommitter.saveWorld(next,prepared)
                            navigation.publishCommitted(previous,next,session.generation)
                            production.publishCommitted(inventory,prepared)
                            result=result.copy(player=next.getValue(i.account),stocks=prepared,
                                navigators=refreshed)
                            // U-25 defection: the session record follows the committed world (user decision 2026-11-01).
                            if(result.defected!=null) {
                                val action=SessionAction.Defect(i.account,result.defected)
                                if(durability!=null) {
                                    val next=transitionSession(rules,checkNotNull(durableState),action)
                                    check(!next.rejected) {"Defection was rejected by the session"}
                                    durability.commit(action,next);durableState=next.state
                                } else simulation.defect(action.account,action.country)
                                result = result.copy(tacticalOfficeOutfits =
                                    changedTacticalOfficeOutfits(inventory, prepared, i.characterId))
                            } else if (i.command == Justice.ARREST && result.outcome == JusticeActions.Outcome.ARRESTED.ordinal) {
                                result = result.copy(tacticalOfficeOutfits =
                                    changedTacticalOfficeOutfits(inventory, prepared, i.target))
                            }
                        }
                    }
                    state=published.get().copy(navigators=navigation?.snapshot(session.generation).orEmpty(),planetStocks=production.snapshot(session.generation))
                    publish(state)
                    publishCoupDockCancellations(cancelledDocking)
                    if (result.changed && i.command in ProposalActions.commands)
                        publishTacticalOfficeRefresh(inventory, checkNotNull(result.stocks))
                    command.result.complete(result.copy(recovery=recovered))
                } catch(failure:Exception) {
                    if(failure is java.io.IOException){storageFailed=true;storageFailure=failure}
                    command.result.completeExceptionally(failure)
                }
                continue
            }
            if(command is WorldCommand.Budget) {
                try {
                    check(!storageFailed) {"World storage is unavailable"}
                    val r=command.request;val i=r.identity;val session=durableState?.session ?: simulation.exportState()
                    val recovered=recoverNavigation(NavigationRequest(i.account,i.characterId,i.country,i.connection,i.generation,
                        politics=i.politics,administration=i.administration),session)
                    val inventory=checkNotNull(production).settle(session)
                    var result=BudgetActions.evaluate(checkNotNull(galaxy),r,session,recovered?.player,inventory,production.defaultRemittanceRate)
                    if(result.changed) {
                        if(worldStateCommitter==null)result=BudgetResult(recovered?.player,inventory,BudgetRejection.STORAGE)
                        else {
                            val after=checkNotNull(result.player);val before=checkNotNull(recovered?.player)
                            val prepared=production.prepareReplacement(inventory,checkNotNull(result.stocks))
                            worldStateCommitter.saveWorld(checkNotNull(navigation).snapshot(session.generation)+(i.account to after),prepared)
                            navigation.publishCommitted(i.account,before,after);production.publishCommitted(inventory,prepared)
                            result=result.copy(stocks=prepared)
                        }
                    }
                    state=published.get().copy(navigators=navigation?.snapshot(session.generation).orEmpty(),planetStocks=production.snapshot(session.generation))
                    publish(state);command.result.complete(result.copy(recovery=recovered))
                } catch(failure:Exception) {
                    if(failure is java.io.IOException){storageFailed=true;storageFailure=failure}
                    command.result.completeExceptionally(failure)
                }
                continue
            }
            if (command is WorldCommand.Tax) {
                try {
                    check(!storageFailed) { "World storage is unavailable" }
                    val request = command.request
                    val session = durableState?.session ?: simulation.exportState()
                    val recovered = recoverNavigation(NavigationRequest(request.account, request.characterId, request.country,
                        request.connection, request.generation, politics = request.politics, administration = request.administration), session)
                    val inventory = checkNotNull(production) { "World production is disabled" }.settle(session)
                    var result = PlanetTax.evaluate(checkNotNull(galaxy), request, session, recovered?.player, inventory)
                    if (result.changed) {
                        if (worldStateCommitter == null) result = TaxResult(recovered?.player, inventory, TaxRejection.STORAGE)
                        else {
                            val before = checkNotNull(recovered?.player)
                            val after = checkNotNull(result.player)
                            val prepared = production.prepareReplacement(inventory, checkNotNull(result.stocks))
                            worldStateCommitter.saveWorld(checkNotNull(navigation).snapshot(session.generation) + (request.account to after), prepared)
                            navigation.publishCommitted(request.account, before, after)
                            production.publishCommitted(inventory, prepared)
                            result = result.copy(stocks = prepared)
                        }
                    }
                    state = published.get().copy(navigators = navigation?.snapshot(session.generation).orEmpty(),
                        planetStocks = production.snapshot(session.generation))
                    publish(state)
                    command.result.complete(result.copy(recovery = recovered))
                } catch (failure: Exception) {
                    if (failure is java.io.IOException) { storageFailed = true; storageFailure = failure }
                    command.result.completeExceptionally(failure)
                }
                continue
            }
            if (command is WorldCommand.Logistics) {
                try {
                    check(!storageFailed) { "World storage is unavailable" }
                    val session = durableState?.session ?: simulation.exportState()
                    val inventory=checkNotNull(production) { "World production is disabled" }
                    val base=inventory.snapshot(session.generation)?.outfits?.get(command.request.outfitId)?.baseId ?: 0
                    val result = if(command.request.mode==LogisticsMode.ALLOCATION && command.request.phase!=LogisticsPhase.CANCEL &&
                        formations.blocksBase(session,base))LogisticsResult(rejection=LogisticsRejection.BUSY)
                    else logistics.apply(command.request, session,
                        navigation?.snapshot(session.generation)?.get(command.request.account),
                        inventory)
                    state = published.get().copy(planetStocks = inventory.snapshot(session.generation))
                    publish(state)
                    command.result.complete(result)
                } catch (failure: Exception) {
                    if (failure is java.io.IOException) { storageFailed = true; storageFailure = failure }
                    command.result.completeExceptionally(failure)
                }
                continue
            }
            if (command is WorldCommand.Stock) {
                try {
                    check(!storageFailed) { "World storage is unavailable" }
                    val session = durableState?.session ?: simulation.exportState()
                    require(session.generation == command.generation) { "Inventory query belongs to a stale session" }
                    val result = checkNotNull(production) { "World production is disabled" }.settle(session)
                    // The first stock query after boot can publish the recovered session result.
                    state = published.get().copy(navigators = navigation?.snapshot(session.generation).orEmpty(), planetStocks = result)
                    publish(state)
                    command.result.complete(result)
                } catch (failure: Exception) {
                    if (failure is java.io.IOException) { storageFailed = true; storageFailure = failure }
                    command.result.completeExceptionally(failure)
                }
                continue
            }
            if (command is WorldCommand.Navigate) {
                try {
                    check(!storageFailed) { "World storage is unavailable" }
                    var session = durableState?.session ?: simulation.exportState()
                    val ownership = production?.settle(session)
                    settleCombat(session,published.get()) {reconcileTerritory()}
                    session=durableState?.session ?: simulation.exportState()
                    settlePersonalRetreatsForRequest(command.request, session)
                    val result = if (navigation != null && production != null && ownership != null && galaxy != null)
                        TacticalCommandOperations.guard(command.request,session,navigation,checkNotNull(production.snapshot(session.generation))) ?:
                        TacticalGroundOperations.guard(command.request,session,navigation,checkNotNull(production.snapshot(session.generation))) ?:
                        TacticalPostureOperations.guard(command.request,session,navigation,
                            checkNotNull(production.snapshot(session.generation))) ?: if(command.request.tacticalCommand!=null)
                            TacticalCommandOperations.accept(command.request,session,galaxy,navigation,production,
                                checkNotNull(production.snapshot(session.generation)),worldStateCommitter,rules.speed)
                        else if(command.request.tacticalGround!=null)
                            TacticalGroundOperations.accept(command.request,session,galaxy,navigation,production,
                                checkNotNull(production.snapshot(session.generation)),worldStateCommitter,rules.speed)
                        else if(command.request.tacticalPosture!=null)
                            TacticalPostureOperations.accept(command.request,session,galaxy,navigation,production,
                                checkNotNull(production.snapshot(session.generation)),worldStateCommitter,rules.speed)
                        else if(command.request.tacticalRetreat?.any {it in 1..999999}==true)
                            TacticalFleetRetreat.accept(command.request,session,galaxy,navigation,production,
                                checkNotNull(production.snapshot(session.generation)),worldStateCommitter,rules.speed)
                        else if (command.request.tacticalStop!=null)
                            TacticalSupportOperations.stop(command.request,session,galaxy,navigation,production,
                                checkNotNull(production.snapshot(session.generation)),worldStateCommitter)
                        else if(command.request.tacticalMove!=null)
                            TacticalFleetMotion.move(command.request,session,galaxy,navigation,production,
                                checkNotNull(production.snapshot(session.generation)),worldStateCommitter,rules.speed)
                        else if (command.request.tacticalSupport != null)
                            TacticalSupportOperations.accept(command.request,session,galaxy,navigation,production,
                                checkNotNull(production.snapshot(session.generation)),worldStateCommitter,rules.speed)
                        else if(command.request.tacticalAttack?.units?.any {it in 1..999999}==true)
                            TacticalFleetAttack.accept(command.request,session,galaxy,navigation,production,
                                checkNotNull(production.snapshot(session.generation)),worldStateCommitter,rules.speed)
                        else if (command.request.tacticalAttack != null)
                            TacticalCombat.attack(command.request,session,galaxy,navigation,
                                checkNotNull(production.snapshot(session.generation)),worldStateCommitter,rules.speed)
                        else if(command.request.tacticalShoot?.units?.any {it in 1..999999}==true)
                            TacticalFleetShoot.accept(command.request,session,galaxy,navigation,production,
                                checkNotNull(production.snapshot(session.generation)),worldStateCommitter,rules.speed)
                        else if (command.request.tacticalShoot != null)
                            TacticalCombat.accept(command.request,session,galaxy,navigation,
                                checkNotNull(production.snapshot(session.generation)),worldStateCommitter,rules.speed)
                        else FleetNavigation.apply(command.request, session, galaxy, navigation, production,
                            checkNotNull(production.snapshot(session.generation)), worldStateCommitter,profiles[command.request.account]) { outfit ->
                            logistics.blocksMovement(session,outfit,production.snapshot(session.generation))
                        } else NavigationResult(null, rejection = NavigationRejection.DISABLED)
                    // Revalidate local duties immediately after committed movement, including spot
                    // departures. A failed invalidation blocks later commands; restart sees the saved departure.
                    production?.settle(session)
                    state = published.get().copy(navigators = navigation?.snapshot(session.generation).orEmpty(),
                        planetStocks = production?.snapshot(session.generation))
                    publish(state)
                    publishSupport(result.supportNotifications)
                    publishTacticalCommands(result.commandNotifications)
                    result.player?.let {player ->
                        val recipients=session.participants.filter {(_,member)->member.online && member.connection!=command.request.connection}
                            .mapNotNull {(account,member)->state.navigators[account]?.takeIf {
                                it.grid==player.grid && it.baseId==0 && it.cpPaused}?.let {it.characterId to checkNotNull(member.connection)}}.toMap()
                        val formation=result.tacticalMotions.takeIf {it.values.any {m->m.rotation!=null}}.orEmpty()
                        val stopped=command.request.tacticalStop!=null
                        val deliveries=if(formation.isEmpty())result.tacticalMotions.filterKeys {stopped || it in 1..999999}
                            else formation.entries.take(1).associate {it.key to it.value}
                        for((id,motion) in deliveries) {
                            val event=TacticalMovement(session.generation,id,player.grid,session.gameMillis/1000,motion,recipients,
                                character=player.characterId,stopped=stopped,formation=formation)
                            for(observer in movementObservers)try {observer(event)}
                            catch(failure:Exception){System.err.println("Tactical movement delivery failed: ${failure.javaClass.simpleName}")}
                        }
                    }
                    command.result.complete(result)
                } catch (failure: Exception) {
                    if (failure is java.io.IOException) { storageFailed = true; storageFailure = failure }
                    command.result.completeExceptionally(failure)
                }
                continue
            }
            queued.submittedNanos?.let { submitted ->
                val dequeued = metricNanos()
                duration(ActorTiming.QUEUE_AGE, submitted, dequeued)
                if (queued.backpressured) duration(ActorTiming.BACKPRESSURED_QUEUE_AGE, submitted, dequeued)
                queued.scheduledTickNanos?.let { duration(ActorTiming.TICK_DEQUEUE_LAG, it, dequeued) }
            }
            if (durability != null) {
                try {
                    storageFailure?.let { throw java.io.IOException("Session storage is unavailable; restart and verify the journal", it) }
                    val before = checkNotNull(durableState)
                    val action = command.sessionAction(command is WorldCommand.Join && replacingCharacter(command, before.session))
                    val next = transitionSession(rules, before, action)
                    durability.commit(action, next)
                    durableState = next.state
                    val offlineArrivals = if (command is WorldCommand.AdvanceTo) {
                        production?.settle(next.state.session)
                        settleCombat(next.state.session,next.state.snapshot(rules)) {reconcileTerritory()}
                        val current=checkNotNull(durableState).session
                        settlePersonalRetreats(current)
                        settleOfflineNavigation(current)
                    } else OfflineArrivals()
                    val current=checkNotNull(durableState)
                    publish(current.snapshot(rules).copy(navigators = navigation?.snapshot(current.session.generation).orEmpty(),
                        planetStocks = production?.snapshot(current.session.generation)))
                    publishOfflineArrivals(offlineArrivals)
                    if (command is WorldCommand.Join) {
                        if (next.rejected) command.result.completeExceptionally(IllegalArgumentException("Invalid join"))
                        else {
                            if (next.admission == Admission.ACCEPTED) command.profile?.let { profiles[command.account] = it }
                            command.result.complete(checkNotNull(next.admission))
                        }
                    }
                    if (command is WorldCommand.RequestRestart) command.result.complete(!next.rejected)
                    next.events.forEach(onEvent)
                } catch (failure: Exception) {
                    storageFailure = failure
                    storageFailed = true
                    if (command is WorldCommand.Join) command.result.completeExceptionally(failure)
                    if (command is WorldCommand.RequestRestart) command.result.complete(false)
                }
                continue
            }
            var admission: Admission? = null
            var restartResult: Boolean? = null
            var offlineArrivals = OfflineArrivals()
            val events = try { when (command) {
                WorldCommand.Probe -> emptyList()
                is WorldCommand.AdvanceTo -> {
                    require(command.elapsedRealMillis >= elapsed)
                    val events = if (restartAt?.let { command.elapsedRealMillis >= it } == true) restart()
                        else simulation.advance(command.elapsedRealMillis - elapsed)
                    elapsed = command.elapsedRealMillis
                    if (!storageFailed) production?.settle(simulation.exportState())
                    settleCombat(simulation.exportState(),published.get().copy(session=simulation.snapshot())) {reconcileTerritory()}
                    settlePersonalRetreats(simulation.exportState())
                    if (!storageFailed) offlineArrivals = settleOfflineNavigation(simulation.exportState())
                    if (events.any { it is WorldEvent.Ended }) restartAt = elapsed + rules.restartDelayRealMillis
                    events
                }
                is WorldCommand.Join -> {
                    val session = simulation.exportState()
                    admission = if (command.generation != null && command.generation != session.generation) Admission.STALE_SESSION
                        else simulation.join(command.account, command.country, command.original, command.connection, replacingCharacter(command, session))
                    if (admission == Admission.ACCEPTED) command.profile?.let { profiles[command.account] = it }
                    emptyList()
                }
                is WorldCommand.Disconnect -> { simulation.disconnect(command.account, command.connection); emptyList() }
                is WorldCommand.Exclude -> { simulation.exclude(command.account); emptyList() }
                is WorldCommand.OpenBattle -> { simulation.openBattle(command.id); emptyList() }
                is WorldCommand.CloseBattle -> { simulation.closeBattle(command.id); emptyList() }
                is WorldCommand.Territory -> simulation.updateTerritory(command.systems, command.capturedCapitals).also {
                    if (it.isNotEmpty()) restartAt = elapsed + rules.restartDelayRealMillis
                }
                WorldCommand.Restart -> restart()
                is WorldCommand.RequestRestart -> restart().also { restartResult = true }
                is WorldCommand.Navigate -> error("Navigation is handled before session commands")
                is WorldCommand.Stock -> error("Production is handled before session commands")
                is WorldCommand.Logistics -> error("Logistics is handled before session commands")
                is WorldCommand.AppointGarrison -> error("Appointment is handled before session commands")
                is WorldCommand.DismissOffice -> error("Dismissal is handled before session commands")
                is WorldCommand.ResignOffice -> error("Resignation is handled before session commands")
                is WorldCommand.Tax -> error("Tax is handled before session commands")
                is WorldCommand.Budget -> error("Budget is handled before session commands")
                is WorldCommand.ReadHomeIntelligence -> error("Intelligence is handled before session commands")
                is WorldCommand.DeleteGeneratedCharacter -> error("Character deletion is handled before session commands")
                is WorldCommand.Social -> error("Social is handled before session commands")
                is WorldCommand.SupplyOutfit -> error("Supply is handled before session commands")
                is WorldCommand.TransferGround -> error("Ground transfer is handled before session commands")
                is WorldCommand.SupplementOutfit -> error("Supplement is handled before session commands")
                is WorldCommand.Reorganize -> error("Reorganization is handled before session commands")
                is WorldCommand.AssignStock -> error("Stock assignment is handled before session commands")
                is WorldCommand.StrategyAction -> error("Strategy action is handled before session commands")
                is WorldCommand.FormOutfit -> error("Outfit formation is handled before session commands")
                is WorldCommand.Quiesce<*> -> error("Quiesce is handled before session commands")
                is WorldCommand.AdminEditBase -> error("Operator edits are handled before session commands")
            } } catch (failure: Exception) {
                if (failure !is IllegalArgumentException && failure !is IllegalStateException && failure !is ArithmeticException && failure !is java.io.IOException) throw failure
                if (failure is java.io.IOException) { storageFailed = true; storageFailure = failure }
                if (command is WorldCommand.Join) command.result.completeExceptionally(failure)
                state = state.copy(rejectedCommands = state.rejectedCommands + 1)
                if (command is WorldCommand.RequestRestart) restartResult = false
                emptyList()
            }
            state = state.copy(revision = state.revision + 1,
                acceptedCommands = state.acceptedCommands + if (command == WorldCommand.Probe) 1 else 0, session = simulation.snapshot(), navigators = navigation?.snapshot(simulation.snapshot().generation).orEmpty(),
                planetStocks = production?.snapshot(simulation.snapshot().generation))
            try {
                publish(state)
                publishOfflineArrivals(offlineArrivals)
            }
            catch (failure: java.io.IOException) {
                storageFailure = failure
                storageFailed = true
            }
            if (command is WorldCommand.Join && admission != null) command.result.complete(admission)
            if (command is WorldCommand.RequestRestart) command.result.complete(restartResult == true)
            events.forEach(onEvent)
        } finally { queued.applied?.complete(Unit) } } } finally { try { durability?.close() } finally { try { navigationStore?.close() } finally { stockStore?.close() } } }
    }
    private val ticker = if (ticking) scope.launch {
        val interval = minOf(rules.strategyTickRealMillis, rules.tacticsTickRealMillis)
        var regularAt=Math.addExact(origin,interval)
        while (isActive) {
            if(awaitIdentities && production!=null && production.identities==null) {
                tickPulse.receive()
                continue
            }
            val now=monotonicMillis()
            val wakeAt=if(storageFailed)regularAt else minOf(regularAt,tacticalTickAt.get() ?: regularAt)
            val wait=maxOf(0,wakeAt-now)
            val scheduled = if (timings == null) null else try {
                Math.addExact(metricNanos(), Math.multiplyExact(wait, 1_000_000L))
            } catch (_: ArithmeticException) { observe { clockRegression() }; null }
            if(wait>0 && withTimeoutOrNull(wait) {tickPulse.receive();true}==true)continue
            scheduled?.let { duration(ActorTiming.TICK_WAKE_LAG, it, metricNanos()) }
            val applied=CompletableDeferred<Unit>()
            enqueue(WorldCommand.AdvanceTo(0), scheduled,applied,advanceNow=true)
            applied.await() // A slow commit cannot queue multiple overdue deadline ticks.
            val after=monotonicMillis()
            if(after>=regularAt)regularAt=Math.addExact(after,interval-(after-origin)%interval)
        }
    } else null
    /** Serialize a fresh time sample through the same durable path as ordinary ticks. */
    suspend fun synchronizeTime():WorldSnapshot {
        val applied=CompletableDeferred<Unit>()
        enqueue(WorldCommand.AdvanceTo(0),applied=applied,advanceNow=true)
        applied.await()
        check(health()==EngineHealth.RUNNING) {"World time could not be committed"}
        return snapshot()
    }
    override suspend fun submit(command: WorldCommand) {
        enqueue(if (command is WorldCommand.Territory) command.copy(systems = command.systems.toMap(), capturedCapitals = command.capturedCapitals.toSet()) else command)
    }
    private suspend fun enqueue(command: WorldCommand, scheduledTickNanos: Long? = null, applied:CompletableDeferred<Unit>? = null, advanceNow:Boolean=false) {
        if (timings == null) { queue.send(Queued(command,applied=applied,advanceNow=advanceNow)); return }
        currentCoroutineContext().ensureActive()
        val submitted = metricNanos()
        val queued = Queued(command, submitted, scheduledTickNanos = scheduledTickNanos,applied=applied,advanceNow=advanceNow)
        val sent = queue.trySend(queued)
        if (!sent.isSuccess) queue.send(queued.copy(backpressured = !sent.isClosed))
        duration(ActorTiming.SEND_WAIT, submitted, metricNanos())
    }
    private fun duration(metric: ActorTiming, start: Long, end: Long) {
        val elapsed = try { Math.subtractExact(end, start) } catch (_: ArithmeticException) { -1L }
        if (elapsed < 0) observe { clockRegression() } else observe { record(metric, elapsed) }
    }
    private inline fun observe(record: ActorTimings.() -> Unit) {
        try { timings?.record() } catch (_: Exception) { /* Monitoring cannot affect state, ACKs or events. */ }
    }
    override fun snapshot(): WorldSnapshot = published.get()
    override fun health(): EngineHealth = when {
        worker.isCompleted || ticker?.isCompleted == true -> EngineHealth.STOPPED
        storageFailed -> EngineHealth.STORAGE_FAILED
        galaxy!=null && published.get().planetStocks==null -> EngineHealth.STARTING
        else -> EngineHealth.RUNNING
    }
    suspend fun drainAndClose() { ticker?.cancelAndJoin(); queue.close(); worker.join() }
    override fun close() { ticker?.cancel(); queue.close() }
}
