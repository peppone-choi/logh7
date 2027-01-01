package org.logh7.gateway

import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.logh7.engine.*
import org.logh7.gateway.load.*
import org.logh7.persistence.DirectorySync
import org.logh7.persistence.FileSessionStore
import org.logh7.persistence.FileWorldStateStore
import kotlin.test.*

/** 수도 점령, 종료, 명성과 이월, 세대 전환, 원작 인물 추첨, 다음 세션 입장을 한 저장으로 잇는다. 작성: Peppone Choi. */
class SessionRolloverFlowTest {
    @TempDir lateinit var directory:Path
    private val galaxy=Galaxy(listOf(GalaxySystem(3,2487,4,"Empire",2),GalaxySystem(4,2015,4,"Alliance",3)),
        listOf(GalaxyBase(1000,2487,80,0,"オーディン",0,20f,86400,0,0f,2f),
            GalaxyBase(1001,2015,80,0,"ハイネセン",0,20f,86400,0,0f,2f)),
        mapOf(Power.EMPIRE to 2487,Power.ALLIANCE to 2015))
    private val rules=SessionRules.load().copy(capacity=2)
    private val veteran="load-000"
    private val newcomer="load-001"
    private val characters get()=directory.resolve("characters.properties")
    private val nextCharacters get()=directory.resolve("characters.properties.session-2")
    private val fame get()=FameLedger(directory.resolve("characters.properties.fame")).fame()

    /** Every call is a server process over the same files. */
    private fun server(block:(LoadFixture)->Unit)=FileWorldStateStore(directory.resolve("world")).use {world->
        val journal=FileSessionStore(directory.resolve("session"),rules,directorySync=DirectorySync.FILE_CONTENTS_ONLY)
        LoadFixture(directory,2,LoadMetrics(),galaxy,ticking=false,stockStore=world.stockStore,
            navigationStore=world.navigationStore,worldStateCommitter=world,sessionDurability=journal,awaitIdentities=true,
            powerByIndex={if(it==1)3 else 2}).use(block)
    }
    private fun enter(f:LoadFixture,account:String,create:Boolean):Navigator {
        val joined=f.join(account,create,false)
        assertTrue(joined.accepted)
        joined.client.use {client->
            client.send(SyntheticClient.opcode(0x0f00))
            while(ByteBuffer.wrap(client.receive()).getShort(4).toInt() and 65535!=0x0f01) { }
        }
        f.await("$account left") {f.engine.snapshot().session!!.online==0}
        return f.engine.snapshot().navigators.getValue(account)
    }

    @Test fun aCapturedCapitalRollsOverOnceThroughAFailedCarryOverRestartsAndTheLottery() {
        var character=0
        server {f->
            character=enter(f,veteran,true).characterId
            enter(f,newcomer,true)
        }
        // The veteran has earned the carry-over threshold and imperial troops stand alone in the enemy capital.
        FileWorldStateStore(directory.resolve("world")).use {world->
            val stocks=checkNotNull(world.loadStocks())
            val troops=ActiveGroundUnits(listOf(ActiveGroundUnit(stocks.nextShipId,UnitStack(0),base=1001)))
            val person=stocks.strategic.people[character] ?: StrategicPerson()
            world.saveWorld(world.loadNavigation(),stocks.copy(nextShipId=stocks.nextShipId+1,
                outfits=mapOf(1 to OutfitStock(1,2,OutfitKind.GROUND,1000,101,
                    units=UnitInventory(troops=troops.quantities()),activeGround=troops)),
                warehouses=mapOf(101 to OutfitWarehouse(101,2,OutfitKind.PATROL,1000)),
                strategic=stocks.strategic.copy(people=stocks.strategic.people+(character to
                    person.copy(evaluation=CharacterCarryOver.MINIMUM_EVALUATION+200)))))
        }
        // An unreadable next-generation file fails the carry-over after the fame was already settled.
        Files.createDirectory(nextCharacters)
        server {f->
            runBlocking {f.engine.submit(WorldCommand.AdvanceTo(0))}
            f.await("carry-over failure") {f.engine.health()==EngineHealth.STORAGE_FAILED}
            assertEquals(EndReason.CAPITAL_CAPTURED,f.engine.snapshot().session!!.ended!!.reason)
            val restarted=CompletableDeferred<Boolean>()
            runBlocking {
                f.engine.submit(WorldCommand.RequestRestart(restarted))
                assertFalse(restarted.await(),"the finished world must wait for its carry-over")
            }
        }
        val earned=fame
        assertTrue(earned.getValue(veteran)>=12)
        assertNull(earned[newcomer])
        Files.delete(nextCharacters)
        // The boot replay finishes the carry-over, and another restart adds neither fame nor a second character.
        server {f->assertEquals(1L,f.engine.snapshot().session!!.generation)}
        val carried=Files.readAllBytes(nextCharacters)
        assertEquals(setOf(veteran),CharacterCreation(nextCharacters).profiles().keys)
        assertEquals(earned,fame)
        server {f->
            assertEquals(Admission.ENDED,f.access.join(veteran,
                checkNotNull(CharacterCreation(characters).character(veteran)),"late",1).get())
            f.access.disconnect(veteran,"late")
            runBlocking {f.engine.submit(WorldCommand.AdvanceTo(rules.restartDelayRealMillis))}
            f.await("next generation") {f.engine.snapshot().session!!.generation==2L}
            assertContentEquals(carried,Files.readAllBytes(nextCharacters))
            val player=enter(f,veteran,false)
            assertEquals(2L,player.generation)
            assertEquals(character,player.characterId)
            assertEquals(CountryId(2),player.country)
            assertEquals(0L,f.engine.snapshot().planetStocks!!.strategic.people[character]?.evaluation ?: 0L)
            f.game(newcomer,false).use {client->
                client.send(ByteBuffer.allocate(7).putShort(0x1006).put(1).putInt(1002).array())
                client.expect(0x1006)
            }
            assertEquals(listOf(1002L),CharacterCreation(nextCharacters).entries(newcomer))
        }
        // Close the real sixty-second application window while the server is down.
        Files.writeString(nextCharacters,Files.readString(nextCharacters).replace(Regex("(?m)^@deadline=\\d+"),"@deadline=1"))
        server {f->
            val winner=enter(f,newcomer,false)
            assertEquals(1002,winner.characterId)
            assertEquals(2L,winner.generation)
        }
        val settled=CharacterCreation(nextCharacters).profiles()
        assertEquals(mapOf(veteran to character.toLong(),newcomer to 1002L),settled.mapValues {it.value.character.id})
        server {f->
            assertEquals(2L,f.engine.snapshot().session!!.generation)
            assertEquals(1002,enter(f,newcomer,false).characterId)
            assertEquals(character,enter(f,veteran,false).characterId)
        }
        assertEquals(settled,CharacterCreation(nextCharacters).profiles())
        assertEquals(earned,fame)
    }
}
