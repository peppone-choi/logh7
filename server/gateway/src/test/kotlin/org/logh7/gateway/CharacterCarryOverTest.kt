package org.logh7.gateway

import java.nio.file.Files
import java.util.HexFormat
import org.junit.jupiter.api.Test
import org.logh7.engine.*
import org.logh7.protocol.*
import kotlin.test.*

/** U-27 이월: 평가 기준·60세·전사·원작 제외와 다음 세대 기록. 작성: Peppone Choi. */
class CharacterCarryOverTest {
    private fun character(id:Long,age:Int,generated:Boolean=true)=CharacterMessages.Generate(4,id,2,0,0,"N$id","Pilot",age,1,1,1000001,
        List(8){50},0,0,0,9,3,0,"Ship$id",1,generated=generated)
    @Test fun carryOverUsesTheEndedWorldCountryAndStyleAndRestoresThemInTheNextGeneration() {
        val dir=Files.createTempDirectory("carry-country")
        val file=dir.resolve("characters.properties")
        val stores=CharacterStores(file)
        assertTrue(stores.get(1).carry("veteran",character(10000,30)))
        val end=SessionEnd(EndReason.TIME_LIMIT,emptySet(),100)
        val result=SessionResults.assess(end,SessionStatistics(population=10),mapOf(
            Power.EMPIRE to SessionStatistics(population=6),Power.ALLIANCE to SessionStatistics(population=4)),VictoryConditions(true,true))
        val session=SessionSimulation(SessionRules.load()).snapshot().copy(ended=end)
        val nav=Navigator(1,10000,CountryId(42),2487,1000,1000,1000,shipStyle=ShipStyleId("alliance"))
        val stocks=PlanetStocks(1,0,emptyMap(),strategic=StrategicState(people=mapOf(
            10000 to StrategicPerson(evaluation=CharacterCarryOver.MINIMUM_EVALUATION))))
        val world=WorldSnapshot(0,0,session,navigators=mapOf("veteran" to nav),planetStocks=stocks,result=result)
        val defaults=CountryCatalogLoader.current()
        val finalCountry=defaults.countries.getValue(3).copy(id=42,key="carry_fixture",name="Carry Fixture")
        val catalog=CountryCatalog(defaults.calendars.values.toList(),defaults.families.values.toList(),
            defaults.countries.values.filter {it.id!=42}+finalCountry)
        assertEquals(listOf("veteran"),stores.carryOver(world,catalog))
        val restored=CharacterStores(file).get(2).profiles().getValue("veteran")
        assertEquals(CountryId(42),restored.country);assertEquals(ShipStyleId("alliance"),restored.shipStyle)
        assertEquals(3,restored.character.power)
        assertTrue(restored.canEnterNativeCountry(catalog))
        assertEquals(93,restored.character.shipKind,"the carried class uses its actual style, independent of display faction")
        assertEquals(CountryId(2),CharacterStores(file).get(1).profiles().getValue("veteran").country)
        assertTrue(stores.carryOver(world,catalog).isEmpty())
    }
    @Test fun oneWriteCarriesEveryNewCharacterAndSkipsTakenAccountsAndIds() {
        val file=Files.createTempDirectory("carry-all").resolve("characters.properties")
        val store=CharacterCreation(file)
        fun profile(id:Long)=CharacterProfile.legacy(character(id,30))
        assertTrue(store.carry("holder",profile(10000)))
        assertEquals(setOf("first","second"),store.carryAll(linkedMapOf("holder" to profile(10001),"clone" to profile(10000),
            "first" to profile(10005),"twin" to profile(10005),"second" to profile(10003))))
        val restored=CharacterCreation(file).profiles()
        assertEquals(mapOf("holder" to 10000L,"first" to 10005L,"second" to 10003L),restored.mapValues {it.value.character.id})
        assertTrue(store.carryAll(mapOf("first" to profile(10005))).isEmpty())
    }
    @Test fun memoryCarryOverKeepsBothGenerationsWithoutRetainingOlderOnes() {
        val stores=CharacterStores(null)
        val veteran=character(10000,30)
        assertTrue(stores.get(1).carry("veteran",veteran))
        assertTrue(stores.get(1).carry("novice",character(10001,30)))
        val end=SessionEnd(EndReason.TIME_LIMIT,emptySet(),100)
        val result=SessionResults.assess(end,SessionStatistics(population=10),mapOf(
            Power.EMPIRE to SessionStatistics(population=6),Power.ALLIANCE to SessionStatistics(population=4)),VictoryConditions(true,true))
        val session=SessionSimulation(SessionRules.load()).snapshot().copy(ended=end)
        val person=StrategicPerson(evaluation=CharacterCarryOver.MINIMUM_EVALUATION,rank=6)
        val stocks=PlanetStocks(1,0,emptyMap(),strategic=StrategicState(people=mapOf(10000 to person)))
        val world=WorldSnapshot(0,0,session,planetStocks=stocks,result=result)

        assertEquals(listOf("veteran"),stores.carryOver(world))
        val carried=assertNotNull(stores.get(2).character("veteran"))
        assertEquals(6,carried.rank)
        assertNull(stores.get(2).character("novice"))
        assertEquals(veteran,stores.get(1).character("veteran"))
        assertTrue(stores.carryOver(world).isEmpty())
        assertEquals(carried,stores.get(2).character("veteran"))

        assertNull(stores.get(3).character("veteran"))
        assertNull(stores.get(1).character("veteran"))
        assertEquals(carried,stores.get(2).character("veteran"))
    }
    @Test fun qualifyingGeneratedCharactersMoveToTheNextGenerationWithAgeAbilitiesAndRank() {
        val dir=Files.createTempDirectory("carry")
        val file=dir.resolve("characters.properties")
        val props=java.util.Properties()
        val rows=listOf("veteran" to character(10000,30),"novice" to character(10001,30),"elder" to character(10002,58),
            "fallen" to character(10003,30),"original" to character(10004,30,generated=false))
        for((account,c) in rows) {
            val encoded=CharacterMessages.generateReply(c)
            props.setProperty(account,(if(c.generated)"" else "original:")+HexFormat.of().formatHex(encoded.copyOfRange(4,encoded.size)))
        }
        Files.newBufferedWriter(file).use {props.store(it,null)}
        val twoYears=2L*12*30*86_400
        val end=SessionEnd(EndReason.TIME_LIMIT,emptySet(),twoYears)
        val result=SessionResults.assess(end,SessionStatistics(population=10),mapOf(
            Power.EMPIRE to SessionStatistics(population=6),Power.ALLIANCE to SessionStatistics(population=4)),VictoryConditions(true,true))
        val strong=StrategicPerson(evaluation=CharacterCarryOver.MINIMUM_EVALUATION,rank=6,abilities=List(8){70})
        val stocks=PlanetStocks(1,0,emptyMap(),strategic=StrategicState(people=mapOf(10000 to strong,
            10001 to StrategicPerson(evaluation=CharacterCarryOver.MINIMUM_EVALUATION-1),10002 to strong,
            10003 to strong.copy(deceasedAt=50),10004 to strong)))
        val session=SessionSimulation(SessionRules.load()).snapshot().copy(gameSeconds=twoYears,ended=end,elapsedGameSeconds=twoYears)
        val world=WorldSnapshot(0,0,session,planetStocks=stocks,result=result)
        val stores=CharacterStores(file)
        assertEquals(listOf("veteran"),stores.carryOver(world),"under the threshold, 60 at the end, dead or original stay behind")
        assertTrue(stores.carryOver(world).isEmpty(),"carrying twice adds nothing")
        val next=CharacterStores(file).get(2).character("veteran")!!
        assertEquals(32,next.age);assertEquals(6,next.rank);assertEquals(List(8){70},next.abilities)
        assertEquals(0L,next.evaluation);assertTrue(next.generated)
        assertNull(CharacterStores(file).get(2).character("novice"))
        assertNotNull(CharacterStores(file).get(1).character("veteran"),"the finished generation keeps its file")
    }

    @Test fun theLobbyShowsThePresentAgeOnlyFromItsOwnGeneration() {
        val year=12L*30*86_400
        val session=SessionSimulation(SessionRules.load()).snapshot().copy(gameSeconds=2*year,elapsedGameSeconds=2*year)
        val world=WorldSnapshot(0,0,session)
        fun age(generation:Long):Int {
            val bytes=LobbyMessages.characters(CharacterCarryOver.aged(character(10000,30),world,generation))
            val information=LobbyMessages.sessions().size-8
            return java.nio.ByteBuffer.wrap(bytes).getInt(7+information+3+4+6)
        }
        assertEquals(32*CharacterMessages.AGE_SECONDS_PER_YEAR,age(1))
        assertEquals(30*CharacterMessages.AGE_SECONDS_PER_YEAR,age(2))
    }

    @Test fun theCalendarEpochDoesNotAgeACharacterBeforeTheSessionHasRunAFullYear() {
        val veteran=character(10000,59)
        val stocks=PlanetStocks(1,0,emptyMap(),strategic=StrategicState(people=mapOf(
            10000 to StrategicPerson(evaluation=CharacterCarryOver.MINIMUM_EVALUATION))))
        val start=GameDate(796,1,1)
        for((end,expectedAge) in listOf(GameDate(796,12,30,23,59,59) to 59,GameDate(797,1,1) to null)) {
            val rules=SessionRules.load().copy(start=start,end=end)
            val simulation=SessionSimulation(rules)
            simulation.advance((rules.endSeconds-rules.startSeconds)*1000/rules.speed+1)
            val session=simulation.snapshot()
            assertEquals(EndReason.TIME_LIMIT,session.ended?.reason)
            val world=WorldSnapshot(0,0,session,planetStocks=stocks)
            val carried=CharacterCarryOver.select(world,mapOf("veteran" to veteran))
            assertEquals(expectedAge,carried["veteran"]?.age)
        }
    }
}
