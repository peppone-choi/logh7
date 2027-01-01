package org.logh7.engine

/** Personal flagship weapons; fleet/CRC authority remains separate work. Author: Peppone Choi. */
data class TacticalShoot(val units: List<Int>, val arms: Int, val targetKind: Int, val target: Int)

/** Native 0405 uses its suffix byte as attack mode (0 stop, 1 salvo, 2 continuous).
 * Salvo waits for every fitted charged weapon; continuous fires each ready weapon.
 * The cadence and salvo charge gate are replacement-server policy. Author: Peppone Choi. */
data class TacticalAttack(val units: List<Int>, val mode: Int, val target: Int = 0)
data class TacticalAttackOrder(val mode: Int, val acceptedAt: Long, val startsAt: Long, val nextAt: Long) {
    init { require(mode in 1..2 && acceptedAt in 0..0xffffffffL && startsAt in acceptedAt..0xffffffffL &&
        nextAt in startsAt..0xffffffffL) }

    // Saved offline AI orders start immediately. Player-issued orders always have a startup delay.
    internal val issuedByOfflineAi: Boolean get() = mode==2 && acceptedAt==startsAt
}

data class TacticalPendingFire(val sequence: Long, val grid: Int, val shipKind: Int, val target: Int,
    val acceptedAt: Long, val firesAt: Long, val weapon: TacticalWeapon = TacticalWeapon.BEAM) {
    init { require(sequence > 0 && grid in 0..4999 && Flagships.find(shipKind) != null && validCombatTarget(target) &&
        acceptedAt in 0..0xffffffffL && firesAt in acceptedAt..0xffffffffL) }
}
data class TacticalHit(val sequence: Long, val grid: Int, val seconds: Long, val target: Int, val destroyed: Int,
    val damaged: Int = 0, val shieldFace: Int = 255, val shieldDamage: Int = 0) {
    init { require(sequence > 0 && grid in 0..4999 && seconds in 0..0xffffffffL && validCombatTarget(target) && destroyed in 0..300 && damaged in 0..300 &&
        (destroyed>0 || damaged>0 || shieldDamage>0) && (shieldFace in 0..5 || shieldFace==255) &&
        shieldDamage in 0..65535 && (shieldFace!=255 || shieldDamage==0)) }
}
internal fun validCombatTarget(id:Int) = id in 1..999999 || id in 1_000_001..Int.MAX_VALUE

/** Committed impact and its authenticated audience at execution time. No wire or gateway state. Author: Peppone Choi. */
data class TacticalImpact(val generation: Long, val source: Int, val weapon: TacticalWeapon, val hit: TacticalHit,
    val recipients: Map<Int,String>, val departed: Navigator? = null,val airBattle:Boolean=false,val boarding:Boolean=false,val fortress:Boolean=false,
    val npcOutfit:Int?=null,val pirateSunk:Boolean=false) {
    init { require(generation > 0 && source > 0 && (npcOutfit==null || npcOutfit>0) &&
        recipients.keys.all { it > 0 } && recipients.values.all { it.isNotBlank() }) }
}
data class TacticalFire(val sequence: Long, val pending: TacticalPendingFire? = null, val last: TacticalHit? = null) {
    init { require(sequence > 0 && (pending == null || pending.sequence == sequence) &&
        (last == null || last.sequence <= sequence) && (pending == null || last == null || last.sequence < sequence)) }
}

/** World actor only. Pending fire and the resulting losses share the world replacement transaction.
 * Five real seconds of command delay, range profiles and casualty arithmetic are replacement-server
 * policy. No random retry, login or query can duplicate an accepted shot.
 */
internal object TacticalCombat {
    internal data class Target(val regular:Pair<OutfitStock,ActiveShipUnit>?=null,
        val personal:Pair<String,Navigator>?=null,val spec:ShipSpecification,
        /** U-32a pirate unit id: every side's enemy. */
        val pirate:Int?=null) {
        val country get()=personal?.second?.country ?: regular?.first?.country
    }
    /** [camp] is the attacker's camp: a rebel camp (U-10) and its side's regular camp are enemies of each other. */
    internal fun target(id:Int,grid:Int,camp:Camp,stocks:PlanetStocks,galaxy:Galaxy,
        players:Map<String,Navigator>,eliminated:Set<CountryId> = emptySet()):Target? = unit(id,grid,stocks,galaxy,players)?.takeIf {victim ->
        val owner=victim.personal?.second?.let {TacticalAuthority.camp(it,stocks)}
            ?: victim.regular?.first?.let {TacticalAuthority.camp(it,stocks)} ?: Camp.PIRATES
        owner!=camp && victim.country !in eliminated
    }
    /** Eligible physical target; callers decide whether friendly fire is allowed. */
    internal fun unit(id:Int,grid:Int,stocks:PlanetStocks,galaxy:Galaxy,players:Map<String,Navigator>):Target? {
        if(id>1_000_000) {
            val victim=players.entries.singleOrNull { (_,p)->p.unitId==id && p.grid==grid && p.baseId==0 &&
                p.cpPaused && p.hull!=null && !BattleDeath.deceased(stocks,p.characterId) } ?: return null
            return Target(personal=victim.key to victim.value,
                spec=UnitSpecifications.ships.single {it.kind==victim.value.hull!!.kind})
        }
        stocks.social.pirates.unit(id)?.takeIf {(f,u)->f.grid==grid && u.boats>0}?.let {return Target(pirate=id,spec=PirateActions.spec())}
        return stocks.outfits.values.asSequence()
            .filter {it.positionIn(galaxy)==OutfitPosition(grid)}
            .mapNotNull {o->o.activeShips?.values?.singleOrNull {it.id==id && it.boats>0 && it.posture?.takeIf {s->s.grid==grid}?.mode!=TacticalShipMode.STATIONED}?.let {o to it}}
            .singleOrNull()?.let {Target(regular=it,spec=UnitSpecifications.ships.single {s->s.kind==it.second.stack.kind})}
    }

    /** Coup, trade, pirate and production timers (2026-11-02). They run even when the combat fast path has nothing to do. */
    private fun economy(galaxy:Galaxy,session:SessionState,players:Map<String,Navigator>,start:PlanetStocks):PlanetStocks {
        val now=session.gameMillis/1000
        var s=CoupActions.settle(galaxy,start,now);s=TradeActions.settle(galaxy,s,now,eliminated=session.eliminated.keys);s=PirateActions.settle(galaxy,s,now)
        s=ProductionActions.settle(s,now)
        val engaged=s.social.pirates.grids().filter {PirateActions.engaged(galaxy,s,players.values,it,session.eliminated.keys)}.toSet()
        return PirateActions.move(galaxy,s,now,engaged)
    }
    fun accept(request: NavigationRequest, session: SessionState, galaxy: Galaxy, navigation: Navigation,
        stocks: PlanetStocks, committer: WorldStateCommitter?, scale: Long, persist:Boolean=true): NavigationResult {
        val preview = navigation.apply(request.copy(tacticalShoot = null), session, stocks, persist = false)
        val player = preview.player ?: return preview
        fun reject(reason: NavigationRejection) = NavigationResult(null, player, reason)
        if (committer == null) return reject(NavigationRejection.DISABLED)
        if (BattleDeath.deceased(stocks, player.characterId)) return reject(NavigationRejection.IDENTITY)
        if(stocks.social.justice.detained(player.characterId))return reject(NavigationRejection.BUSY)
        if (!player.cpPaused || player.baseId != 0 || player.mode != 5) return reject(NavigationRejection.TACTICAL)
        val shoot = checkNotNull(request.tacticalShoot)
        if (shoot.units != listOf(player.unitId)) return reject(NavigationRejection.UNIT)
        if (!navigation.captainCard(request,player)) return reject(NavigationRejection.CARD)
        if(player.hull!=null && player.hull.kind!=request.shipKind) return reject(NavigationRejection.UNIT)
        val ship = Flagships.find(player.hull?.kind ?: checkNotNull(request.shipKind)) ?: return reject(NavigationRejection.UNIT)
        if (ship.power != player.shipStyle.nativePower) return reject(NavigationRejection.UNIT)
        val weapon = TacticalWeapon.entries.singleOrNull { it.wire == shoot.arms }
            ?: return reject(NavigationRejection.WEAPON)
        val mount = TacticalArmaments.mount(UnitSpecifications.ships.single {it.kind == ship.kind}, weapon)
        if (mount.power == 0 || shoot.targetKind != 1) return reject(NavigationRejection.WEAPON)
        if (player.supplies < supplyCost(mount, weapon)) return reject(NavigationRejection.SUPPLY)
        if (player.fire?.pending != null) return reject(NavigationRejection.BUSY)
        val now = session.gameMillis / 1000
        if (now > 0xffffffffL - 5 * scale || player.fire?.sequence == Long.MAX_VALUE) return reject(NavigationRejection.CLOCK)
        val players = navigation.snapshot(session.generation)
        val victim = target(shoot.target,player.grid,TacticalAuthority.camp(player,stocks),stocks,galaxy,players,
            session.eliminated.keys) ?: return reject(NavigationRejection.TARGET)
        if (effectiveness(player, mount, victim, now, players.values, stocks, galaxy) == 0) return reject(NavigationRejection.RANGE)
        val charge = player.charge?.settle(now, player.energy ?: TacticalEnergy.ZERO)
        if (!ready(charge, weapon)) return reject(NavigationRejection.ENERGY)
        val sequence = (player.fire?.sequence ?: 0) + 1
        val next = player.copy(attack = null, charge = charge, fire = TacticalFire(sequence,
            TacticalPendingFire(sequence, player.grid, ship.kind, shoot.target, now, now + 5 * scale, weapon), player.fire?.last))
        if(persist)navigation.saveReplacement(players, players + (request.account to next), session.generation)
        return NavigationResult(next, player)
    }

    fun attack(request: NavigationRequest, session: SessionState, galaxy: Galaxy, navigation: Navigation,
        stocks: PlanetStocks, committer: WorldStateCommitter?, scale: Long): NavigationResult {
        val preview=navigation.apply(request.copy(tacticalAttack=null),session,stocks,persist=false)
        val player=preview.player ?: return preview
        fun reject(reason:NavigationRejection)=NavigationResult(null,player,reason)
        if(committer==null)return reject(NavigationRejection.DISABLED)
        if(BattleDeath.deceased(stocks,player.characterId))return reject(NavigationRejection.IDENTITY)
        if(stocks.social.justice.detained(player.characterId))return reject(NavigationRejection.BUSY)
        if(!player.cpPaused || player.baseId!=0 || player.mode!=5)return reject(NavigationRejection.TACTICAL)
        val command=checkNotNull(request.tacticalAttack)
        if(command.units!=listOf(player.unitId) || player.hull?.kind!=request.shipKind)return reject(NavigationRejection.UNIT)
        if(!navigation.captainCard(request,player))return reject(NavigationRejection.CARD)
        if(command.mode !in 0..2 || command.target!=0)return reject(NavigationRejection.TARGET)
        if(command.mode!=0 && (player.fire?.pending!=null))return reject(NavigationRejection.BUSY)
        val now=session.gameMillis/1000
        if(now>0xffffffffL-5*scale)return reject(NavigationRejection.CLOCK)
        val next=player.copy(attack=if(command.mode==0)null else TacticalAttackOrder(command.mode,now,now+5*scale,now+5*scale),
            fire=if(command.mode==0)player.fire?.copy(pending=null) else player.fire)
        val players=navigation.snapshot(session.generation)
        navigation.saveReplacement(players,players+(request.account to next),session.generation)
        return NavigationResult(next,player)
    }

    private fun automaticTarget(account:String,player:Navigator,weapon:TacticalWeapon,now:Long,players:Map<String,Navigator>,
        stocks:PlanetStocks,galaxy:Galaxy,session:SessionState):Int? {
        val spec=UnitSpecifications.ships.single {it.kind==player.hull!!.kind}
        val mount=TacticalArmaments.mount(spec,weapon)
        if(mount.power==0 || player.supplies<supplyCost(mount,weapon) ||
            !ready(player.charge?.settle(now,player.energy ?: TacticalEnergy.ZERO),weapon))return null
        val ids=players.values.map {it.unitId}+stocks.outfits.values.flatMap {it.activeShips?.values.orEmpty().map {u->u.id}}+PirateActions.ids(stocks)
        val candidates=TacticalOfflineAi.automaticTargets(session,account,player,stocks,ids)
        return candidates.firstOrNull {id -> target(id,player.grid,TacticalAuthority.camp(player,stocks),stocks,galaxy,players,
            session.eliminated.keys)?.let {effectiveness(player,mount,it,now,players.values,stocks,galaxy)>0}==true }
    }

    // CD manual omits later ammunition costs. One supply per flagship shot is explicit replacement policy.
    private fun supplyCost(mount: TacticalWeaponMount, weapon: TacticalWeapon): Int =
        if (weapon == TacticalWeapon.BEAM) 0 else maxOf(1, mount.consumption)

    private fun ready(charge: TacticalCharge?, weapon: TacticalWeapon): Boolean = when(weapon) {
        TacticalWeapon.MISSILE -> true // No native missile charge field; command delay still applies.
        TacticalWeapon.BEAM -> charge != null && charge.beam == 1000 * charge.clockScale
        TacticalWeapon.GUN -> charge != null && charge.gun == 1000 * charge.clockScale
    }

    private fun effectiveness(player: Navigator, mount: TacticalWeaponMount, victim: Target, now: Long,
        players: Collection<Navigator>, stocks: PlanetStocks, galaxy: Galaxy): Int {
        val source = player.motion?.pose(now,player.posture,galaxy,stocks) ?: TacticalDeployment.initial(player.unitId, player.grid, players, stocks, galaxy)
        val target = victim.pirate?.let {PirateActions.pose(stocks,it)} ?: victim.personal?.second?.let {p -> p.motion?.pose(now,p.posture,galaxy,stocks) ?:
            TacticalDeployment.initial(p.unitId,p.grid,players,stocks,galaxy)} ?:
            checkNotNull(victim.regular).second.tacticalPose(player.grid,now,players,stocks,galaxy)
        if(TacticalTerrain.sharedSensorBlocked(galaxy,player.grid,TacticalAuthority.camp(player,stocks),
            source.position,target.position,now,players,stocks))return 0
        if(TacticalLineOfFire.blocked(player.unitId,player.grid,TacticalAuthority.camp(player,stocks),source.position,target.position,now,players,stocks,galaxy))return 0
        return TacticalArmaments.effectiveness(mount, source, target.position)
    }

    internal fun strike(session:SessionState,galaxy:Galaxy,players:MutableMap<String,Navigator>,stocks:PlanetStocks,
        source:Int,grid:Int,sequence:Long,seconds:Long,targetId:Int,weapon:TacticalWeapon,
        mount:TacticalWeaponMount,effect:Int,origin:TacticalPose,victim:Target,
        victimPose:TacticalPose?=null):Pair<PlanetStocks,TacticalImpact> {
        var inventory=stocks
        val armor = GuardCombat.armor(victim.spec.number("装甲:前"),victim.regular?.first,victim.regular?.second?.id ?: 0)
        val divisor = 100L * maxOf(1, if(victim.pirate!=null) armor*3/2 else armor)
        val damage = ((mount.power.toLong()*effect+divisor-1)/divisor).coerceAtLeast(1).toInt()
        val audience = players.mapNotNull { (viewerAccount, viewer) ->
            val member=session.participants[viewerAccount]
            if(viewer.grid!=grid || viewer.baseId!=0 || !viewer.cpPaused ||
                member?.online!=true || member.country!=viewer.country) null
            else member.connection?.let {viewer.characterId to it}
        }.toMap()
        var departed:Navigator?=null
        var earned=0L
        var pirateSunk=false
        val destroyedBoats:Int
        val hit = if(victim.pirate!=null) {
            val before=checkNotNull(inventory.social.pirates.unit(targetId)).second.boats
            val (next,lost)=PirateActions.damage(inventory,targetId,damage);inventory=next
            destroyedBoats=lost
            earned=EvaluationPoints.sunk(lost)
            pirateSunk=before>0 && before==lost
            if(pirateSunk)inventory=PirateActions.reward(inventory,EvaluationPoints.shooter(source,players,stocks))
            TacticalHit(sequence,grid,seconds,targetId,victim.spec.number-(before-lost),damaged=0)
        } else if(victim.regular!=null) {
            val (outfit,unit)=victim.regular
            val changed=TacticalLosses.apply(outfit,unit.id,damage)
            val survivor=changed.activeShips!!.values.single {it.id==targetId}
            destroyedBoats=unit.boats-survivor.boats
            earned=EvaluationPoints.sunk(destroyedBoats)
            inventory=inventory.copy(outfits=inventory.outfits+(outfit.id to changed))
            TacticalHit(sequence,grid,seconds,targetId,victim.spec.number-survivor.boats,
                damaged=survivor.unavailable)
        } else {
            val (victimAccount,defender)=checkNotNull(victim.personal)
            // Another hit or order in this settlement may already have advanced the hull past an overdue strike.
            val hull=checkNotNull(defender.hull).let {it.settle(maxOf(seconds,it.at),defender.energy ?: TacticalEnergy.ZERO)}
            val pose=victimPose ?: defender.motion?.pose(seconds,defender.posture,galaxy,stocks) ?:
                TacticalDeployment.initial(defender.unitId,defender.grid,players.values,inventory,galaxy)
            val angle=kotlin.math.atan2(origin.position.x-pose.position.x,origin.position.y-pose.position.y)-pose.direction
            val circle=2*Math.PI
            val face=kotlin.math.floor(((angle+Math.PI/6)%circle+circle)%circle/(Math.PI/3)).toInt().coerceIn(0,5)
            val absorbed=minOf(damage,hull.levels()[face])
            val hp=hull.hp-(damage-absorbed)
            destroyedBoats=if(hp<=0)1 else 0
            val shields=hull.shields.toMutableList().also {it[face]-=absorbed*100*hull.clockScale}
            val lost=FlagshipHull.capacity(hull.kind)-(shields[face]/(100*hull.clockScale)).toInt()
            if(hp<=0) {
                earned=EvaluationPoints.FLAGSHIP
                departed=FlagshipRecovery.defeated(defender,seconds,galaxy,inventory,players.values,session.eliminated.keys)
                players[victimAccount]=departed
            } else players[victimAccount]=defender.copy(hull=hull.copy(hp=hp,shields=shields))
            TacticalHit(sequence,grid,seconds,targetId,if(hp<=0)1 else 0,
                if(hp<hull.hp || hull.hp<100)1 else 0,face,lost)
        }
        val outfit=inventory.outfits.values.singleOrNull {o->o.activeShips?.values.orEmpty().any {it.id==targetId}}?.id
        val morale=(inventory.tacticalCommands.morale[targetId] ?: 100)-OutfitDiscipline.moraleLoss(minOf(20,damage),
            if(outfit==null)OutfitDiscipline.BASELINE else OutfitDiscipline.value(inventory,outfit,seconds))
        inventory=inventory.copy(tacticalCommands=inventory.tacticalCommands.copy(morale=inventory.tacticalCommands.morale+(targetId to morale.coerceAtLeast(0))))
        inventory=EvaluationPoints.award(inventory,EvaluationPoints.shooter(source,players,stocks),earned)
        if(destroyedBoats>0)players.values.firstOrNull {it.unitId==source}?.let {shooter->
            // An overdue strike can still prove the shooter had reached its target before the deadline.
            if(seconds<session.gameMillis/1000)
                inventory=StrategicOperations.startReachedSweeps(inventory,seconds,listOf(shooter),session.eliminated.keys)
            inventory=StrategicOperations.awardSweep(inventory,shooter,grid,seconds,destroyedBoats)
        }
        return inventory to TacticalImpact(session.generation,source,weapon,hit,audience,departed,pirateSunk=pirateSunk)
    }

    private fun clearFinishedOrders(players:MutableMap<String,Navigator>,galaxy:Galaxy,stocks:PlanetStocks,now:Long,
        eliminated:Set<CountryId>,ordersSettled:Boolean=true) {
        val ids=players.values.map {it.unitId}+stocks.outfits.values.flatMap {it.activeShips?.values.orEmpty().map {u->u.id}}+PirateActions.ids(stocks)
        // Hostile bases/ground troops can retain tactical contact but are never auto-fire targets.
        for((account,p) in players.toMap()) if(p.attack!=null &&
            ids.none {target(it,p.grid,TacticalAuthority.camp(p,stocks),stocks,galaxy,players)!=null})players[account]=p.copy(attack=null)
        TacticalContact.endUncontested(galaxy,players,stocks,now,eliminated,ordersSettled)
    }

    fun settle(session: SessionState, galaxy: Galaxy, navigation: Navigation, production: PlanetProduction,
        committer: WorldStateCommitter?, npcPolicy:NpcTacticalPolicy = NpcTacticalPolicy(enabled=false),
        scale:Long=24,onMovement:(TacticalMovement)->Unit = {},onSupport:(TacticalSupportResult)->Unit = {},onPosture:(TacticalPostureResult)->Unit = {},onGround:(TacticalGroundResult)->Unit = {},onGroundBattle:(GroundBattleResult)->Unit = {},onOccupation:(BaseOccupation)->Unit = {},onStrategicMovement:(NpcStrategicMovement)->Unit = {},onCommand:(TacticalCommandResult)->Unit = {},
        /** Flagships sunk inside a breached fortress (docked players get no combat impact). */
        onFortressSunk:(Navigator)->Unit = {},
        settleOfficeRecovery:(PlanetStocks, PlanetStocks, Map<String, Navigator>)->Map<String, Navigator> =
            { _, _, players -> players },
        assignmentBlocked: (PlanetStocks, StockAssignmentProposal) -> Boolean = { _, _ -> false },
        npcWarehouseBlocked: (PlanetStocks, Int) -> Boolean = { _, _ -> false },
        originalBerthClaims:List<OriginalBerthClaim> = emptyList(),
        onCoupDockCancellations: (List<Navigator>) -> Unit = {}): List<TacticalImpact> {
        val original = navigation.snapshot(session.generation)
        val players = original.toMutableMap()
        val now=session.gameMillis/1000
        val stocks = checkNotNull(production.snapshot(session.generation))
        val registeredIdentities by lazy { production.identities?.invoke().orEmpty() }
        if(committer!=null && session.ended==null)players.replaceAll {_,player->
            navigation.clearInvalidReturnBase(player,stocks)
        }
        for((account,player) in original) {
            if((player.attack!=null || player.fire?.pending!=null) &&
                (player.country in session.eliminated || session.participants[account]?.country in session.eliminated ||
                    BattleDeath.deceased(stocks,player.characterId) || stocks.social.justice.detained(player.characterId) ||
                    (player.hull?.woundedUntil ?: 0)>now))
                players[account]=players.getValue(account).copy(attack=null,fire=player.fire?.copy(pending=null))
        }
        clearFinishedOrders(players,galaxy,stocks,now,session.eliminated.keys,ordersSettled=false)
        val movements=mutableListOf<TacticalMovement>()
        val strategicMovements=mutableListOf<NpcStrategicMovement>()
        var inventory=if(session.ended==null)TacticalMotionProgress.advance(session,galaxy,players,stocks,movements) else stocks
        if(session.ended==null)inventory=TacticalFleetRetreat.advance(session,galaxy,players,inventory,movements)
        // Detachment has already allocated cargo. Later casualties use the post-retreat carriers.
        val cargoBaseline=inventory
        val commands=mutableListOf<TacticalCommandResult>()
        inventory=TacticalPersonnel.credit(inventory)
        if(session.ended==null)inventory=TacticalOfflineAi.advance(session,galaxy,players,inventory,scale,commands)
        data class Due(val account:String,val shot:TacticalPendingFire,val automatic:Boolean=false)
        val due=players.mapNotNull { (account,p)->p.fire?.pending?.takeIf {it.firesAt<=now}?.let {Due(account,it)} }.toMutableList()
        if(session.ended==null) for((account,p) in players.toMap()) {
            val order=p.attack ?: continue
            if(order.issuedByOfflineAi && !TacticalOfflineAi.eligible(session,account,p,inventory)) {
                players[account]=p.copy(attack=null)
                continue
            }
            if(order.nextAt>now || p.hull==null || p.fire?.pending!=null ||
                p.fire?.sequence==Long.MAX_VALUE || now>0xffffffffL-5*(p.charge?.clockScale ?: p.hull.clockScale))continue
            val spec=UnitSpecifications.ships.single {it.kind==p.hull.kind}
            val charge=p.charge?.settle(now,p.energy ?: TacticalEnergy.ZERO)
            if(order.mode==1 && TacticalWeapon.entries.filter {it!=TacticalWeapon.MISSILE && TacticalArmaments.mount(spec,it).power>0}
                .any {!ready(charge,it)})continue
            for(weapon in TacticalWeapon.entries) automaticTarget(account,p,weapon,now,players,inventory,galaxy,session)?.let {id ->
                due+=Due(account,TacticalPendingFire((p.fire?.sequence ?: 0)+1,p.grid,p.hull.kind,id,now,now,weapon),true)
            }
        }
        val groundTargetsPending=committer!=null && session.ended==null && stocks.tacticalCommands.groundTargets.isNotEmpty()
        if(!groundTargetsPending && stocks.tacticalCommands.emergencySupplies.isEmpty() && stocks.tacticalCommands.fortresses.values.none {it.motion.velocity>0} && stocks.tacticalCommands.orders.isEmpty() && stocks.tacticalCommands.air.isEmpty() && stocks.tacticalCommands.missions.isEmpty() && !BaseOccupationOperations.pending(stocks,galaxy,session.eliminated.keys) && !FortressArmor.pending(stocks,galaxy,players.values) && stocks.groundBattles.isEmpty() && galaxy.bases.none {GroundBattleOperations.contested(stocks,it,session.eliminated.keys)} && due.isEmpty() && players.values.none {it.posture?.order!=null} && players==original && inventory==stocks && !npcPolicy.enabled && (session.ended!=null || committer==null || economy(galaxy,session,players,stocks)==stocks) && stocks.social.pirates.grids().none {PirateActions.engaged(galaxy,stocks,players.values,it,session.eliminated.keys)} && stocks.outfits.values.none {
            it.activeShips?.values?.any {u->u.support!=null || u.attack!=null || u.shot!=null || u.posture?.order!=null}==true || it.activeGround?.values?.any {u->u.order!=null}==true} &&
            (session.ended!=null || committer==null || stocks.social.proposals.mails.none {it.pending} &&
                stocks.social.justice.deadlines().none {it<=now}))return emptyList()
        due.sortWith(compareBy({it.shot.firesAt},{original.getValue(it.account).unitId},{it.shot.weapon.wire}))
        var sweepArrivalsPending = session.ended == null
        fun startSweepArrivals() {
            inventory = StrategicOperations.startReachedSweeps(inventory, now, original.values, session.eliminated.keys)
            sweepArrivalsPending = false
        }
        // A current arrival must not give credit to an older neighboring shot.
        if (sweepArrivalsPending && (due.firstOrNull()?.shot?.firesAt ?: now) == now) startSweepArrivals()
        val impacts = mutableListOf<TacticalImpact>()
        inventory=TacticalCommandOperations.advance(session,galaxy,players,inventory,scale,commands,impacts)
        for ((account, scheduled, automatic) in due) {
            if (sweepArrivalsPending && scheduled.firesAt == now) startSweepArrivals()
            val player = players.getValue(account)
            if(automatic && (player.attack==null || player.hull==null || player.fire?.sequence==Long.MAX_VALUE))continue
            val shot=if(automatic) {
                val id=automaticTarget(account,player,scheduled.weapon,now,players,inventory,galaxy,session) ?: continue
                scheduled.copy(sequence=(player.fire?.sequence ?: 0)+1,target=id)
            } else player.fire?.pending?.takeIf {it==scheduled} ?: continue
            val fire=if(automatic)TacticalFire(shot.sequence,last=player.fire?.last) else checkNotNull(player.fire)
            var next = player.copy(fire = fire.copy(pending = null))
            val victim = target(shot.target,shot.grid,TacticalAuthority.camp(player,inventory),inventory,galaxy,players,
                session.eliminated.keys)
            // Movement progress can replace a completed path with its final position before a late shot settles.
            val overdue=shot.firesAt<now
            val posePlayers:Map<String,Navigator> = if(overdue)original else players
            val poseStocks=if(overdue)stocks else inventory
            val poseVictim=if(overdue)target(shot.target,shot.grid,TacticalAuthority.camp(player,inventory),stocks,galaxy,original,
                session.eliminated.keys) else victim
            if (session.ended == null && player.cpPaused && player.grid == shot.grid && player.baseId == 0 &&
                victim != null && poseVictim != null && (player.charge == null || player.charge.at <= shot.firesAt)) {
                val charge = player.charge?.settle(shot.firesAt, player.energy ?: TacticalEnergy.ZERO)
                val spec = UnitSpecifications.ships.single { it.kind == shot.shipKind }
                val mount = TacticalArmaments.mount(spec, shot.weapon)
                val shooter=posePlayers.getValue(account)
                val effect = effectiveness(shooter, mount, poseVictim, shot.firesAt, posePlayers.values, poseStocks, galaxy)
                if (effect > 0 && ready(charge, shot.weapon) && player.supplies >= supplyCost(mount, shot.weapon)) {
                    val origin=shooter.motion?.pose(shot.firesAt,shooter.posture,galaxy,stocks) ?:
                        TacticalDeployment.initial(player.unitId,player.grid,posePlayers.values,poseStocks,galaxy)
                    val resolved=strike(session,galaxy,players,inventory,player.unitId,shot.grid,shot.sequence,
                        shot.firesAt,shot.target,shot.weapon,mount,effect,origin,victim,
                        TacticalFleetAttack.pose(poseVictim,shot.firesAt,posePlayers,poseStocks,galaxy))
                    inventory=resolved.first
                    val hit=resolved.second.hit
                    val spent = when(shot.weapon) {
                        TacticalWeapon.BEAM -> checkNotNull(charge).copy(beam = 0)
                        TacticalWeapon.GUN -> checkNotNull(charge).copy(gun = 0)
                        TacticalWeapon.MISSILE -> charge
                    }
                    next = next.copy(charge = spent, supplies = player.supplies - supplyCost(mount, shot.weapon),
                        attack=player.attack?.copy(nextAt=shot.firesAt+5*(charge?.clockScale ?: player.hull!!.clockScale)),
                        fire = fire.copy(pending = null, last = hit))
                    impacts += resolved.second
                }
            }
            players[account] = next
        }
        if (sweepArrivalsPending) startSweepArrivals()
        if(session.ended==null)inventory=TacticalFleetShoot.advance(session,galaxy,players,inventory,impacts,scale,original,stocks)
        if(session.ended==null)inventory=TacticalFleetAttack.advance(session,galaxy,players,inventory,scale,impacts)
        if(session.ended==null)inventory=PirateActions.counter(session,galaxy,players,inventory,now,impacts)
        if(npcPolicy.enabled && session.ended==null) {
            if(npcPolicy.strategic)inventory=NpcStrategy.advance(session,galaxy,players,inventory,strategicMovements,
                npcWarehouseBlocked,originalBerthClaims,production::infantryProduction,production.supplyForecast(inventory))
            inventory=NpcTactics.advance(session,galaxy,players,inventory,npcPolicy,scale,impacts,movements)
        }
        val support=mutableListOf<TacticalSupportResult>()
        inventory=TacticalSupportOperations.advance(session,galaxy,players,inventory,support)
        val postures=mutableListOf<TacticalPostureResult>()
        inventory=TacticalPostureOperations.advance(session,galaxy,players,inventory,postures)
        val ground=mutableListOf<TacticalGroundResult>()
        val beforeGround=inventory
        inventory=TacticalGroundOperations.advance(session,galaxy,players,inventory,ground)
        val withdrawals=ground.filter {!it.cancelled && it.order.action==TacticalGroundAction.WITHDRAW}
            .map {it.order.base}.toSet().filterTo(mutableSetOf()) {id->
                GroundBattleOperations.contested(beforeGround,galaxy.bases.single {it.id==id},session.eliminated.keys)
            }
        val groundBattles=mutableListOf<GroundBattleResult>()
        inventory=GroundBattleOperations.advance(session,galaxy,players,inventory,scale,groundBattles,withdrawals)
        val occupations=mutableListOf<BaseOccupation>()
        val fortressSunk=mutableListOf<Navigator>()
        inventory=FortressArmor.advance(session,galaxy,players,inventory,fortressSunk)
        inventory=BaseOccupationOperations.advance(session,galaxy,players,inventory,production.maximumStock,scale,occupations,commands)
        inventory=StrategicOperations.settle(galaxy,inventory,now,players.values,session.eliminated.keys)
        val departedIds=impacts.mapNotNull {it.departed?.characterId}+fortressSunk.map {it.characterId}
        inventory=TacticalCommandOperations.finishMissions(session,galaxy,players,inventory,scale,commands,impacts,departedIds.toSet())
        val sunkFlagships=impacts.mapNotNull {if(it.hit.destroyed>0)it.departed else null}+fortressSunk
        // A replacement flagship reuses the unit ID, so the lost hull's morale must not carry over.
        if(sunkFlagships.isNotEmpty()) {
            inventory=inventory.copy(tacticalCommands=inventory.tacticalCommands.copy(
                morale=inventory.tacticalCommands.morale-sunkFlagships.map {it.unitId}.toSet()))
            val sunkCharacters=sunkFlagships.map {it.characterId}.distinct()
            inventory=BattleDeath.apply(inventory,sunkCharacters,now)
            inventory=SinkingExperience.apply(inventory,sunkCharacters,registeredIdentities)
        }
        if (session.ended == null) {
            inventory = ProposalActions.settle(galaxy, session, players, inventory, assignmentBlocked = assignmentBlocked) {
                registeredIdentities
            }
            inventory = JusticeActions.settle(galaxy, session, players, inventory) { registeredIdentities }
            inventory = EspionageActions.settle(galaxy, session, players, inventory) { registeredIdentities }
            inventory = economy(galaxy, session, players, inventory)
        }
        clearFinishedOrders(players,galaxy,inventory,now,session.eliminated.keys)
        val cancelledDocking = mutableListOf<String>()
        val reroutedReturns = mutableSetOf<Navigator>()
        if (inventory.social.coup != stocks.social.coup) {
            val returns = buildMap {
                for (impact in impacts) impact.departed?.let { put(it.characterId, it to impact.hit.seconds) }
                for (departed in fortressSunk) put(departed.characterId, departed to now)
            }
            val roster = players.values.toList()
            players.replaceAll { account, player ->
                val after = navigation.clearLostDockReservation(player, stocks, inventory)
                if (after != player) cancelledDocking += account
                val validated = navigation.clearInvalidReturnBase(after, inventory)
                val (departed, at) = returns[player.characterId] ?: return@replaceAll validated
                if (player.baseId == 0 || (player != departed && player != departed.copy(returnBase = 0)))
                    return@replaceAll validated
                val camp = CoupActions.camp(inventory, player.characterId, player.country)
                val dock = inventory.bases[player.baseId]
                if (dock != null && TacticalAuthority.ownsBase(player, dock.owner, dock.camp, camp))
                    return@replaceAll validated
                // A coup can flip the berth selected earlier in this tick. Preserve the sinking time
                // and choose a return against the committed allegiance, leaving existing occupants alone.
                reroutedReturns += departed
                FlagshipRecovery.defeated(validated, at, galaxy, inventory, roster, session.eliminated.keys)
            }
        }
        if (committer!=null) inventory=TacticalEntryAssignment.settle(session,galaxy,original,players,inventory) {
            registeredIdentities
        }
        if(players==original && inventory==stocks)return emptyList()
        val prepared = production.prepareReplacement(stocks, inventory,cargoBaseline)
        val recovered = settleOfficeRecovery(stocks, prepared, players)
        checkNotNull(committer) { "Pending combat requires durable world storage" }.saveWorld(recovered, prepared)
        navigation.publishCommitted(original, recovered, session.generation)
        production.publishCommitted(stocks, prepared)
        if (cancelledDocking.isNotEmpty()) onCoupDockCancellations(cancelledDocking.map(recovered::getValue))
        strategicMovements.forEach(onStrategicMovement)
        movements.forEach(onMovement)
        support.forEach(onSupport)
        postures.forEach(onPosture)
        ground.forEach(onGround)
        groundBattles.forEach(onGroundBattle)
        occupations.forEach(onOccupation)
        commands.forEach(onCommand)
        if (fortressSunk.isEmpty() && impacts.none { it.departed != null }) return impacts
        // Occupation or coup settlement can clear the designation or reroute the earlier recovery.
        val returned = recovered.values.associateBy { it.generation to it.characterId }
        fun committedReturn(departed: Navigator): Navigator {
            val current = returned[departed.generation to departed.characterId]
            return current?.takeIf { departed in reroutedReturns || it.returnBase == 0 && departed.copy(returnBase = 0) == it }
                ?: departed
        }
        fortressSunk.forEach { onFortressSunk(committedReturn(it)) }
        return impacts.map { impact ->
            impact.departed?.let(::committedReturn)?.takeIf { it != impact.departed }
                ?.let { impact.copy(departed = it) } ?: impact
        }
    }
}
