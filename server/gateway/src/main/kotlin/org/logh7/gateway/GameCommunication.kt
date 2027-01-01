package org.logh7.gateway

import org.logh7.engine.*
import org.logh7.persistence.FileCommunicationStore
import org.logh7.protocol.BootstrapMessages.OfficeCard
import org.logh7.protocol.CharacterMessages
import org.logh7.protocol.MailMessages as Wire
import java.nio.ByteBuffer
import java.nio.file.Path

/** 개인 명함·편지. 클라이언트가 보낸 이름/권한·시각은 저장 근거로 쓰지 않는다. 작성: Peppone Choi. */
class GameCommunication(private val presence:GamePresence,private val generation:()->Long,
    private val directory:(Long,Int)->MailIdentity?,private val inTactics:(String)->Boolean,
    private val store:(Long)->CommunicationStore,private val now:()->Long=System::currentTimeMillis,
    /** 命令/提案 rows of the world state (design-proposals-orders.md). */
    private val proposals:(Long)->ProposalState?={null},
    /** Current rank (promotion, accession) over the character file's creation rank; null keeps the file's. */
    private val rank:(Int)->Int?={null},private val militaryRank:(Int)->Int?=rank):AutoCloseable {
    private var current:Triple<Long,CommunicationStore,Communication>?=null
    private var messenger:Pair<Long,GameMessenger>?=null
    /** [shown] is the card the requester was shown: a disguise stays one when the exchange fails later. */
    private data class Offer(val from:String,val to:String,val expires:Long,val shown:Wire.Peer)
    private val offers=mutableMapOf<Triple<Long,Int,Int>,Offer>()
    private val views=mutableMapOf<String,Boolean>()
    private val executor=java.util.concurrent.Executors.newSingleThreadExecutor {task->
        Thread(task,"logh7-personal-mail").apply {isDaemon=true}
    }
    /** The personal inbox when it holds unread mail, sent at strategy entry: the CD never queries a closed mailbox,
     * and the compatibility DLL marks the HUD from this list (user decision 2026-11-01). */
    fun unreadInbox(owner:MailIdentity,expected:Long)=java.util.concurrent.CompletableFuture.supplyAsync({
        runCatching {
            require(directory(expected,owner.character)==owner)
            val engine=engine(expected)
            engine.synchronize(owner)
            if(engine.list(owner,true).none {!it.read})emptyList() else inbox(engine,owner,true)
        }.getOrDefault(emptyList())
    },executor)
    /** U-25 defection: record the new side and clear the address book, on the mail executor. */
    fun defect(owner:MailIdentity,expected:Long)=java.util.concurrent.CompletableFuture.runAsync({
        require(directory(expected,owner.character)==owner);engine(expected).synchronize(owner)
    },executor)
    /** A server-written notice from [sender] to [recipient] (U-10 謀議 refusal), on the mail executor. */
    fun notice(sender:MailIdentity,recipient:MailIdentity,subject:String,body:String,expected:Long,seconds:Long)=
        java.util.concurrent.CompletableFuture.runAsync({runCatching {engine(expected).send(sender,recipient,subject,body,seconds,
            "coup-${sender.character}-${recipient.character}-$seconds")}},executor)
    fun submit(connection:String,owner:MailIdentity,expected:Long,body:ByteArray,seconds:Long)=
        java.util.concurrent.CompletableFuture.supplyAsync({handle(connection,owner,expected,body,seconds)},executor)
    private fun engine(expected:Long):Communication {
        require(expected==generation()) {"Stale communication generation"}
        current?.takeIf {it.first==expected}?.let {return it.third}
        current?.second?.close();current=null;offers.clear();views.clear()
        val backend=store(expected)
        val engine=try {Communication(expected,backend,generation)} catch(failure:Throwable){backend.close();throw failure}
        current=Triple(expected,backend,engine);return engine
    }
    private fun peer(p:MailIdentity):Wire.Peer {
        // Upgrade a legacy saved mail's missing portrait only from the same account's character.
        val expected=current?.first
        val current=if(p.face==-1 && expected!=null)directory(expected,p.character)?.takeIf {it.account==p.account} else null
        return (current?.let {p.copy(face=it.face,ageSeconds=it.ageSeconds)} ?: p).communicationPeer()
    }
    /** An office address is the holder's peer with the card number in native +120. */
    private fun peer(p:MailIdentity,post:Int)=peer(p).let {if(post==0)it else it.copy(extra=listOf(it.extra[0],it.extra[1],post))}
    private fun item(p:StoredMail)=Wire.Item(p.id,-1,p.read,peer(p.sender,p.senderPost),peer(p.recipient,p.recipientPost),p.seconds,p.subject,p.body)
    /** The card number of an office address; a proposal row's address carries an unset value instead (36173 observed). */
    private fun post(p:Wire.Peer)=p.extra[2].takeIf {it in 0..260} ?: -1
    private fun holds(member:GamePresence.Member,post:Int)=post==0 || member.player.country!=null && member.offices.any {it.kind==post}
    private fun member(connection:String,owner:MailIdentity,expected:Long):GamePresence.Member {
        require(expected==generation() && directory(expected,owner.character)==owner)
        return checkNotNull(presence.communicationMember(connection)).also {
            require(it.player.generation==expected && it.character.id.toInt()==owner.character && it.player.country==owner.country)
        }
    }
    /** Before a card is accepted, the other side reads only the identity its room shows. */
    private fun offered(member:GamePresence.Member,identity:MailIdentity)=presence.forgedIdentity(member)?.character?.let {c->
        identity.copy(name=(c.surname+" "+c.givenName).trim().take(12),origin=c.origin,rank=c.rank,title="",face=c.face,
            ageSeconds=Math.multiplyExact(c.age,CharacterMessages.GAME_AGE_SECONDS_PER_YEAR)).communicationPeer()} ?: peer(identity)
    private fun books(engine:Communication,owner:MailIdentity)=Wire.addresses(engine.addressBook(owner).map(::peer))
    private fun inbox(engine:Communication,owner:MailIdentity,received:Boolean,all:Boolean=false,post:Int=0):List<ByteArray> {
        val query=Wire.Query(peer(owner,post),all,received)
        // The CD cache has 100 slots immediately before its next object. The
        // manual's 120 remain stored; deleting visible mail reveals older rows.
        return listOf(Wire.begin(query))+engine.list(owner,received,post).take(100).map {Wire.item(item(it))}+Wire.end()
    }
    private companion object {const val REPLY_ROWS=true;const val PROPOSAL_ROWS=300}
    /** An office mailbox of the CD lists only these rows; their numbers are separate from stored mail numbers. */
    private fun proposalRow(expected:Long,owner:MailIdentity,id:Int,inbox:Boolean,post:Int)=
        proposals(expected)?.mails?.singleOrNull {it.id==id}?.let {mail->
            val received=mail.recipient==owner.character && mail.card==post;val sent=mail.sender==owner.character && mail.senderCard==post
            if(inbox)received || sent && !mail.pending else sent
        } ?: false
    private fun officePost(post:Int)=post>0 && OrganizationOffices.of(post)!=null
    private fun pendingRecipient(mail:ProposalMail,character:Int,country:CountryId,offices:Collection<OfficeCard>)=
        mail.pending && mail.recipient==character && mail.originCountry==country && offices.any {
            it.kind==mail.card && (mail.command!=ProposalActions.RESIGNATION || mail.seat==0 || it.target==mail.seat)
        }

    internal fun pendingOfficeMailCount(state:ProposalState,player:Navigator,posts:Collection<OfficeCard>,seconds:Long):Int {
        val country=player.country ?: return 0
        val held=posts.filter {officePost(it.kind)}
        return state.mails.count {it.expiresAt>seconds && pendingRecipient(it,player.characterId,country,held)}
    }
    /** The row's command field picks the command-name table (constmsg group 18), so it is the manual command number. */
    private fun commandNumber(mail:ProposalMail)=when(mail.command) {ProposalActions.RESIGNATION -> 7;ProposalActions.DISMISSAL -> 6;ProposalActions.APPOINTMENT -> 5;ProposalActions.DEMOTION -> 2;ProposalActions.SPECIAL_PROMOTION -> 1;ProposalActions.ASSIGNMENT -> 67;else -> 0}
    /** The native pair that commits a 0x0f13/0x0f14 row; its time must be 0 so it runs before 0x0f09 (004b8950). */
    private fun currentMilitaryRank(mail:ProposalMail,expected:Long)=
        militaryRank(mail.target) ?: directory(expected,mail.target)?.rank ?: 20

    private fun paired(mail:ProposalMail,expected:Long)=when(mail.command) {
        ProposalActions.RESIGNATION -> org.logh7.protocol.ResignationMessages.response(
            org.logh7.protocol.ResignationMessages.Query(mail.recipient,mail.card),0,0,(ProposalActions.costs.getValue(mail.command)/2).toInt(),true)
        ProposalActions.DISMISSAL -> org.logh7.protocol.DismissalMessages.response(
            org.logh7.protocol.DismissalMessages.Query(mail.recipient,mail.target,mail.targetCard),0,0,(ProposalActions.costs.getValue(mail.command)/2).toInt(),true)
        // Appointment: changed=false keeps target 0 so 004c5580 appends no card; +0x14 still names the card.
        ProposalActions.APPOINTMENT -> org.logh7.protocol.AppointmentMessages.response(
            org.logh7.protocol.AppointmentMessages.Query(mail.recipient,mail.target,mail.targetCard,0,0),0,0,(ProposalActions.costs.getValue(mail.command)/2).toInt(),true,false)
        ProposalActions.DEMOTION -> org.logh7.protocol.RankDownMessages.mailPair(mail.recipient,mail.target,
            (mail.rankChangeMailRank ?: currentMilitaryRank(mail,expected)).coerceIn(0,20),
            (ProposalActions.costs.getValue(mail.command)/2).toInt(),0)
        ProposalActions.SPECIAL_PROMOTION -> org.logh7.protocol.SpecialRankUpMessages.mailPair(mail.recipient,mail.target,
            (mail.rankChangeMailRank ?: (currentMilitaryRank(mail,expected)-1)).coerceIn(0,20),
            (ProposalActions.costs.getValue(mail.command)/2).toInt())
        ProposalActions.ASSIGNMENT -> assignmentPair(mail)
        else -> error("Unsupported proposal command")
    }
    private fun assignmentPair(mail:ProposalMail):ByteArray {
        val payload=checkNotNull(mail.assignment)
        val moves=org.logh7.protocol.LogisticsMessages.Moves(
            payload.ships.map {org.logh7.protocol.LogisticsMessages.ShipMove(it.kind,it.units,it.boats)},
            payload.troops.map {org.logh7.protocol.LogisticsMessages.TroopMove(it.kind,it.grade,it.units)})
        val empty=org.logh7.protocol.LogisticsMessages.Inventory(emptyList(),emptyList())
        val query=org.logh7.protocol.LogisticsMessages.Assignment(
            org.logh7.protocol.LogisticsMessages.Header(0,mail.recipient,0,0),
            payload.base,payload.outfit,payload.kind,moves,payload.supplies,empty,0,empty,0)
        return org.logh7.protocol.LogisticsMessages.assignmentResponse(query,0,0,
            (ProposalActions.costs.getValue(mail.command)/2).toInt(),true)
    }
    /** Office rows: received pending 0x0f13, replies to own proposals as 0x0f14 (reply+1 picks 22/78..81), sent pending 0x0f13. */
    private fun proposalRows(expected:Long,owner:MailIdentity,post:Int,received:Boolean,offices:Collection<OfficeCard>,
        politicianPost:Boolean):List<ByteArray> {
        // Peerage and fiefs are ordinary mail only. A politician's address owns sent proposals and replies.
        if(!officePost(post) && !politicianPost)return emptyList()
        val state=proposals(expected) ?: return emptyList()
        val membership=owner.country ?: return emptyList()
        fun ranked(p:MailIdentity)=rank(p.character)?.let {p.copy(rank=it)} ?: p
        fun who(id:Int,card:Int)=directory(expected,id)?.let {peer(ranked(it),card)} ?: Wire.Peer(id,extra=listOf(0,0,card))
        val self=peer(ranked(owner),post)
        val rows=mutableListOf<ByteArray>()
        fun listed(mail:ProposalMail)=mail.originCountry==membership && !mail.assignmentExpired && if(received)
            mail.card==post && pendingRecipient(mail,owner.character,membership,offices) ||
                REPLY_ROWS && !mail.pending && mail.sender==owner.character && mail.senderCard==post
            else mail.pending && mail.sender==owner.character && mail.senderCard==post
        // 004c2710 only logs past 300 rows and keeps writing behind its buffer: waiting rows first,
        // soonest to expire, then the newest answers.
        val (waiting,answered)=state.mails.filter(::listed).partition {it.pending}
        val shown=(waiting.sortedWith(compareBy({it.expiresAt},{it.id}))+answered.sortedByDescending {it.id})
            .take(PROPOSAL_ROWS).sortedBy {it.id}
        for(mail in shown) {
            val type=if(mail.order)1 else 0
            if(received && mail.card==post && pendingRecipient(mail,owner.character,membership,offices))
                rows+=listOf(Wire.suggest(Wire.Suggest(mail.id,0,0,who(mail.sender,mail.senderCard),self,mail.createdAt,
                    commandNumber(mail),type,1,mail.pcp,mail.mcp)),paired(mail,expected))
            // Reply rows need the compatibility DLL's 0053c933 null fix (proposal_approval.h). +0x25b 0 shows 22/77 承諾,
            // 1..3 show 22/78..80 (拒否·拒絶·オウム返し).
            if(REPLY_ROWS && received && !mail.pending && mail.sender==owner.character && mail.senderCard==post)
                // status 1 = already read (no 22/76 pending-read text); approval 5 keeps 22/77 with the reply buttons off.
                rows+=listOf(Wire.reply(Wire.Reply(mail.id,mail.id,1,who(mail.recipient,mail.card),self,mail.createdAt,
                    commandNumber(mail),0,if(mail.reply==Proposals.APPROVE)5 else mail.reply+1)),paired(mail,expected))
            if(!received && mail.pending && mail.sender==owner.character && mail.senderCard==post)
                rows+=listOf(Wire.suggest(Wire.Suggest(mail.id,0,0,self,who(mail.recipient,mail.card),mail.createdAt,
                    commandNumber(mail),type,1,mail.pcp,mail.mcp)),paired(mail,expected))
        }
        return rows
    }
    private fun publish(expected:Long,owner:MailIdentity,messages:List<ByteArray>,except:String) {
        presence.communicationSend(expected,owner.character,messages,except)
    }
    private fun deliver(expected:Long,engine:Communication,mail:StoredMail,except:String) {
        if(mail.recipientPost==0) {
            publish(expected,mail.recipient,inbox(engine,mail.recipient,true),except)
            return
        }
        // The address may still name a former holder. Refresh only this country's current holders.
        for(member in presence.communicationMembers(expected)) {
            val owner=directory(expected,member.character.id.toInt()) ?: continue
            if(owner.country==null || owner.country!=mail.recipient.country || member.player.country!=owner.country || !holds(member,mail.recipientPost))continue
            engine.synchronize(owner)
            publish(expected,owner,inbox(engine,owner,true,post=mail.recipientPost),except)
        }
    }
    private fun rejection(opcode:Int,reason:MailRejection):List<ByteArray> {
        // Authentication/generation failures stay exceptional. These are normal
        // authenticated game outcomes, and must not close the secure channel.
        require(reason !in listOf(MailRejection.STALE,MailRejection.IDENTITY))
        val text=when(reason) {
            MailRejection.UNKNOWN_RECIPIENT->"받는 이를 찾을 수 없습니다. 받는 이를 다시 선택해 주세요."
            MailRejection.TEXT->"제목은 127자, 본문은 511자까지 입력할 수 있습니다. 지원하지 않는 문자를 확인해 주세요."
            MailRejection.TACTICS->"상대가 전술 중이어서 편지를 받을 수 없습니다. 잠시 뒤 다시 보내 주세요."
            MailRejection.INBOX_FULL->"상대의 받은 편지함이 가득 찼습니다. 편지는 배달되지 않았습니다."
            MailRejection.SENT_FULL->"보낸 편지함이 가득 찼습니다. 편지를 정리한 뒤 다시 보내 주세요."
            MailRejection.CAPACITY->"편지 저장 한도에 도달했습니다. 편지는 배달되지 않았습니다."
            MailRejection.NOT_OWNER->"이 편지를 조회하거나 변경할 수 없습니다. 목록을 다시 확인해 주세요."
            MailRejection.OPERATION_CONFLICT->"이미 사용한 송신 요청과 내용이 다릅니다. 편지를 새로 작성해 주세요."
            else->error("Invalid normal mail rejection")
        }
        return listOf(Wire.rejected(opcode,text))
    }
    private fun sameChat(a:GamePresence.Member,b:GamePresence.Member):Boolean {
        val x=a.player;val y=b.player
        return x.generation==y.generation && x.grid==y.grid &&
            (x.baseId>0 && x.baseId==y.baseId && x.spotId>0 && x.spotId==y.spotId && x.spotOwner==y.spotOwner ||
                a.outfit>0 && a.outfit==b.outfit)
    }
    @Synchronized fun handle(connection:String,owner:MailIdentity,expected:Long,body:ByteArray,seconds:Long,
        operation:String=java.util.UUID.randomUUID().toString()):List<ByteArray> {
        require(body.size>=2)
        val opcode=ByteBuffer.wrap(body).short.toInt() and 65535
        if(opcode==0x0f04) {
            require(body.size==2 && expected==generation() && directory(expected,owner.character)==owner)
            val engine=engine(expected);engine.synchronize(owner)
            return listOf(books(engine,owner))
        }
        if(opcode in listOf(0x0f06,0x0f0d,0x0f0e,0x0f0f)) {
            require(expected==generation() && directory(expected,owner.character)==owner)
            member(connection,owner,expected)
            val service=messenger?.takeIf {it.first==expected}?.second ?: GameMessenger(
                presence,expected,generation,directory).also {messenger=expected to it}
            return service.handle(connection,body)
        }
        val actor=member(connection,owner,expected)
        val engine=engine(expected)
        engine.synchronize(owner)
        fun own(p:Wire.Peer) {require(p.id==owner.character && holds(actor,post(p))) {"Mail owner mismatch"}}
        return when(opcode) {
            0x0f08 -> {
                val query=Wire.query(body)
                require(query.owner.id==owner.character) {"Mail owner mismatch"}
                // Opening the CD mailbox queries the personal inbox/outbox and then every held card
                // address (+120 = card number). A card that is no longer held simply lists nothing.
                val post=post(query.owner)
                val politicianPost=post==ProposalActions.politicianCard(owner.country,rank(owner.character) ?: owner.rank)
                if(politicianPost)return listOf(Wire.begin(query))+
                    proposalRows(expected,owner,post,query.inbox,actor.offices,true)+Wire.end()
                if(!holds(actor,post))return listOf(Wire.begin(query),Wire.end())
                if(post==0)views[connection]=query.inbox
                val listed=inbox(engine,owner,query.inbox,query.all,post)
                listed.dropLast(1)+proposalRows(expected,owner,post,query.inbox,actor.offices,false)+listed.last()
            }
            0x0f0b -> {
                val command=Wire.exchange(body)
                require(command.first.personal && command.second.personal)
                // Time and other people change these; the person who pressed the button needs an answer, not a closed connection.
                fun refused(text:String)=listOf(Wire.rejected(opcode,text))
                val first=directory(expected,command.first.id) ?: return refused("명함을 교환할 상대를 찾을 수 없습니다.")
                val second=directory(expected,command.second.id) ?: return refused("명함을 교환할 상대를 찾을 수 없습니다.")
                engine.synchronize(first);engine.synchronize(second)
                require(first.character!=second.character)
                val key=Triple(expected,first.character,second.character)
                // 0054a57b shows result 3 of phase 4 as a failed exchange; the requester waits for nothing else.
                fun failed(requester:Int,offer:Offer) {
                    val sender=presence.communicationMember(offer.from) ?: return
                    if(sender.player.generation!=expected || sender.character.id.toInt()!=requester)return
                    val identity=directory(expected,requester) ?: return
                    publish(expected,identity,listOf(Wire.exchange(Wire.Exchange(peer(identity),offer.shown,4,3))),"")
                }
                val clock=now()
                for((old,offer) in offers.entries.filter {it.value.expires<=clock || it.key.first!=expected}.map {it.key to it.value}) {
                    offers.remove(old)
                    // A new request for the same person replaces its expired one without a failure window in between.
                    if(old.first==expected && !(command.phase==1 && old==key))failed(old.second,offer)
                }
                if(command.phase==1) {
                    own(command.first)
                    val recipient=presence.communicationMember(expected,second.character)
                        ?: return refused("상대가 접속 중이 아니어서 명함을 건넬 수 없습니다.")
                    if(!sameChat(actor,recipient))return refused("같은 장소나 같은 부대에 있는 상대에게만 명함을 건넬 수 있습니다.")
                    if(offers.size>=1024 && key !in offers)return refused("명함 교환 요청이 많습니다. 잠시 뒤 다시 시도해 주세요.")
                    val shown=offered(recipient,second)
                    offers[key]=Offer(connection,recipient.connection,Math.addExact(clock,60_000),shown)
                    publish(expected,second,listOf(Wire.exchange(Wire.Exchange(offered(actor,first),peer(second),2,0))),connection)
                    listOf(Wire.exchange(Wire.Exchange(peer(first),shown,1,0)))
                } else {
                    require(command.phase==3 && command.result in 1..2);own(command.second)
                    val offer=offers.remove(key) ?: return refused("명함 교환 요청이 이미 끝났습니다. 다시 요청해 주세요.")
                    val sender=presence.communicationMember(offer.from)?.takeIf {
                        it.player.generation==expected && it.character.id.toInt()==first.character}
                    if(offer.to!=connection || sender==null || !sameChat(sender,actor)) {
                        failed(first.character,offer)
                        return refused("상대가 자리를 옮겼거나 접속을 마쳐 명함을 교환하지 못했습니다.")
                    }
                    val result=if(command.result==2)2 else if(engine.exchange(first,second))1 else 3
                    val packet=Wire.exchange(Wire.Exchange(peer(first),peer(second),4,result))
                    // Only an accepted card names the real person; a refusal keeps the identities of the offer.
                    publish(expected,first,listOf(if(result==1)packet else
                        Wire.exchange(Wire.Exchange(peer(first),offered(actor,second),4,result)),books(engine,first)),connection)
                    listOf(if(result==1)packet else
                        Wire.exchange(Wire.Exchange(offered(sender,first),peer(second),4,result)),books(engine,second))
                }
            }
            0x0f0c -> {
                val target=Wire.deleteAddress(body);require(target.personal && target.id>0)
                engine.removeAddress(owner,target.id)
                listOf(Wire.deleteAddress(Wire.Peer(target.id)),books(engine,owner))
            }
            0x0f10 -> {
                val command=Wire.item(body);own(command.sender)
                val senderPost=post(command.sender);val recipientPost=post(command.recipient)
                val recipient=directory(expected,command.recipient.id)
                recipient?.let(engine::synchronize)
                // Compatibility DLL puts a random 63-bit nonce in the existing
                // request ID/ref words. Legacy ID=0 requests keep per-call keys.
                // Account + character + generation bind the untrusted nonce.
                val key=if(command.id<=-2)"native:${owner.account}:${owner.character}:${command.id}:${command.reference}" else operation
                val result=engine.send(owner,recipient,command.subject,command.text,seconds,key,
                    recipient?.let {inTactics(it.account)} ?: false,senderPost,recipientPost)
                result.rejection?.let {return rejection(opcode,it)}
                val saved=checkNotNull(result.mail)
                if(result.changed) {
                    // CD opening queries both folders, so the last query is
                    // not the visible tab. Delivery always changes the inbox.
                    deliver(expected,engine,saved,connection)
                }
                // Echo the nonce's low word only in the command ACK. Stored
                // inbox/outbox rows keep the ordinary reference=-1 value.
                listOf(Wire.item(item(saved).copy(reference=command.reference),0x0f10))+
                    inbox(engine,owner,if(senderPost==0)views[connection] ?: true else false,post=senderPost)
            }
            0x0f11,0x0f12 -> {
                val command=Wire.change(body,opcode)
                // Proposal/order rows (0x0f13) are not stored mail yet: acknowledge their read/delete marks only.
                // Their +120 is not filled in (36173 and in-range values were both seen), so anything but a held card is acknowledged.
                if(command.owner.id==owner.character && post(command.owner).let {it!=0 && !holds(actor,it)})return listOf(Wire.change(command,opcode))
                own(command.owner);val post=post(command.owner)
                if(post!=0 && proposalRow(expected,owner,command.id,command.inbox,post))return listOf(Wire.change(command,opcode))
                val result=engine.change(owner,command.id,command.inbox,opcode==0x0f12,post)
                result.rejection?.let {return rejection(opcode,it)}
                listOf(Wire.change(command.copy(owner=peer(owner,post)),opcode))+inbox(engine,owner,command.inbox,post=post)
            }
            else -> error("Unsupported communication opcode")
        }
    }
    @Synchronized fun disconnected(connection:String) {
        views.remove(connection);offers.entries.removeIf {it.value.from==connection || it.value.to==connection}
        if(messenger?.first==generation())messenger?.second?.disconnected(connection) else messenger=null
    }
    override fun close() {
        executor.shutdown()
        if(!executor.awaitTermination(10,java.util.concurrent.TimeUnit.SECONDS))executor.shutdownNow()
        synchronized(this) {current?.second?.close();current=null;messenger=null;offers.clear();views.clear()}
    }
}

internal fun communicationIdentity(characters:CharacterCreation,id:Int,snapshot:WorldSnapshot?=null):MailIdentity? {
    val entry=WorldCharacters.profiles(characters.profiles(),snapshot).entries.singleOrNull {it.value.character.id==id.toLong()} ?: return null
    val account=entry.key;val profile=entry.value;val character=characters.characterById(id) ?: return null
    val name=(character.surname+" "+character.givenName).trim().take(12)
    return MailIdentity(account,id,profile.country,name,character.origin,character.rank,
        face=character.face,ageSeconds=Math.multiplyExact(character.age,CharacterMessages.GAME_AGE_SECONDS_PER_YEAR))
}

internal fun MailIdentity.communicationPeer()=Wire.Peer(character,name,origin,rank,title,listOf(face,ageSeconds,0))

internal fun communicationStore(path:Path?,generation:Long):CommunicationStore =
    path?.let {FileCommunicationStore(it.resolveSibling("${it.fileName}.mail.session-$generation"))} ?:
    object:CommunicationStore {
        private var state:CommunicationState?=null
        override fun load()=state
        override fun save(state:CommunicationState) {this.state=state}
    }
