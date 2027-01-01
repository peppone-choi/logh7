package org.logh7.gateway

import org.logh7.engine.*
import org.logh7.protocol.CharacterMessages
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * What everyone else reads while a U-17 侵入 disguise lasts. Only the wire ID belongs to the real person; the
 * personal values (CP, money, experience) are for people of the forged country, who would notice their absence.
 * Author: Peppone Choi.
 */
internal data class DisguiseIdentity(val country:CountryId,val character:CharacterMessages.Generate,val pcp:Int,val mcp:Int)

/** Forged identities need no storage: one intrusion always gives the same values, and the next one gives others. */
internal class DisguiseIdentities(private val catalog:()->CountryCatalog={CountryCatalogLoader.current()}) {
    private data class Key(val generation:Long,val character:Int,val alias:Int,val country:CountryId,val since:Long)
    private val known=ConcurrentHashMap<Key,DisguiseIdentity>()
    /** [account] is read once per intrusion. It never reaches the wire, so a client cannot recompute and recognize the values. */
    fun of(generation:Long,disguise:Disguise,account:()->String):DisguiseIdentity {
        val key=Key(generation,disguise.character,disguise.alias,disguise.country,disguise.since)
        known[key]?.let {return it}
        if(known.size>=4096)known.clear() // The same disguise forges the same identity again.
        return known.computeIfAbsent(key) {forge(it,account())}
    }
    private fun forge(key:Key,account:String):DisguiseIdentity {
        val seed=MessageDigest.getInstance("SHA-256").digest("$account|$key".toByteArray())
        var next=0
        // Every value takes its own four bytes of hash output, so one shown value says nothing about another.
        fun pick(range:IntRange):Int {
            val block=MessageDigest.getInstance("SHA-256").digest(seed+next++.toByte())
            return range.first+Math.floorMod(java.nio.ByteBuffer.wrap(block).int,range.count())
        }
        val power=catalog().nativePower(Allegiance.Country(key.country))
        val gender=if(pick(0..7)==0)1 else 0
        val rank=pick(8..14)
        val ship=Flagships.rankDefault(power,rank)
        val givenNames=if(gender==0)MALE else FEMALE
        val abilities=List(8) {pick(40..72)};val experience=List(8) {pick(0..40)}
        return DisguiseIdentity(key.country,CharacterMessages.Generate(4,key.character.toLong(),power,
            if(power==3)3 else pick(0..2),gender,EspionageActions.aliases[key.alias],givenNames[pick(givenNames.indices)],
            pick(22..48),pick(1..12),pick(1..28),pick(OriginalCandidateProfile.faceNumbers(power,gender)),abilities,0,0,0,
            rank,ship.type,ship.kind,SHIPS[pick(SHIPS.indices)],1,merit=pick(50..900).toLong(),influence=pick(0..12),
            evaluation=pick(20..300).toLong(),money=pick(600..4000).toLong(),experience=experience),pick(400..1000),pick(400..1000))
    }
    private companion object {
        val MALE=listOf("Hans","Karl","Otto","Emil","Franz","Georg","Heinz","Josef","Kurt","Ludwig","Martin","Paul","Rolf","Stefan","Viktor","Walter")
        val FEMALE=listOf("Anna","Clara","Elsa","Greta","Ida","Johanna","Lena","Marta")
        val SHIPS=listOf("Falke","Adler","Komet","Luchs","Merkur","Nordwind","Orion","Phoenix","Rabe","Saturn","Sperber","Sturm",
            "Triton","Ulme","Wega","Zephyr")
    }
}
