package org.logh7.gateway

import kotlinx.coroutines.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.logh7.engine.*
import org.logh7.gateway.load.*
import org.logh7.protocol.TacticalAttackMessages
import java.nio.ByteBuffer
import java.nio.file.Path
import kotlin.test.*

/** 한 전장에서 사격·보급·궤도 대지 공격의 명령, 자원, 통지를 잇는다. 작성: Peppone Choi. */
class TacticalEngagementWireTest {
    @TempDir lateinit var directory:Path

    @Test fun fireSupplyAndOrbitalStrikeSpendOnceAndNotifyBothPeersInOneBattle()=runBlocking {
        val planet=GalaxyBase(1001,2488,80,0,"Battle",0,20f,86400,0,0f,2f)
        val galaxy=Galaxy(listOf(GalaxySystem(3,2487,4,"Home",3),GalaxySystem(4,2488,4,"Battle",3)),
            listOf(GalaxyBase(1000,2487,80,0,"Home",0,20f,86400,0,0f,2f),planet),Power.entries.associateWith {2487})
        val now=SessionRules.load().startSeconds
        val centre=TacticalBasePosition.at(planet,now)
        fun motion(dx:Float,dy:Float):TacticalMotion {
            val at=TacticalPoint(centre.x+10f+dx,centre.y+dy)
            return TacticalMotion(2488,now,TacticalPose(at,0f),0f,0f,listOf(at))
        }
        var savedPlayers=(0..1).associate {i->"load-00$i" to Navigator(1,10000+i,Power.EMPIRE,2488,1000,1000,900,cpPaused=true,
            supplies=400,hull=FlagshipHull(0,now),motion=if(i==0)motion(0f,0f) else motion(4f,0f))}
        val transport=UnitStack(ProductionUnits.definitions.first {it.ship && it.power==2 && it.name.startsWith("輸送艦")}.kind)
        val enemy=UnitStack(119)
        val garrison=ActiveGroundUnits(listOf(ActiveGroundUnit(3,UnitStack(4),base=1001)))
        var savedStocks=PlanetStocks(1,0,mapOf(1000 to PlanetStock(1000,2,0,100,100,100),1001 to PlanetStock(1001,3,0,0,0,0)),
            outfits=mapOf(1 to OutfitStock(1,2,OutfitKind.FLEET,1000,10,commanderId=10000,units=UnitInventory(mapOf(transport to 1)),
                supplies=10000,activeShips=ActiveShipUnits(listOf(ActiveShipUnit(1,transport,supplies=10000,
                    tactical=NpcTacticalState(motion(0f,-.5f),now,now)))),position=OutfitPosition(2488)),
                2 to OutfitStock(2,3,OutfitKind.FLEET,1001,20,units=UnitInventory(mapOf(enemy to 1)),
                    activeShips=ActiveShipUnits(listOf(ActiveShipUnit(99,enemy,
                        tactical=NpcTacticalState(motion(0f,2f),now,now)))),position=OutfitPosition(2488)),
                3 to OutfitStock(3,3,OutfitKind.GROUND,1001,30,units=UnitInventory(troops=garrison.quantities()),activeGround=garrison)),
            warehouses=mapOf(10 to OutfitWarehouse(10,2,OutfitKind.FLEET,1000,1),20 to OutfitWarehouse(20,3,OutfitKind.FLEET,1001,2),
                30 to OutfitWarehouse(30,3,OutfitKind.GROUND,1001)),deploymentInitialized=true,nextShipId=100)
        val nav=object:NavigationStore {override fun load()=savedPlayers;override fun save(players:Map<String,Navigator>){savedPlayers=players}}
        val stock=object:PlanetStockStore {override fun load()=savedStocks;override fun save(stocks:PlanetStocks){savedStocks=stocks}}
        val commit=WorldStateCommitter {p,s->savedPlayers=p.toMap();savedStocks=checkNotNull(s)}
        fun opcode(packet:ByteArray)=ByteBuffer.wrap(packet).getShort(4).toInt() and 65535
        fun through(client:SyntheticClient,wanted:Int,skipped:MutableList<Int> = mutableListOf()):ByteBuffer {
            repeat(500) {
                val packet=client.receive()
                if(opcode(packet)==wanted)return ByteBuffer.wrap(packet)
                skipped+=opcode(packet)
            }
            error("Missing $wanted")
        }
        fun enter(client:SyntheticClient)=client.also {
            it.send(SyntheticClient.opcode(0x0f00));through(it,0x0f01)
            it.send(SyntheticClient.opcode(0x0f02));through(it,0x0f03)
        }
        fun strike(preview:Boolean,base:Int=0,attackers:Int=0,supplies:Int=0)=ByteBuffer.allocate(31).putShort(0x1200).putInt(10000)
            .putShort(0x7f00).putShort(230).putShort(0).putShort(supplies.toShort()).putInt(0).put(if(preview)1 else 0)
            .putInt(attackers).putShort(0).putInt(base).putShort(37).array()
        LoadFixture(directory,2,LoadMetrics(),galaxy,ticking=false,navigationStore=nav,stockStore=stock,
            worldStateCommitter=commit,powerByIndex={2}).use {fixture->
            val clients=(0..1).map {enter(fixture.join(fixture.account(it),true,false).client)}.toMutableList()
            fun pilot()=fixture.engine.snapshot().navigators.getValue("load-000")
            fun outfit(id:Int)=fixture.engine.snapshot().planetStocks!!.outfits.getValue(id)

            // Commands are accepted without spending anything yet.
            clients[0].send(ByteBuffer.allocate(22).putShort(0x0414).putLong(-1).putInt(10000).putInt(1).putInt(1010000).array())
            assertEquals(0,through(clients[0],0x0414).int)
            clients[0].send(TacticalAttackMessages.reply(TacticalAttackMessages.Shoot(10000,listOf(1010000),
                TacticalWeapon.MISSILE.wire,1,99),0,0).drop(4).toByteArray())
            assertEquals(0,through(clients[0],0x0406).int)
            assertEquals(400,pilot().supplies);assertEquals(10000,outfit(1).supplies)

            // The commander reconnects while both orders are pending.
            clients[0].close()
            fixture.awaitState(online=1,connections=1,participants=2)
            clients[0]=enter(fixture.join(fixture.account(0),false,false).client)
            assertNotNull(pilot().fire!!.pending);assertNotNull(outfit(1).activeShips!!.values.single().support)

            fixture.engine.submit(WorldCommand.AdvanceTo(5000))
            withTimeout(5000) {while(pilot().fire!!.pending!=null)delay(1)}
            val boats=outfit(2).activeShips!!.values.single().boats
            val destroyed=300-boats
            assertTrue(destroyed>0)
            assertEquals(10000,pilot().supplies);assertEquals(400+10000-1-10000,outfit(1).supplies)
            for(client in clients) {
                val hit=through(client,0x0426)
                assertEquals(1010000,hit.getInt(10));assertEquals(99,hit.getInt(16));assertEquals(destroyed,hit.getShort(22).toInt())
                val supplied=through(client,0x042e)
                assertEquals(1,supplied.getInt(6));assertEquals(1010000,supplied.getInt(10))
                assertEquals(399,supplied.getInt(14));assertEquals(10000,supplied.getInt(18))
            }

            // The same instant settles again without another shot or transfer.
            fixture.engine.submit(WorldCommand.AdvanceTo(5000))
            val skipped=mutableListOf<Int>()
            clients[0].send(strike(true))
            val quote=through(clients[0],0x1200,skipped)
            assertEquals(0,quote.getShort(16).toInt())
            val cost=quote.getInt(23);val attackers=quote.getShort(27).toInt();val base=quote.getInt(29)
            assertEquals(1001,base);assertEquals(OrbitalStrikeActions.SUPPLIES,cost)
            assertEquals(10000,pilot().supplies)
            clients[0].send(strike(false,base,attackers,cost))
            val struck=through(clients[0],0x1200,skipped)
            assertEquals(0,struck.getShort(16).toInt());assertEquals(1001,struck.getInt(29))
            assertTrue(skipped.none {it==0x0426 || it==0x042e})
            assertEquals(1001,through(clients[1],0x042a,skipped).getInt(10))
            assertTrue(skipped.none {it==0x0426 || it==0x042e})
            assertEquals(10000-cost,pilot().supplies)
            assertEquals(1000-attackers*OrbitalStrikeActions.DAMAGE,outfit(3).activeGround!!.values.single().strength)

            // The durable record holds the same result as the published world.
            assertEquals(boats,outfit(2).activeShips!!.values.single().boats)
            assertEquals(399,savedStocks.outfits.getValue(1).supplies)
            assertEquals(10000-cost,savedPlayers.getValue("load-000").supplies)
            assertEquals(outfit(3),savedStocks.outfits.getValue(3))
            assertEquals(400,savedPlayers.getValue("load-001").supplies)
        }
    }
}
