package org.logh7.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.logh7.engine.*
import org.logh7.persistence.DirectorySync
import org.logh7.persistence.FileSessionStore
import org.logh7.persistence.FileWorldStateStore
import java.nio.file.Path
import kotlin.test.*

/** The built-in strategy AI over ten game days with nobody connected. Author: Peppone Choi. */
class NpcStrategyRestartTest {
    @TempDir lateinit var root: Path

    @Test fun reopeningTheWorldEveryThreeHoursMatchesOneContinuousRun() = runBlocking {
        val rules=SessionRules.load()
        fun base(id:Int,grid:Int,name:String)=GalaxyBase(id,grid,80,0,name,0,20f,86400,0,0f,2f)
        val galaxy=Galaxy(listOf(GalaxySystem(3,2487,4,"ヴァルハラ",2),GalaxySystem(4,2015,4,"バーラト",3),
            GalaxySystem(5,2016,4,"E front",2),GalaxySystem(6,2488,4,"A front",3)),
            listOf(base(1049,2487,"オーディン"),base(1177,2015,"ハイネセン"),base(1051,2016,"E front"),
                base(1052,2488,"A front")),mapOf(Power.EMPIRE to 2487,Power.ALLIANCE to 2015))
        val hour=3600_000L/rules.speed
        data class Outcome(val stocks:PlanetStocks,val players:Map<String,Navigator>,val session:SessionState,
            val movements:List<NpcStrategicMovement>,val reopenedJumps:Int)
        suspend fun run(name:String,reopen:Boolean):Outcome {
            val movements=mutableListOf<NpcStrategicMovement>()
            var next=0
            var reopenedJumps=0
            while(true) {
                FileWorldStateStore(root.resolve("$name-world")).use {store->
                    val session=FileSessionStore(root.resolve("$name-session"),rules,directorySync=DirectorySync.FILE_CONTENTS_ONLY)
                    val engine=WorldEngine(this,rules,ticking=false,durability=session,galaxy=galaxy,
                        navigationStore=store.navigationStore,stockStore=store.stockStore,worldStateCommitter=store,
                        npcPolicy=NpcTacticalPolicy(strategic=true))
                    engine.observeStrategicMovements(movements::add)
                    try {
                        do {
                            val done=CompletableDeferred<Unit>()
                            engine.submit(WorldCommand.AdvanceTo(next*hour))
                            engine.submit(WorldCommand.Quiesce({},done))
                            withTimeout(60_000) {done.await()}
                            next++
                        } while(next<=HOURS && !(reopen && next%3==1))
                        val state=checkNotNull(store.loadStocks())
                        if(next>HOURS)return Outcome(state,store.loadNavigation(),
                            session.load().session,movements,reopenedJumps)
                        reopenedJumps+=state.outfits.values.count {it.strategy?.destination!=null}
                    } finally {engine.drainAndClose()}
                }
            }
        }
        val continuous=run("continuous",false)
        val reopened=run("reopened",true)
        assertEquals(HOURS/24L,continuous.stocks.producedDays)
        assertTrue(continuous.movements.isNotEmpty())
        assertTrue(reopened.reopenedJumps>0,"no reserved jump was pending at a restart")
        assertEquals(continuous.movements,reopened.movements)
        assertEquals(continuous.session,reopened.session)
        assertEquals(continuous.players,reopened.players)
        assertEquals(continuous.stocks.bases,reopened.stocks.bases)
        assertEquals(continuous.stocks.outfits,reopened.stocks.outfits)
        assertEquals(continuous.stocks,reopened.stocks)
    }

    private companion object { const val HOURS=240 }
}
