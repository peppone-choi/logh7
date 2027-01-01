package org.logh7.gateway

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.logh7.engine.*
import org.logh7.gateway.load.*
import java.nio.ByteBuffer
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.*

/** Regression for a second player's strategy presence replacing the native battlefield. Author: Peppone Choi. */
class TacticalEntryWireTest {
    @TempDir lateinit var directory:Path
    @Test fun aDirectStateReplyCanRevealAnEnemyBeforeTheNextClockUpdateHidesIt() {
        val grid=2487
        val now=SessionRules.load().startSeconds
        val galaxy=Galaxy(listOf(GalaxySystem(3,grid,0,"Battle",3)),
            listOf(GalaxyBase(1049,grid,80,0,"Battle",0,30f,86400,0,0f,2f)),Power.entries.associateWith {grid})
        fun motion(y:Float):TacticalMotion {
            val point=TacticalPoint(0f,y)
            return TacticalMotion(grid,now,TacticalPose(point,0f),0f,0f,listOf(point))
        }
        fun fleet(id:Int,power:Int,kind:Int,y:Float):OutfitStock {
            val stack=UnitStack(kind)
            return OutfitStock(id,power,OutfitKind.FLEET,1049,10+id,units=UnitInventory(mapOf(stack to 1)),
                position=OutfitPosition(grid),activeShips=ActiveShipUnits(listOf(ActiveShipUnit(id,stack,
                    tactical=NpcTacticalState(motion(y),now,now)))))
        }
        val scout=fleet(1,2,32,22f)
        val enemy=fleet(2,3,119,19f)
        val stocks=PlanetStocks(1,0,mapOf(1049 to PlanetStock(1049,3,0,100,200,300)),
            outfits=mapOf(1 to scout,2 to enemy),warehouses=mapOf(11 to OutfitWarehouse(11,2,OutfitKind.FLEET,1049,1),
                12 to OutfitWarehouse(12,3,OutfitKind.FLEET,1049,2)),deploymentInitialized=true,nextShipId=3)
        val viewer=Navigator(1,10000,Power.EMPIRE,grid,1000,1000,1000,cpPaused=true,motion=motion(21f))
        val nav=object:NavigationStore {
            override fun load()=mapOf("load-000" to viewer)
            override fun save(players:Map<String,Navigator>) {}
        }
        val inventory=object:PlanetStockStore {
            override fun load()=stocks
            override fun save(stocks:PlanetStocks) {}
        }
        val scoutInside=AtomicBoolean()
        fun decorate(delegate:GameNavigation)=object:GameNavigation by delegate {
            override fun snapshot():WorldSnapshot?=delegate.snapshot()?.let {snapshot->
                if(!scoutInside.get())snapshot else {
                    val current=checkNotNull(snapshot.planetStocks)
                    snapshot.copy(planetStocks=current.copy(outfits=current.outfits+(scout.id to fleet(1,2,32,18f))))
                }
            }
        }
        fun through(client:SyntheticClient,opcode:Int):ByteArray {
            repeat(80){val packet=client.receive();if(ByteBuffer.wrap(packet).getShort(4).toInt()==opcode)return packet}
            error("Missing opcode $opcode")
        }
        fun detected(packet:ByteArray):Int {
            val fields=ByteBuffer.wrap(packet)
            val index=(0 until fields.getShort(6).toInt()).single {fields.getInt(8+47*it)==enemy.id}
            return fields.get(54+47*index).toInt()
        }
        LoadFixture(directory,1,LoadMetrics(),galaxy,ticking=false,stockStore=inventory,navigationStore=nav,
            navigationDecorator=::decorate).use {fixture->
            val client=fixture.join(fixture.account(0),true,false).client
            client.send(SyntheticClient.opcode(0x0f00));through(client,0x0f01)
            client.send(SyntheticClient.opcode(0x0f02));assertEquals(0,detected(through(client,0x033b)));through(client,0x0f03)
            // Consume the unsolicited clock refresh while both the scout and viewer are outside.
            through(client,0x033f)
            scoutInside.set(true)
            client.send(ByteBuffer.allocate(8).putShort(0x033a).putShort(1).putInt(enemy.id).array())
            assertEquals(1,detected(through(client,0x033b)))
            scoutInside.set(false)
            client.send(SyntheticClient.opcode(0x0300));through(client,0x0301)
            assertEquals(0,detected(through(client,0x033b)))
        }
    }

    @Test fun peerJoinPreservesAllBattlefieldDefinitionsAndQueriesStayWithinGrid() {
        val galaxy=Galaxy(listOf(GalaxySystem(3,2487,4,"Battle",3)),
            listOf(GalaxyBase(1049,2487,80,0,"Battle",0,20f,86400,0,90f,2f)),Power.entries.associateWith {2487})
        var savedPlayers=(0..1).associate {index->"load-%03d".format(index) to
            Navigator(1,10000+index,Power.EMPIRE,2487,1000,1000,1000,cpRecoveryAt=SessionRules.load().startSeconds)}
        var savedStocks=ActiveShips.initialize(PlanetStocks(1,0,mapOf(1049 to PlanetStock(1049,3,0,100,200,300)),
            mapOf(1 to OutfitStock(1,2,OutfitKind.FLEET,1049,10,10000,UnitInventory(mapOf(UnitStack(32) to 10)),
                aideId=10001,position=OutfitPosition(2487)),
                2 to OutfitStock(2,3,OutfitKind.FLEET,1049,11,500,UnitInventory(mapOf(UnitStack(119) to 10)),
                    position=OutfitPosition(2487)),
                3 to OutfitStock(3,3,OutfitKind.GROUND,1049,12,
                    units=UnitInventory(troops=mapOf(UnitStack(4) to 15)))),
            mapOf(10 to OutfitWarehouse(10,2,OutfitKind.FLEET,1049,1),
                11 to OutfitWarehouse(11,3,OutfitKind.FLEET,1049,2),
                12 to OutfitWarehouse(12,3,OutfitKind.PATROL,1049)),deploymentInitialized=true))
        val nav=object:NavigationStore {
            override fun load()=savedPlayers
            override fun save(players:Map<String,Navigator>){savedPlayers=players.toMap()}
        }
        val inventory=object:PlanetStockStore {
            override fun load()=savedStocks
            override fun save(stocks:PlanetStocks){savedStocks=stocks}
        }
        val committer=object:WorldStateCommitter {
            override fun saveWorld(navigation:Map<String,Navigator>,inventory:PlanetStocks?){
                savedPlayers=navigation.toMap();savedStocks=checkNotNull(inventory)
            }
        }
        fun through(client:SyntheticClient,opcode:Int):ByteArray {
            repeat(300){val bytes=client.receive();if(ByteBuffer.wrap(bytes).getShort(4).toInt()==opcode)return bytes}
            error("Missing opcode $opcode")
        }
        LoadFixture(directory,2,LoadMetrics(),galaxy,ticking=false,stockStore=inventory,navigationStore=nav,
            worldStateCommitter=committer).use {fixture->
            val first=fixture.join(fixture.account(0),true,false).client
            first.send(SyntheticClient.opcode(0x0f00));through(first,0x0f01)
            assertTrue(savedPlayers.getValue(fixture.account(0)).cpPaused)
            val second=fixture.join(fixture.account(1),true,false).client
            second.send(SyntheticClient.opcode(0x0f00));through(second,0x0f01)
            // A peer arriving between 0f00 and 0f02 must not start another native
            // model import before the own-character anchor exists. The connection's own
            // once-a-second refresh (033f, 033b, 0b0d) may still arrive before the clock reply.
            first.send(SyntheticClient.opcode(0x0300))
            do {
                val opcode=ByteBuffer.wrap(first.receive()).getShort(4).toInt()
                assertTrue(opcode in setOf(0x0301,0x033f,0x033b,0x0b0d),"unexpected 0x${opcode.toString(16)} before 0f02")
            } while(opcode!=0x0301)
            first.send(SyntheticClient.opcode(0x0f02))
            // Initialization first sends the viewer's individual definition, followed by
            // the complete battlefield definition before the 0f03 acknowledgement.
            var definitions=ByteBuffer.wrap(through(first,0x0325))
            while(definitions.getShort(6).toInt()==1) definitions=ByteBuffer.wrap(through(first,0x0325))
            assertEquals(37,definitions.getShort(6).toInt())
            val ids=(0 until 37).map {definitions.getInt(8+it*42)}
            assertTrue(ids.containsAll(listOf(1010000,1010001)))
            assertEquals(15,(0 until 37).count {definitions.getShort(12+it*42).toInt()==1004})
            val initialStates=ByteBuffer.wrap(through(first,0x033b))
            assertEquals(22,initialStates.getShort(6).toInt())
            // Native 004c1d20 imports the first TWO wire coordinates into its map plane.
            // Keeping the row spacing in wire z collapsed each faction onto a line.
            val locations=(0 until 22).map { initialStates.getFloat(18+47*it) to initialStates.getFloat(22+47*it) }
            assertEquals(22,locations.distinct().size)
            assertTrue(locations.map {it.second}.distinct().size>1)
            assertTrue((0 until 22).all {initialStates.getFloat(26+47*it)==0f})
            through(first,0x0f03)
            first.send(ByteBuffer.allocate(12).putShort(0x0348).putShort(2).putInt(ids.first()).putInt(Int.MAX_VALUE).array())
            val positions=ByteBuffer.wrap(through(first,0x0349))
            assertEquals(1,positions.getShort(6).toInt());assertEquals(ids.first(),positions.getInt(8))
            first.send(ByteBuffer.allocate(3).putShort(0x034a).put(0).array())
            assertEquals(7,through(first,0x034b).size)
            first.send(ByteBuffer.allocate(7).putShort(0x034a).put(1).putInt(1049).array())
            val basePosition=ByteBuffer.wrap(through(first,0x034b))
            assertEquals(1049,basePosition.getInt(7))
            // Frozen clock is a whole orbit; native angle 90 projects radius 20 onto wire x.
            assertEquals(0,SessionRules.load().startSeconds%86400)
            assertEquals(20f,basePosition.getFloat(11),0.0001f)
            assertEquals(0f,basePosition.getFloat(15),0.0001f);assertEquals(0f,basePosition.getFloat(19))
            first.send(ByteBuffer.allocate(7).putShort(0x0344).put(1).putInt(1049).array())
            val defense=ByteBuffer.wrap(through(first,0x0345))
            assertEquals(1,defense.get(6).toInt());assertEquals(1049,defense.getInt(7))
            assertEquals(15000,defense.getShort(33).toInt())
            first.send(ByteBuffer.allocate(7).putShort(0x0344).put(1).putInt(1050).array())
            assertEquals(7,through(first,0x0345).size) // No data outside this battlefield.
            val control=org.logh7.protocol.TacticsMessages.Control(10000,1010000,listOf(40,0,20,60,20)+List(6){20})
            val request=org.logh7.protocol.TacticsMessages.controlReply(control,0,0)
            first.send(request.copyOfRange(4,request.size))
            val controlled=ByteBuffer.wrap(through(first,0x040c))
            assertEquals(0,controlled.getInt(0));assertEquals(10000,controlled.getInt(14))
            assertEquals(TacticalEnergy(control.energy),savedPlayers.getValue(fixture.account(0)).energy)
            val move=org.logh7.protocol.TacticalMoveMessages.Move(10000,listOf(
                org.logh7.protocol.TacticalMoveMessages.Unit(1010000,0f,
                    org.logh7.protocol.TacticalMoveMessages.Point(9999f,9999f,0f))),0.4f,1f,
                listOf(org.logh7.protocol.TacticalMoveMessages.Point(800f,0f,0f)))
            fun sendMove(command:org.logh7.protocol.TacticalMoveMessages.Move) {
                val packet=org.logh7.protocol.TacticalMoveMessages.reply(command,0,0)
                first.send(packet.copyOfRange(4,packet.size))
            }
            sendMove(move)
            val moved=through(first,0x0400)
            val authoritative=org.logh7.protocol.TacticalMoveMessages.move(moved.copyOfRange(4,moved.size))
            val ownIndex=ids.indexOf(1010000)
            assertEquals(locations[ownIndex].first,authoritative.units.single().position.x)
            assertEquals(locations[ownIndex].second,authoritative.units.single().position.y)
            assertEquals(120,ByteBuffer.wrap(moved).getInt(10))
            assertContentEquals(moved,through(second,0x0400))
            val savedMotion=savedPlayers.getValue(fixture.account(0)).motion
            assertNotNull(savedMotion);assertEquals(1000,savedPlayers.getValue(fixture.account(0)).mcp)
            sendMove(move.copy(units=listOf(move.units.single().copy(id=1010001))))
            assertEquals(1,ByteBuffer.wrap(through(first,0x0400)).getInt(0))
            assertEquals(savedMotion,savedPlayers.getValue(fixture.account(0)).motion)
            // The CD always sends full speed (run-32): above the ENGINE allocation it is capped, not refused.
            sendMove(move.copy(velocity=0.41f))
            val capped=through(first,0x0400)
            assertEquals(0.4f,org.logh7.protocol.TacticalMoveMessages.move(capped.copyOfRange(4,capped.size)).velocity)
            assertEquals(savedMotion,savedPlayers.getValue(fixture.account(0)).motion)
            first.send(SyntheticClient.opcode(0x0f02))
            val corps=ByteBuffer.wrap(through(first,0x033f))
            assertEquals(10000,corps.getInt(8));assertEquals(control.energy,(24..34).map {corps.get(it).toInt()})
            through(first,0x0f03)
            assertContentEquals(moved,through(first,0x0400))
            fun stop(units:List<Int>,bases:List<Int> = emptyList()):ByteArray {
                val packet=org.logh7.protocol.TacticalStopMessages.reply(
                    org.logh7.protocol.TacticalStopMessages.Stop(10000,units,bases),0)
                first.send(packet.copyOfRange(4,packet.size))
                return through(first,0x040a)
            }
            assertEquals(1,ByteBuffer.wrap(stop(listOf(1010001))).int)
            assertEquals(savedMotion,savedPlayers.getValue(fixture.account(0)).motion)
            assertEquals(1,ByteBuffer.wrap(stop(listOf(1010000),listOf(1049))).int)
            assertEquals(savedMotion,savedPlayers.getValue(fixture.account(0)).motion)
            assertEquals(0,ByteBuffer.wrap(stop(listOf(1010000))).int)
            val stopped=through(first,0x0400)
            assertEquals(0,ByteBuffer.wrap(stopped).getInt(10))
            assertContentEquals(stopped,through(second,0x0400))
            assertEquals(0f,org.logh7.protocol.TacticalMoveMessages.move(stopped.copyOfRange(4,stopped.size)).velocity)
            val stationary=savedPlayers.getValue(fixture.account(0)).motion!!
            assertEquals(savedMotion.pose(stationary.acceptedAt),stationary.origin)
            assertEquals(stationary.origin,stationary.pose(stationary.acceptedAt+10000))
            first.send(SyntheticClient.opcode(0x0f02));through(first,0x0f03)
            assertContentEquals(stopped,through(first,0x0400))
            // Once 0f02 completed, later peer changes still request a fresh battlefield.
            second.reset()
            val transition=ByteBuffer.wrap(through(first,0x0f1f))
            assertEquals(1,transition.get(6).toInt());assertEquals(2487,transition.getInt(7))
        }
    }
}
