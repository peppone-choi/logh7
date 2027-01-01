package org.logh7.protocol

import java.nio.ByteBuffer

/** evidence:client — initial response readers, with optional external world catalogues. */
object BootstrapMessages {
    data class OfficeCard(val kind: Int, val target: Int) {
        val power: Int get() = OfficeCardKinds.power(kind)
        init {
            require((OfficeCardKinds.isOffice(kind) || OfficeCardKinds.isFief(kind) || OfficeCardKinds.isPeerage(kind)) &&
                if(OfficeCardKinds.isPeerage(kind))target==0 else target>0)
            require(kind !in setOf(52,54,55,56,57,188,190,191,192,193) || target <= 65535)
        }
    }
    fun peerageTitle(character:CharacterMessages.Generate)=listOf("공작","후작","백작","자작","남작","제국기사")
        .getOrNull(character.title-1).orEmpty()
    private fun captainCard(character: CharacterMessages.Generate) = if (character.power == 2) 59 else 195
    private fun cards(): ByteArray {
        val out = ByteBuffer.allocate(128).putShort(3)
        // constmsg group 3: 0=personal, 59=Empire captain, 195=Alliance captain.
        for ((kind, power) in listOf(0 to 0, 59 to 2, 195 to 3)) {
            out.putShort(kind.toShort()).put(if (kind == 0) 0 else 1).put(power.toByte()).put(0)
                .put(WorldMessages.NO_INSTITUTION.toByte())
            out.putShort(0).putShort(0).put(0).put(20).put(0).putShort(0).put(0).putShort(0)
            out.put(0)
        }
        return out.array().copyOf(out.position())
    }
    fun characterId(character: CharacterMessages.Generate) = LoginMessages.sessionMessage(0x0204,
        ByteBuffer.allocate(4).putInt(character.id.toInt()).array())

    /** 0356 uses a raw flag followed by the same character wire record; 0323 is a query buffer only. */
    fun changedCharacter(character: CharacterMessages.Generate, pcp: Int, mcp: Int, spot: Int = 0, spotOwner: Int = 0,
        returnBase: Int = 0, offices: List<OfficeCard> = emptyList(), politicianCard: Int? = null,
        own: Boolean = false): ByteArray =
        changedCharacter(character(character, pcp, mcp, spot, spotOwner, returnBase, offices, politicianCard, own))
    fun changedCharacter(record: ByteArray): ByteArray =
        LoginMessages.sessionMessage(0x0356, byteArrayOf(0) + record.copyOfRange(6, record.size))

    /** 00417390: wire fields follow the reader, without its 724-byte object padding. Account fame is private:
     * only a record sent to the character's own player ([own]) carries it. */
    fun character(character: CharacterMessages.Generate, pcp: Int = 100, mcp: Int = 100,
        spot: Int = 0, spotOwner: Int = 0, returnBase: Int = 0, offices: List<OfficeCard> = emptyList(),
        politicianCard: Int? = null, own: Boolean = false): ByteArray {
        require(returnBase in 0..65535)
        require(politicianCard==null || character.rank==1 &&
            (politicianCard==67 && character.power==2 || politicianCard==196 && character.power==3))
        val political = politicianCard.takeIf { offices.size < 14 }
        require(offices.size <= 14 && offices.map { it.kind to it.target }.distinct().size == offices.size &&
            offices.all { it.power == character.power })
        val out = ByteBuffer.allocate(1024)
        fun u8(value: Int) { out.put(value.toByte()) }
        fun string(value: String) {
            require(value.length <= 12)
            if (value.isEmpty()) { u8(0); return }
            u8(value.length + 1); (value + '\u0000').forEach(out::putChar)
        }
        out.putInt(character.id.toInt())
        u8(character.power); u8(0); u8(0); u8(character.gender)
        out.putInt(Math.multiplyExact(character.age, CharacterMessages.GAME_AGE_SECONDS_PER_YEAR))
        u8(character.birthMonth); u8(character.birthDay)
        require(character.fame >= 0)
        out.putInt(if (own) character.fame else 0).putShort(0) // 0054d167 prints the first as fame; maximum special abilities
        out.putInt(returnBase).putInt(spot).putInt(if (spot == 0) character.id.toInt() else spotOwner).putInt(unitId(character))
        string(character.shipName)
        repeat(3) { out.putInt(0) } // strategy and coup fields
        require(character.merit in 0..0xffffffffL && character.evaluation in 0..0xffffffffL &&
            character.money in 0..0xffffffffL && character.influence in 0..100 && character.decorations.all {it in 0..127})
        out.putInt(pcp).putInt(mcp).putInt(character.evaluation.toInt())
        require(character.ai.size==6 && character.ai.all {it in 0..1})
        out.putShort(0);character.ai.forEach(::u8);u8(1) // mail, operation + five AI switches, online
        val decorations=ByteArray(16)
        character.decorations.forEach {index->decorations[index/8]=(decorations[index/8].toInt() or (1 shl (index%8))).toByte()}
        out.putInt(character.money.toInt()).put(decorations); u8(0); u8(1)
        u8(1); string(character.surname); string(character.givenName); string(character.surname)
        out.putShort(character.origin.toShort()).putShort(character.rank.toShort()); string(peerageTitle(character))
        out.putInt(character.face).putInt(character.merit.toInt()).putInt(0).putInt(character.merit.toInt()) // the strategy HUD shows the third (work/chair-20261102 run-06·07)
        require(character.experience.size==8 && character.experience.all {it in 0..99})
        character.abilities.forEachIndexed { i,it -> out.putShort(it.toShort()).putShort(character.experience[i].toShort()) }
        u8(character.influence); u8(100); u8(0)
        u8(2 + offices.size + if(political==null)0 else 1)
        out.putShort(0).putInt(0) // personal card, no institution restriction
        out.putShort(captainCard(character).toShort()).putInt(unitId(character))
        offices.forEach { out.putShort(it.kind.toShort()).putInt(it.target) }
        political?.let { out.putShort(it.toShort()).putInt(0) }
        u8(0) // together
        return LoginMessages.sessionMessage(0x0323, out.array().copyOf(out.position()))
    }

    private fun unitId(character: CharacterMessages.Generate) = character.id.toInt() + 1_000_000

    /** 00419ca0: one local flagship unit; its grid and resource values are provisional. */
    fun unit(character: CharacterMessages.Generate, grid: Int = 2550, cruise: Int = 10_000,
        baseId: Int = 0, mode: Int = 5, outfit: Int = 0, supplies: Int = 10_000, damaged: Int = 0): ByteArray {
        require(damaged in 0..1 && supplies in 0..10_000 && outfit >= 0 && (outfit == 0 || baseId > 0 && mode == 4 || baseId == 0 && mode == 5))
        val out = ByteBuffer.allocate(64)
        out.putShort(1).putInt(unitId(character)).putShort(character.shipKind.toShort()).put(mode.toByte())
        out.putInt(grid).putInt(outfit).putInt(0).put(0) // grid, outfit, boarding ship, troop count
        out.putInt(baseId).put(100).put(0).putShort(damaged.toShort()).putShort(0)
        out.putInt(supplies).putInt(0).putFloat(cruise.toFloat())
        return LoginMessages.sessionMessage(0x0325, out.array().copyOf(out.position()))
    }
    private val emptySizes = mapOf(
        0x0304 to 2, // 0040ee80: card count u16
        0x0306 to 2, // 0040f9f0: card-command count u16
        0x0314 to 4, // 004134e0: two flags u8, byte count u16
        0x0312 to 1, // 00413050: count u8
        0x030a to 1, // 004109a0: ship count u8
        0x0310 to 432, // 00412eb0: 27 * 8 signed u16 ability values
        0x030e to 1, // 00412980: count u8
        0x031c to 2, // 004142e0: count u16
        0x0308 to 1370, // 00410370: fixed power-direction tables (no memory padding)
        0x030c to 1, // 004121f0: count u8
        0x0f00 to 0, 0x0f02 to 0, // 004077c0: acknowledgement has no payload
        0x0f04 to 1, 0x0f06 to 1, // 00482620 / 00484280: empty mail and messenger lists
    )

    fun response(request: ByteArray, gameSeconds: Long = 0, catalogues: Map<Int, ByteArray> = emptyMap()): ByteArray? {
        require(request.size >= 2)
        val opcode = ((request[0].toInt() and 255) shl 8) or (request[1].toInt() and 255)
        val data = catalogues[opcode] ?: when (opcode) {
            0x0300 -> { require(gameSeconds in 0..0xffffffffL); ByteBuffer.allocate(4).putInt(gameSeconds.toInt()).array() }
            0x0304 -> cards()
            else -> emptySizes[opcode]?.let { ByteArray(it) } ?: return null
        }
        require(request.size == 2) { "Initial catalogue request must be empty" }
        return LoginMessages.sessionMessage(opcode + 1, data)
    }
}
