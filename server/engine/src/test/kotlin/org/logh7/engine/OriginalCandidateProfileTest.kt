package org.logh7.engine

import org.junit.jupiter.api.Test
import kotlin.test.*

class OriginalCandidateProfileTest {
    @Test fun aPublishedStartingOfficeIsUniqueAndCannotBeClearedOrReassigned() {
        val office=OriginalStartingOffice.REINHARD_FLEET_2
        val profile=OriginalCandidateProfile("Lohengramm","Reinhard",112,5,List(8){50},startingOffice=office)
        val empire=Power.EMPIRE.country
        val published=PublishedOriginalCandidates()
        val first=OriginalCandidateEdit(1003,1,profile,empire)
        val second=first.copy(id=1004)
        assertFalse(published.accepts(1001,profile,empire))
        assertFalse(published.accepts(first.id,profile,CountryId(42)))
        assertFalse(published.accepts(first.id,profile.copy(rank=6),empire))
        assertFailsWith<IllegalArgumentException> {published.publish(listOf(first,second))}
        assertFailsWith<IllegalArgumentException> {published.publish(listOf(first,first))}
        assertTrue(published.current().isEmpty())
        published.publish(listOf(first))
        assertFalse(published.accepts(second.id,profile,empire))
        val cleared=first.copy(revision=2,profile=profile.copy(startingOffice=null))
        assertFailsWith<IllegalArgumentException> {published.publish(listOf(cleared))}
        assertFailsWith<IllegalArgumentException> {published.publish(listOf(second))}
        assertEquals(mapOf(first.id to first),published.current())
        val revised=first.copy(revision=2,profile=profile.copy(abilities=List(8){51}))
        published.publish(listOf(revised))
        published.publish(listOf(cleared.copy(revision=1)))
        assertEquals(revised,published.current()[first.id])
    }
    /** The published posts must name the same fleet and berth as the manual's deployment table (physical p.75). */
    @Test fun everyStartingOfficeMatchesAVacantFleetOfTheInitialDeployment() {
        val sites=listOf(Triple("ヴァルハラ","オーディン",1049),Triple("アルテナ","ノイエンラーデ",1026),
            Triple("アムリッツァ","ハーフェン",1015),Triple("フレイア","レンテンベルグ",1221),
            Triple("キフォイザー","ガルミッシュ",1100),Triple("アイゼンヘルツ","ガイエスブルク",1001),
            Triple("イゼルローン","イゼルローン",1040),Triple("バーラト","ハイネセン",1177),
            Triple("ポレヴィト","ルジアーナ",1230),Triple("エル・ファシル","サンタ・アナ",1086))
        val galaxy=Galaxy(sites.mapIndexed {index,(system,_,_)->GalaxySystem(3+index,2487+index,4,system,if(index<7)2 else 3)},
            sites.mapIndexed {index,(_,name,id)->GalaxyBase(id,2487+index,80,0,name,0,20f,86400,0,0f,2f)},
            mapOf(Power.EMPIRE to 2487,Power.ALLIANCE to 2494))
        val seeded=InitialOutfitDeployment(galaxy).initialize(PlanetStocks(1,0,galaxy.conditions.mapValues {(_,c)->
            PlanetStock(c.baseId,c.power,0,0,0,0)}))
        for(office in OriginalStartingOffice.entries) {
            val fleet=assertNotNull(seeded.outfits[office.fleetId],office.key)
            assertEquals(listOf<Any?>(office.country,OutfitKind.FLEET,office.fleetNumber,office.baseId),
                listOf<Any?>(fleet.country,fleet.kind,fleet.number,fleet.baseId),office.key)
            assertTrue(office.role.holders(fleet).isEmpty(),office.key)
            assertEquals(office.role,OriginalBerthClaim("player",1003,office.country,office.rank,office)
                .vacantFleet(fleet,seeded,galaxy,emptyMap()),office.key)
        }
    }
}
