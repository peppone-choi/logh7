package org.logh7.gateway

import org.junit.jupiter.api.Test
import org.logh7.protocol.*
import java.io.IOException
import kotlin.test.*

class GameSessionDirectoryTest {
    private fun entry(id:Int)=GameSessionDirectory.Entry(id,"World$id","127.0.0.1",48000+id,
        setOf("127.0.0.1","192.168.56.1"),{1},{null},
        {SessionEndingMessages.Session(id,1,"World$id","",0,
            listOf(2,3).map {SessionEndingMessages.PowerResult(it,0,0,0,null)},null)},{null})
    @Test fun sharedAccountsHostSelectionRegistrationAndCloseAreScoped() {
        val directory=GameSessionDirectory();val accounts=mapOf("fixture" to "fixture")
        val first=directory.register(entry(1),accounts)
        assertFailsWith<IllegalArgumentException> {directory.register(entry(1),accounts)}
        assertFailsWith<IllegalArgumentException> {directory.register(entry(2),accounts.toMutableMap())}
        directory.register(entry(2),accounts).use {
            assertEquals(listOf(1,2),directory.sessions().map {it.id})
            assertEquals("192.168.56.1",assertIs<GameSessionDirectory.Target>(directory.select(2,"192.168.56.1")).address)
            assertIs<GameSessionDirectory.Refused>(directory.select(2,"192.168.57.1"))
            assertIs<GameSessionDirectory.Refused>(directory.select(9,"127.0.0.1"))
        }
        first.close()
        directory.register(entry(1),accounts).use {
            first.close();assertEquals(listOf(1),directory.sessions().map {it.id},"An old registration cannot remove its replacement")
        }
    }
    @Test fun aWorldThatCannotBeReadIsSkippedWithoutBreakingTheOthersInTheLobby() {
        val directory=GameSessionDirectory();val accounts=mapOf("fixture" to "fixture")
        val pilot=CharacterMessages.Generate(4,10000,2,0,0,"Pilot","Test",30,1,1,1,List(8) {50},0,0,0,13,0,0,"Ship",1)
        val disk={throw IOException("disk")}
        val healthy=entry(2);var failures=0
        directory.register(entry(1).copy(information=disk,character={disk()},countries={disk()},endings={_,_->disk()},
            countryEmblem={disk()},portrait={_,_->disk()},readFailed={failures++}),accounts)
        directory.register(healthy.copy(character={LobbyMessages.ChargedSession(pilot,healthy.information())}),accounts)
        assertEquals(listOf(2),directory.sessions().map {it.id})
        assertEquals(listOf(2),directory.characters("fixture").map {it.information?.id})
        assertNull(directory.countries(LobbyCountryMessages.Request(OutfitPartyMessages.Query(1,127*512,LobbyCountryMessages.MODE))))
        assertNull(directory.endings(CountryEndingMessages.Request(OutfitPartyMessages.Query(1,127*512,CountryEndingMessages.MODE)),"fixture"))
        assertNull(directory.portrait(CountryImageMessages.LobbyPortraitRequest(OutfitPartyMessages.Query(10000,0x10001,CountryImageMessages.LOBBY_PORTRAIT_MODE)),"fixture"))
        assertNull(directory.countryEmblem(CountryImageMessages.LobbyRequest(OutfitPartyMessages.Query(2,0x10001,CountryImageMessages.LOBBY_MODE))))
        assertEquals(6,failures,"every skipped read stays visible to the operator's error count")
        assertIs<GameSessionDirectory.Target>(directory.select(2,"127.0.0.1"))
    }
}
