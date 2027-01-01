package org.logh7.gateway

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.logh7.engine.*
import org.logh7.gateway.load.*
import java.nio.ByteBuffer
import java.nio.file.Path
import kotlin.test.*

class OutfitWarehouseWireTest {
    @TempDir lateinit var directory: Path
    private val galaxy = Galaxy(listOf(GalaxySystem(3,2487,4,"Home",2)),
        listOf(GalaxyBase(1049,2487,80,0,"Home",0,20f,86400,0,0f,2f)),
        mapOf(Power.EMPIRE to 2487, Power.ALLIANCE to 2487))
    private fun snapshot() = PlanetStocks(1,0,mapOf(1049 to PlanetStock(1049,2,0,1000,2000,3000)),
        mapOf(1 to OutfitStock(1,2,OutfitKind.FLEET,1049,101,10000),
            2 to OutfitStock(2,2,OutfitKind.PATROL,1049,102,20000),
            3 to OutfitStock(3,2,OutfitKind.PATROL,1049,102,30000)),
        mapOf(101 to OutfitWarehouse(101,2,OutfitKind.FLEET,1049,1,UnitInventory(mapOf(UnitStack(32,1) to 7),mapOf(UnitStack(3) to 35)),500,600,700),
            102 to OutfitWarehouse(102,2,OutfitKind.PATROL,1049)),
        mapOf(40000 to LogisticsOffice.EMPIRE_FIRST))
    @Test fun realEncryptedQueryReturnsOwnedOutfitWarehouseIdentityAndNeverPlanetBalances() = warehouseQuery(false)
    @Test fun rebelCommanderCanReadTheWarehouseOfAnOutfitInTheirCamp() = warehouseQuery(true)

    @Test fun legacyOverflowQueriesReportTheDisplayLimitAndPreserveTheExactStock() = runBlocking<Unit> {
        val initial=snapshot()
        val units=UnitInventory(ships=mapOf(UnitStack(32,1) to 219))
        val spare=SpareShipBoats(mapOf(UnitStack(32,2) to 100))
        val legacy=initial.copy(bases=mapOf(1049 to initial.bases.getValue(1049).copy(units=units,spareShips=spare)),
            warehouses=initial.warehouses+(101 to initial.warehouses.getValue(101).copy(units=units,spareShips=spare)))
        val store=object:PlanetStockStore {
            var current=legacy
            override fun load()=current
            override fun save(stocks:PlanetStocks){current=stocks}
        }
        LoadFixture(directory,1,LoadMetrics(),galaxy,ticking=false,stockStore=store).use {fixture ->
            val client=fixture.join(fixture.account(0),true,false).client
            client.send(SyntheticClient.opcode(0x0f00))
            for(ignored in 0..300)if(ByteBuffer.wrap(client.receive()).getShort(4).toInt()==0x0f01)break
            for(outfit in listOf(0,1)) {
                val response=client.request(ByteBuffer.allocate(10).putShort(0x0326).putInt(1049).putInt(outfit).array(),
                    0x0327,"legacyWarehouse")
                val input=ByteBuffer.wrap(response).position(6)
                assertEquals(1049,input.int)
                assertEquals(outfit,input.int)
                assertEquals(0,input.int)
                assertEquals(1,input.get().toInt())
                assertEquals(32,input.short.toInt())
                assertEquals(218,input.get().toInt() and 255)
                assertEquals(65400,input.short.toInt() and 65535)
                val notice=client.expect(0x0f1d)
                val warning=org.logh7.protocol.ChatMessages.spot(notice.copyOfRange(4,notice.size))
                assertTrue(warning.text.contains("일부 함선 재고만"))
            }
        }
        assertEquals(units,store.current.bases.getValue(1049).units)
        assertEquals(spare,store.current.bases.getValue(1049).spareShips)
        assertEquals(units,store.current.warehouses.getValue(101).units)
        assertEquals(spare,store.current.warehouses.getValue(101).spareShips)
        assertFailsWith<IllegalArgumentException> {WorldBootstrap(galaxy).assignmentInventory(units,spare)}
    }

    private fun warehouseQuery(rebel:Boolean) = runBlocking<Unit> {
        val store = object : PlanetStockStore {
            var stocks = snapshot().let { before ->
                val ground = OutfitStock(4,2,OutfitKind.GROUND,1049,102,number=4,supplies=1000,
                    activeShips=ActiveShipUnits(emptyList()),activeGround=ActiveGroundUnits(emptyList()))
                val expanded=before.copy(outfits=before.outfits+(4 to ground))
                if(!rebel)expanded else {
                    val coup=CoupState(mapOf(10000 to Plot(10000,Power.EMPIRE.country,0,revolt=5,bases=setOf(1049))),
                        loyalty=mapOf(1 to 100))
                    expanded.copy(bases=expanded.bases.mapValues {(_,base)->base.copy(camp=1)},social=expanded.social.copy(coup=coup))
                }
            }
            override fun load() = stocks
            override fun save(stocks: PlanetStocks) { this.stocks = stocks }
        }
        LoadFixture(directory,1,LoadMetrics(),galaxy,ticking=false,stockStore=store).use { fixture ->
            val client = fixture.join(fixture.account(0),true,false).client
            client.send(SyntheticClient.opcode(0x0f00))
            for (ignored in 0..300) if (ByteBuffer.wrap(client.receive()).getShort(4).toInt() == 0x0f01) break
            fun query(base:Int=1049,outfit:Int=1) = client.request(
                ByteBuffer.allocate(10).putShort(0x0326).putInt(base).putInt(outfit).array(),0x0327,"outfitWarehouse")
            val depleted = client.request(ByteBuffer.allocate(11).putShort(0x032e).putInt(4).putInt(1049).put(0).array(),
                0x032f,"depletedGroundOutfit")
            assertContentEquals(org.logh7.protocol.LoginMessages.sessionMessage(0x032f,
                org.logh7.protocol.OutfitPartyMessages.party(org.logh7.protocol.OutfitPartyMessages.Query(4,1049,0),
                    2,OutfitKind.GROUND.wire,4,emptyList(),emptyList(),1000,1000)),depleted)
            val response = query()
            val input = ByteBuffer.wrap(response); input.position(6)
            assertEquals(1049,input.int); assertEquals(1,input.int); assertEquals(0,input.int)
            assertEquals(1,input.get().toInt()); assertEquals(32,input.short.toInt()); assertEquals(7,input.get().toInt())
            assertEquals(2100,input.short.toInt())
            assertEquals(1,input.get().toInt()); assertEquals(1003,input.short.toInt()); assertEquals(0,input.get().toInt())
            assertEquals(35,input.short.toInt())
            assertEquals(500,input.int); assertEquals(600,input.int); assertEquals(700,input.int)
            assertFalse(input.hasRemaining())
            for ((base,outfit) in listOf(1048 to 1,1049 to 2,1049 to 99)) {
                val unavailable=ByteBuffer.wrap(query(base,outfit));unavailable.position(6)
                assertEquals(base,unavailable.int)
                assertEquals(outfit,unavailable.int)
                assertEquals(1,unavailable.int)
                assertContentEquals(ByteArray(14),ByteArray(unavailable.remaining()).also {unavailable.get(it)})
            }
            assertContentEquals(response,query())
            assertEquals(7,store.stocks.warehouses.getValue(101).units.ships[UnitStack(32,1)])
        }
    }
    @Test fun otherCommandersCannotReadPrivateWarehousesAndOfficersHaveCategoryRestrictions() {
        val world = WorldBootstrap(galaxy)
        val stocks = snapshot()
        assertFails { world.outfitWarehouse(1049,1,30000,2,stocks) }
        assertFails { world.outfitWarehouse(1049,1,10000,3,stocks) }
        assertFails { world.outfitWarehouse(1048,1,10000,2,stocks) }
        assertFails { world.outfitWarehouse(1049,2,40000,2,stocks) }
        assertEquals(0x0327,ByteBuffer.wrap(world.outfitWarehouse(1049,1,40000,2,stocks.copy(strategic=StrategicState(capitals=mapOf(CountryId(2) to 1049))))).getShort(4).toInt())
        assertEquals(0x0327,ByteBuffer.wrap(world.outfitWarehouse(1049,3,20000,2,stocks)).getShort(4).toInt())
    }
    @Test fun regularLogisticsOfficerCannotReadRebelWarehouse() {
        val world=WorldBootstrap(galaxy)
        val stocks=snapshot()
        val coup=CoupState(mapOf(10000 to Plot(10000,Power.EMPIRE.country,0,revolt=5,bases=setOf(1049))),
            loyalty=mapOf(1 to 100))
        val rebel=stocks.copy(bases=stocks.bases.mapValues {(_,base)->base.copy(camp=1)},social=stocks.social.copy(coup=coup),
            strategic=StrategicState(capitals=mapOf(Power.EMPIRE.country to 1049)))
        assertFailsWith<IllegalArgumentException> {world.outfitWarehouse(1049,1,40000,2,rebel)}
        assertFailsWith<IllegalArgumentException> {world.outfitWarehouse(1049,2,10000,2,rebel)}
        val retaken=rebel.copy(bases=stocks.bases)
        assertFailsWith<IllegalArgumentException> {world.outfitWarehouse(1049,1,10000,2,retaken)}
        assertFailsWith<IllegalArgumentException> {world.outfitWarehouse(1049,1,40000,2,retaken)}
    }
    @Test fun capturedBaseShowsNewFacilitiesAndDeniesTheFormerOwnersWarehouseQuery() = runBlocking<Unit> {
        val original = snapshot()
        val captured = original.copy(bases=original.bases +
            (1049 to original.bases.getValue(1049).copy(owner=Allegiance.fromLegacy(3))))
        val store = object : PlanetStockStore {
            override fun load() = captured
            override fun save(stocks: PlanetStocks) {}
        }
        LoadFixture(directory,1,LoadMetrics(),galaxy,ticking=false,stockStore=store).use { fixture ->
            val client = fixture.join(fixture.account(0),true,false).client
            client.send(SyntheticClient.opcode(0x0f00))
            for(ignored in 0..300) if(ByteBuffer.wrap(client.receive()).getShort(4).toInt() == 0x0f01) break
            // The occupied system is a battlefield, so the once-a-second tactical refresh may precede a reply.
            fun ask(body: ByteArray, reply: Int): ByteArray {
                client.send(body)
                while (true) {
                    val packet = client.receive(); val opcode = ByteBuffer.wrap(packet).getShort(4).toInt()
                    if (opcode == reply) return packet
                    assertTrue(opcode in setOf(0x033f,0x033b,0x0b0d),"unexpected 0x${opcode.toString(16)} before 0x${reply.toString(16)}")
                }
            }
            val packet = ask(ByteBuffer.allocate(7).putShort(0x0320).put(1).putInt(1049).array(),0x0321)
            val input = ByteBuffer.wrap(packet); input.position(6)
            assertEquals(1,input.get().toInt()); assertEquals(1049,input.int)
            val rooms = mutableMapOf<Int,Int>()
            repeat(input.get().toInt() and 255) {
                input.short; input.int
                repeat(input.get().toInt() and 255) {
                    val kind = input.short.toInt(); input.int
                    rooms[kind] = input.short.toInt() and 65535
                }
            }
            assertFalse(input.hasRemaining())
            assertEquals(7,rooms[6]) // Alliance hangar, not the Empire seed's image 5.
            assertTrue(101 in rooms); assertFalse(63 in rooms)
            val condition = ask(ByteBuffer.allocate(7).putShort(0x031e).put(1).putInt(1049).array(),0x031f)
            assertEquals(3,condition[11].toInt())
            val warehouse = ask(ByteBuffer.allocate(10).putShort(0x0326).putInt(1049).putInt(1).array(),0x0327)
            val denied = ByteBuffer.wrap(warehouse).position(6)
            assertEquals(1049,denied.int)
            assertEquals(1,denied.int)
            assertEquals(1,denied.int)
            assertContentEquals(ByteArray(14),ByteArray(denied.remaining()).also {denied.get(it)})
        }
    }

    @Test fun lostBaseDeniesEvenExistingCommanderAndLogisticsCards() {
        val world = WorldBootstrap(galaxy)
        val original = snapshot()
        for ((power,camp) in listOf(3 to 0,2 to 1)) {
            val stocks = original.copy(bases=original.bases +
                (1049 to original.bases.getValue(1049).copy(owner=Allegiance.fromLegacy(power),camp=camp)))
            for(character in listOf(10000,40000)) {
                assertFailsWith<IllegalArgumentException> { world.outfitWarehouse(1049,1,character,2,stocks) }
            }
            assertEquals(original.warehouses,stocks.warehouses)
        }
    }

    @Test fun savedOwnerControlsInitialAndRequestedFacilityRoomsAndBackgrounds() {
        val world = WorldBootstrap(galaxy)
        val original = snapshot()
        val captured = original.copy(bases=original.bases +
            (1049 to original.bases.getValue(1049).copy(owner=Allegiance.fromLegacy(3))))
        val expected = org.logh7.protocol.LoginMessages.sessionMessage(0x0321,
            org.logh7.protocol.WorldMessages.institutions(listOf(
                org.logh7.protocol.WorldMessages.BaseInstitutions(1049,
                    Places.forBase(galaxy.bases.single(),3).map { facility ->
                        org.logh7.protocol.WorldMessages.Institution(facility.kind,facility.id,facility.spots.map {
                            org.logh7.protocol.WorldMessages.Spot(it.kind,it.id,it.image)
                        })
                    }))))
        assertContentEquals(expected,world.places(listOf(1049),captured))
        assertContentEquals(expected,world.initialize(2487,stocks=captured).last())
        assertFalse(world.places(listOf(1049),original).contentEquals(expected))
        assertContentEquals(world.places(listOf(1049)),world.places(listOf(1049),original))
    }

    @Test fun shipGradesAreAggregatedAsUnitsAndPhysicalBoatsWithoutChangingStoredStacks() {
        val world = WorldBootstrap(galaxy)
        val original = snapshot()
        val units = UnitInventory(mapOf(UnitStack(32,0) to 3,UnitStack(32,3) to 4))
        val stocks = original.copy(bases=original.bases + (1049 to original.bases.getValue(1049).copy(units=units)),
            warehouses=original.warehouses + (101 to original.warehouses.getValue(101).copy(units=units)))
        for (packet in listOf(world.warehouse(1049,stocks),world.outfitWarehouse(1049,1,10000,2,stocks))) {
            val input = ByteBuffer.wrap(packet); input.position(18)
            assertEquals(1,input.get().toInt()); assertEquals(32,input.short.toInt())
            assertEquals(7,input.get().toInt()); assertEquals(2100,input.short.toInt())
        }
        assertEquals(mapOf(UnitStack(32,0) to 3,UnitStack(32,3) to 4),stocks.bases.getValue(1049).units.ships)
    }

}
