// Verified mail/messenger call sites only. Author: Peppone Choi.
#pragma once
#include "mail_text.h"
#include "mail_delivery.h"
#include "mail_refresh.h"
#include "messenger_draft.h"
#include "input_notice.h"

static thread_local logh::MailDelivery mailDelivery;
static thread_local void* mailEditorContext=nullptr;
static thread_local logh::MailRefresh mailRefresh;
static thread_local logh::MessengerDraft messengerDraft;
static constexpr wchar_t mailTextNotice[]=L"편지를 보내지 않았습니다. 제목은 127자, 본문은 511자까지 쓸 수 있으며 지원하지 않는 문자는 보낼 수 없습니다.";
static constexpr wchar_t mailRecipientNotice[]=L"편지를 보내지 않았습니다. 지금 편지를 받을 사람이 없습니다. 받는 이를 다시 선택해 주세요.";
static constexpr wchar_t mailRequestNotice[]=L"편지를 보내지 못했습니다. 작성한 내용은 그대로 있습니다. 잠시 뒤 다시 보내 주세요.";
static constexpr wchar_t mailClosedNotice[]=L"편지 창이 바뀌어 전달 여부를 확인하지 못했습니다. 보낸 편지함을 확인해 주세요.";
static constexpr wchar_t mailRepeatedNotice[]=L"이미 전달된 편지입니다. 또 보내려면 글을 조금 바꿔 주세요.";
static constexpr wchar_t messengerTextNotice[]=L"메신저 글을 보내지 않았습니다. 511자까지 쓸 수 있으며 지원하지 않는 문자는 보낼 수 없습니다.";
// New-mail mark (user decision 2026-11-01: the CD has no closed-mailbox notice, so the DLL marks the HUD). The server
// pushes the whole personal inbox on every delivery; the native list (world+0x457770 count, 0x75c records from
// world+0x457774, +8 read flag) holds it until another folder's 0x0f08 replaces it.
static void* mailInboxWorld=nullptr;
static unsigned mailInboxOwner=0;
static unsigned unreadPersonalMail(BYTE* world,unsigned owner) {
    if(!world || world!=mailInboxWorld || owner!=mailInboxOwner || !owner)return 0;
    unsigned count=at<unsigned>(world,0x457770),unread=0;
    for(unsigned i=0;i<count && i<100;++i)if(!at<BYTE>(world,0x457774+i*0x75c+8))++unread;
    return unread;
}
static bool mailRefreshView(void* context,void* world,unsigned owner,bool includeDraft=false) {
    const unsigned mode=at<unsigned>(context,0xa00);
    if(!world || !owner || mailDelivery.pending || at<unsigned>(context,0xa08)!=3 ||
        (mode!=1 && !(includeDraft && mode==2)) ||
        !reinterpret_cast<unsigned(__thiscall*)(void*)>(0x5357f0)(context))return false;
    // This helper operates on the original queue subobject, not the mail UI.
    return reinterpret_cast<unsigned(__thiscall*)(void*)>(0x53d090)(
        static_cast<BYTE*>(context)+0x14e81c4)==10;
}
static void mailDraftEnabled(void* context,bool enabled) {
    for (unsigned offset:{0x2cu,0x30u,0x190u,0x194u,0x1b4u}) {
        void* widget=at<void*>(context,offset);
        if (widget) reinterpret_cast<void(__thiscall*)(void*,void*,unsigned)>(0x5024e0)(
            at<void*>(context,0x24),widget,enabled?1u:0u);
    }
}
static bool mailRequestNonce(unsigned& high,unsigned& low) {
    HCRYPTPROV provider=0;
    if (!CryptAcquireContextW(&provider,nullptr,nullptr,PROV_RSA_AES,CRYPT_VERIFYCONTEXT)) return false;
    unsigned words[2]={};
    bool ok=CryptGenRandom(provider,sizeof(words),reinterpret_cast<BYTE*>(words))!=FALSE;
    CryptReleaseContext(provider,0);
    high=words[0]|0x80000000u;low=words[1];
    // -1 remains the native unset sentinel; reserve negative ID <= -2 for the
    // replacement server's account/generation-bound 63-bit request key.
    if (high==0xffffffffu) high=0xfffffffeu;
    return ok;
}
static BYTE __fastcall mailNativeSend(void* world,void*,unsigned seconds,unsigned selector,BYTE* record) {
    if (selector==0x4c && record && mailDelivery.waiting && mailDelivery.world==world &&
        at<unsigned>(record,0x0c)==mailDelivery.sender && at<unsigned>(record,0x130)==mailDelivery.recipient()) {
        if (const auto attempt=mailDelivery.attempt(mailDelivery.recipient())) {
            at<unsigned>(record,0)=attempt->high;
            at<unsigned>(record,4)=attempt->low;
        }
    }
    // The original sender still serializes/encrypts the native record.
    return reinterpret_cast<BYTE(__thiscall*)(void*,unsigned,unsigned,BYTE*)>(0x4b78a0)(world,seconds,selector,record);
}
static unsigned mailCharacter(void* world) {
    return world && at<void*>(world,8) ? reinterpret_cast<unsigned(__thiscall*)(void*)>(0x4b5b80)(at<void*>(world,8)) : 0;
}
/** Runs in the CD's own messenger tick, which has just been given the live window: a packet handler has no such proof. */
static void restoreMessengerDraft(void* context,void* world) {
    messengerDraft.observe(world,mailCharacter(world));
    if(messengerDraft.refused.empty())return;
    void* gui=at<void*>(context,0x10);
    void* widget=at<void*>(context,0x2c);
    if(!world || !gui || !widget || !at<BYTE>(widget,8) || at<int>(widget,0)!=3) {messengerDraft.closed();return;}
    const char* typed=nullptr;
    reinterpret_cast<void*(__thiscall*)(void*,const char**,void*)>(0x505080)(gui,&typed,widget);
    std::wstring current,line;
    bool known=false;
    try { known=typed && logh::inputFragment(typed,current); } catch (...) { }
    reinterpret_cast<void(__thiscall*)(const char**)>(0x64c0d6)(&typed);
    if(!known) {messengerDraft.closed();return;} // Never overwrite a text that could not be read.
    if(messengerDraft.restore(world,current,line))
        reinterpret_cast<void(__thiscall*)(void*,void*,const wchar_t*)>(0x505000)(gui,widget,line.c_str());
}
static void __fastcall messengerTick(void* context,void*) {
    try { restoreMessengerDraft(context,*reinterpret_cast<void**>(0x7ccffc)); } catch (...) { messengerDraft.closed(); }
    reinterpret_cast<void(__thiscall*)(void*)>(0x543570)(context);
}
/** At most 126 units of a received 0500 text (+3 count, +4 UTF-16). */
static std::wstring receivedNotice(const BYTE* record) {
    const auto text=reinterpret_cast<const wchar_t*>(record+4);
    unsigned length=0;
    while(length<126 && length<record[3] && text[length])++length;
    return std::wstring(text,length);
}
static void receivedMailOutcome(void* world,unsigned opcode,const BYTE* record) {
    // The shared outfit/session dispatcher already ran the original handler.
    // Observe that outcome without installing a second hook at 004b8a78.
    if (!record) return;
    if ((opcode&0xffff)==0x0f10)
        mailDelivery.accepted(world,at<unsigned>(const_cast<BYTE*>(record),0x0c),
            at<unsigned>(const_cast<BYTE*>(record),0x130),at<unsigned>(const_cast<BYTE*>(record),4));
    else if ((opcode&0xffff)==0x0500) {
        const unsigned type=*reinterpret_cast<const unsigned short*>(record);
        try {
            if (type==0x0f10) mailDelivery.rejected(world,type,receivedNotice(record));
            else messengerDraft.rejected(world,type);
        } catch (...) { mailDelivery.rejected(world,type); }
    }
    else if ((opcode&0xffff)==0x0f0f) {
        // +4 is the writer, +12a the text (00543ce7/004bd325). The server returns an accepted line to its writer.
        const auto data=const_cast<BYTE*>(record);
        std::wstring line;
        const unsigned owner=mailCharacter(world);
        if (owner && at<unsigned>(data,4)==owner) try {
            if (logh::mailWideText(reinterpret_cast<const wchar_t*>(data+0x12a),logh::mailBodyUnits,line))
                messengerDraft.accepted(world,line);
        } catch (...) { }
    }
    else if ((opcode&0xffff)==0x0f01) {
        // World data of a new entry (0f00): answers to the previous connection's requests can no longer come.
        messengerDraft=logh::MessengerDraft{};mailDelivery.reconnected();
    }
    else if ((opcode&0xffff)==0x0f08) {
        const auto data=const_cast<BYTE*>(record);
        mailRefresh.begin(world,at<unsigned>(data,0),at<BYTE>(data,0x125)!=0,
            logh::personalMailAddress(data));
        const bool inbox=at<BYTE>(data,0x125)!=0 && logh::personalMailAddress(data);
        mailInboxWorld=inbox ? world : nullptr;mailInboxOwner=inbox ? at<unsigned>(data,0) : 0;
    } else if ((opcode&0xffff)==0x0f09)mailRefresh.end(world);
}
static BYTE sendMailRecord(unsigned sender,unsigned recipient,const char* const* title,const char* const* body,
    const std::wstring& wideTitle,const std::wstring& wideBody);
/** The next person of the press, once the previous one's mail is answered. */
static void sendNextMail() {
    if (!mailDelivery.ready()) return;
    unsigned high=0,low=0;
    if (!mailRequestNonce(high,low)) { mailDelivery.giveUp();return; }
    const char* empty=""; // The pools take the wide text; the ANSI arguments are not read.
    try {
        if (!mailDelivery.send(high,low,GetTickCount())) { mailDelivery.giveUp();return; }
        sendMailRecord(mailDelivery.sender,mailDelivery.recipient(),&empty,&empty,mailDelivery.title,mailDelivery.body);
    } catch (...) { mailDelivery.giveUp(); }
}
static void finishMailDelivery(void* context) {
    const bool complete=mailDelivery.complete();
    const bool active=mailDelivery.draftOpen && at<unsigned>(context,0xa00)==2;
    const unsigned mode=mailDelivery.mode,option=mailDelivery.option;
    if (active && !complete) {
        // Keep the exact wide draft, including mixed Korean text, in
        // the live original edit controls; never reopen a closed draft.
        for (unsigned index=0;index<2;++index) {
            void* widget=at<void*>(context,index?0x30:0x2c);
            if (widget) reinterpret_cast<void(__thiscall*)(void*,void*,const wchar_t*)>(0x505000)(
                at<void*>(context,0x24),widget,(index?mailDelivery.body:mailDelivery.title).c_str());
        }
    }
    mailDraftEnabled(context,true);
    if (complete) {
        if (mailDelivery.repeated()) inputNotice(mailRepeatedNotice); // Nothing was sent: do not look like a delivery.
        mailDelivery.settle();
    }
    else {
        try { const auto notice=mailDelivery.notice();if (!notice.empty()) inputNotice(notice.c_str()); }
        catch (...) { inputNotice(mailRequestNotice); }
        mailDelivery.stop();
    }
    if (complete && active)
        reinterpret_cast<void(__thiscall*)(void*,unsigned,unsigned)>(0x53a670)(context,mode,option);
}
static void __fastcall mailEditorTick(void* context,void*,void* input) {
    void* previous=mailEditorContext;mailEditorContext=context;
    struct RestoreContext {void* previous;~RestoreContext(){mailEditorContext=previous;}} restore={previous};
    void* world=*reinterpret_cast<void**>(0x7ccffc);
    if (mailDelivery.world && (mailDelivery.world!=world || mailCharacter(world)!=mailDelivery.sender)) {
        // An unknown outcome is never automatically retransmitted after logout.
        if (mailDelivery.pending && mailDelivery.context==context) mailDraftEnabled(context,true);
        mailDelivery.reset();
    }
    if (mailDelivery.pending && mailDelivery.context!=context) {
        mailDelivery.stop();inputNotice(mailClosedNotice); // The old window is gone: do not touch it.
    }
    if (mailDelivery.pending) {
        if (at<unsigned>(context,0xa00)!=2) mailDelivery.draftOpen=false;
        mailDelivery.expire(GetTickCount());
        if (mailDelivery.finished()) finishMailDelivery(context);
        else {
            if (mailDelivery.draftOpen) mailDraftEnabled(context,false);
            sendNextMail();
        }
    }
    const unsigned owner=mailCharacter(world);
    if(mailRefresh.take(world,owner,mailRefreshView(context,world,owner)))
        // Force the original same-mode refresh, including its native queries,
        // row allocation and normal completion. Never reset an active draft.
        reinterpret_cast<void(__thiscall*)(void*,unsigned,unsigned)>(0x53a670)(context,1,1);
    proposalApprovalTick(context);
    reinterpret_cast<void(__thiscall*)(void*,void*)>(0x539ce0)(context,input);
    if (mailDelivery.pending && mailDelivery.context==context && mailDelivery.draftOpen)
        mailDraftEnabled(context,false);
    // Receive during composition too; applying still requires the list view.
    mailRefresh.observe(world,owner,mailRefreshView(context,world,owner,true));
}

static void __cdecl mailReplyEditor(void* context,const BYTE* record,bool title) {
    try {
        std::wstring text;
        if (!context || !record || !logh::mailReplyText(
            reinterpret_cast<const wchar_t*>(record+(title?0x25a:0x35c)),title,
            at<int>(context,0xa50)==0,text)) return;
        void* widget=at<void*>(context,title?0x2c:0x30);
        if (widget) reinterpret_cast<void(__thiscall*)(void*,void*,const wchar_t*)>(0x505000)(
            at<void*>(context,0x24),widget,text.c_str());
    } catch (...) { /* Leave the cleared editor empty on allocation failure. */ }
}
static void __cdecl mailReplyTitle(void* context,const BYTE* record) { mailReplyEditor(context,record,true); }
static void __cdecl mailReplyBody(void* context,const BYTE* record) { mailReplyEditor(context,record,false); }
static unsigned mailTitleResume=0x53bd72,mailBodyResume=0x53bec6;
static void __declspec(naked) mailReplyTitleBridge() {
    __asm {
        pushfd
        pushad
        push ebx
        push ebp
        call mailReplyTitle
        add esp, 8
        popad
        popfd
        jmp dword ptr [mailTitleResume]
    }
}
static void __declspec(naked) mailReplyBodyBridge() {
    __asm {
        pushfd
        pushad
        push ebx
        push ebp
        call mailReplyBody
        add esp, 8
        popad
        popfd
        jmp dword ptr [mailBodyResume]
    }
}
static void __cdecl mailListTitle(void* list,int row,const BYTE* record) {
    try {
        std::wstring title;
        if (!list || !record || !logh::mailWideText(reinterpret_cast<const wchar_t*>(record+0x25a),
            logh::mailTitleUnits,title)) return;
        title.insert(0,4,L' '); // Original list indentation at 00788a00.
        reinterpret_cast<void(__thiscall*)(void*,void*,const wchar_t*,int,int)>(0x505b50)(
            at<void*>(list,0x18),at<void*>(list,0x20),title.c_str(),row,1);
    } catch (...) { }
}
static unsigned mailReadListResume=0x53b0d9,mailRefreshListResume=0x53c525;
static void __declspec(naked) mailReadListBridge() {
    __asm {
        pushfd
        pushad
        push eax
        mov eax, dword ptr [esp+0x28c] // Original ESP+264: row argument.
        push eax
        mov eax, dword ptr [esp+0x40]  // Original ESP+14: native list.
        push eax
        call mailListTitle
        add esp, 12
        popad
        popfd
        jmp dword ptr [mailReadListResume]
    }
}
static void __declspec(naked) mailRefreshListBridge() {
    __asm {
        pushfd
        pushad
        push ebp
        push ebx
        mov eax, dword ptr [esp+0x44] // Original ESP+18: native list.
        push eax
        call mailListTitle
        add esp, 12
        popad
        popfd
        mov esi, dword ptr [esp+0x18] // Also needed by the original date column.
        jmp dword ptr [mailRefreshListResume]
    }
}

struct MailSendFrame {
    const std::wstring& title;
    const std::wstring& body;
    MailSendFrame* previous;
};
static thread_local MailSendFrame* mailSendFrame=nullptr;
static thread_local bool mailSendRejected=false;
static thread_local unsigned mailSendCalls=0;
static thread_local const wchar_t* mailSendNotice=nullptr;
static BYTE rejectMailInput(const wchar_t* notice) {
    mailSendRejected=true;
    if (!mailSendNotice) mailSendNotice=notice;
    return 0;
}
static void __cdecl mailTitlePool(void* pool,const char* text,int count) {
    if (mailSendFrame)
        reinterpret_cast<void(__cdecl*)(void*,const wchar_t*,int)>(0x4ea8b0)(pool,mailSendFrame->title.c_str(),count);
    else reinterpret_cast<void(__cdecl*)(void*,const char*,int)>(0x4eaaf0)(pool,text,count);
}
static void __cdecl mailBodyPool(void* pool,const char* text,int count) {
    if (mailSendFrame)
        reinterpret_cast<void(__cdecl*)(void*,const wchar_t*,int)>(0x4ea8b0)(pool,mailSendFrame->body.c_str(),count);
    else reinterpret_cast<void(__cdecl*)(void*,const char*,int)>(0x4eaaf0)(pool,text,count);
}
static BYTE __cdecl sendMailInput(unsigned sender,unsigned recipient,const char* const* title,const char* const* body) {
    // The native callers ignore the return value. Keep a rejected draft open
    // at their two subsequent mode-change calls instead of silently truncating.
    ++mailSendCalls;
    if (mailSendRejected) return rejectMailInput(mailRequestNotice);
    std::wstring wideTitle,wideBody;
    try {
        if (!sender || sender>0x7fefffff || !recipient || recipient>0x7fefffff || !mailEditorContext)
            return rejectMailInput(mailRecipientNotice);
        void* world=*reinterpret_cast<void**>(0x7ccffc);
        if (!title || !body || !logh::mailInputText(*title,logh::mailTitleUnits,wideTitle))
            return rejectMailInput(mailTextNotice);
        // A restored draft sends its remembered body, whatever line breaks the CD has added to it since.
        if (!logh::mailInputText(*body,logh::mailBodyUnits,wideBody) && (!logh::inputFragment(*body,wideBody) ||
            !mailDelivery.same(world,sender,wideTitle,wideBody))) return rejectMailInput(mailTextNotice);
        if (mailDelivery.pending && !mailDelivery.collecting) return rejectMailInput(mailRequestNotice);
        // Sending starts at the next tick, when everyone of this press is known. A person who does not fit leaves the
        // press incomplete, so the draft stays open.
        if (mailDelivery.add(mailEditorContext,world,sender,recipient,wideTitle,wideBody)) return 1;
        return mailDelivery.pending ? 0 : rejectMailInput(mailRequestNotice);
    } catch (...) { return rejectMailInput(mailRequestNotice); }
}
static BYTE sendMailRecord(unsigned sender,unsigned recipient,const char* const* title,const char* const* body,
    const std::wstring& wideTitle,const std::wstring& wideBody) {
    MailSendFrame frame={wideTitle,wideBody,mailSendFrame};
    struct RestoreFrame {
        MailSendFrame* previous;
        ~RestoreFrame() { mailSendFrame=previous; }
    } restore={frame.previous};
    mailSendFrame=&frame;
    // Original constructors, copies, selector 4c and destructors; the verified
    // final send call only tags request ID/ref with the replacement-server key.
    return reinterpret_cast<BYTE(__cdecl*)(unsigned,unsigned,const char* const*,const char* const*)>(0x4b4b60)(
        sender,recipient,title,body);
}
static void __fastcall finishMailInput(void* context,void*,unsigned mode,unsigned option) {
    const unsigned calls=mailSendCalls;const wchar_t* notice=mailSendNotice;
    mailSendCalls=0;mailSendNotice=nullptr;
    if (mailSendRejected || !calls) {
        // No call at all: the chosen office has no holder but oneself, or no recipient was chosen. The CD would
        // close the editor here as if the mail had been sent.
        mailSendRejected=false;mailDelivery.cancel();
        inputNotice(calls ? (notice ? notice : mailRequestNotice) : mailRecipientNotice);
        return;
    }
    if (mailDelivery.collecting && mailDelivery.context==context) {
        mailDelivery.collecting=false;
        mailDelivery.mode=mode;mailDelivery.option=option;
        mailDraftEnabled(context,false);return;
    }
    reinterpret_cast<void(__thiscall*)(void*,unsigned,unsigned)>(0x53a670)(context,mode,option);
}
static const char* __fastcall mailDefaultTitle(void* catalogue,void*,unsigned table,unsigned index) {
    const char* original=reinterpret_cast<const char*(__thiscall*)(void*,unsigned,unsigned)>(0x522010)(catalogue,table,index);
    static thread_local std::string converted;
    try {
        std::wstring text;
        if (table==0x16 && index==0x4b) text=L"(제목 없음)";
        else if (!logh::japaneseFragment(original,text)) { mailSendRejected=true;return ""; }
        BOOL loss=FALSE;
        int bytes=WideCharToMultiByte(CP_ACP,WC_NO_BEST_FIT_CHARS,text.c_str(),-1,nullptr,0,nullptr,&loss);
        if (bytes<=0 || loss) { mailSendRejected=true;return ""; }
        converted.resize(static_cast<size_t>(bytes));
        if (WideCharToMultiByte(CP_ACP,WC_NO_BEST_FIT_CHARS,text.c_str(),-1,&converted[0],bytes,nullptr,&loss)!=bytes || loss)
            { mailSendRejected=true;return ""; }
        return converted.c_str(); // Immediately copied by native CString assignment.
    } catch (...) { mailSendRejected=true;return ""; }
}
static BYTE __stdcall mailLineLeadByte(const char* text) {
    return text && IsDBCSLeadByteEx(CP_ACP,static_cast<BYTE>(*text)) ? 1 : 0;
}
static BYTE __cdecl messengerInputPool(void* pool,const char* text,int count) {
    try {
        std::wstring wide;
        if (count!=-1 || !logh::mailInputText(text,logh::mailBodyUnits,wide)) {inputNotice(messengerTextNotice);return 0;}
        messengerDraft.sent(*reinterpret_cast<void**>(0x7ccffc),wide);
        reinterpret_cast<void(__cdecl*)(void*,const wchar_t*,int)>(0x4ea8b0)(pool,wide.c_str(),count);
        return 1;
    } catch (...) { return 0; }
}
static unsigned messengerEnterCleanup=0x543da1,messengerButtonCleanup=0x543f67;
static void __declspec(naked) messengerEnterBridge() {
    __asm {
        push dword ptr [esp+12]
        push dword ptr [esp+12]
        push dword ptr [esp+12]
        call messengerInputPool
        add esp, 12
        test al, al
        jz rejected
        ret
    rejected:
        add esp, 16 // Return address and three pending cdecl arguments.
        jmp dword ptr [messengerEnterCleanup]
    }
}
static void __declspec(naked) messengerButtonBridge() {
    __asm {
        push dword ptr [esp+12]
        push dword ptr [esp+12]
        push dword ptr [esp+12]
        call messengerInputPool
        add esp, 12
        test al, al
        jz rejected
        ret
    rejected:
        add esp, 16
        jmp dword ptr [messengerButtonCleanup]
    }
}
static void __cdecl messengerReceived(void* context) {
    try {
        BYTE* world=*reinterpret_cast<BYTE**>(0x7ccffc);
        void* widget=at<void*>(context,0x30);
        std::wstring body;
        if (!world || !widget || !logh::mailWideText(reinterpret_cast<const wchar_t*>(world+0x485f76),
            logh::mailBodyUnits,body)) return;
        auto append=reinterpret_cast<void(__thiscall*)(void*,void*,const wchar_t*)>(0x503610);
        void* gui=at<void*>(context,0x10);
        // Keep native backspace/indent/newline controls and Unicode name/body.
        append(gui,widget,L"\b\b");
        append(gui,widget,reinterpret_cast<const wchar_t*>(world+0x485e56));
        append(gui,widget,L"：\n　");
        append(gui,widget,L"\b\b");
        append(gui,widget,body.c_str());
        append(gui,widget,L"\n\n");
    } catch (...) { }
}
static unsigned messengerReceivedResume=0x5437af;
static void __declspec(naked) messengerReceivedBridge() {
    __asm {
        pushfd
        pushad
        push ebp
        call messengerReceived
        add esp, 4
        popad
        popfd
        jmp dword ptr [messengerReceivedResume]
    }
}
// The CD branches here for an away peer even when 00545a90 found no call slot.
// Keep valid call/accept behavior and return through its existing cleanup for null.
static unsigned messengerSlotResume=0x545508,messengerSlotCleanup=0x545617;
static void __declspec(naked) messengerCallSlotBridge() {
    __asm {
        test eax, eax
        jz missing
        mov ecx, dword ptr [eax]
        cmp ecx, -1
        jmp dword ptr [messengerSlotResume]
    missing:
        jmp dword ptr [messengerSlotCleanup]
    }
}
struct MailTextPatch { unsigned address; BYTE size; BYTE expected[6]; const void* target; bool call; };
#define MAIL_TARGET(function) reinterpret_cast<const void*>(&function)
static const MailTextPatch mailTextPatches[]={
    {0x53bc5e,6,{0x8d,0x83,0x5a,0x02,0,0},MAIL_TARGET(mailReplyTitleBridge),false},
    {0x53bd83,6,{0x81,0xc3,0x5c,0x03,0,0},MAIL_TARGET(mailReplyBodyBridge),false},
    {0x53b035,6,{0x81,0xc1,0x5a,0x02,0,0},MAIL_TARGET(mailReadListBridge),false},
    {0x53c4b6,6,{0x8d,0x95,0x5a,0x02,0,0},MAIL_TARGET(mailRefreshListBridge),false},
    {0x539ead,5,{0xe8,0xae,0xac,0xf7,0xff},MAIL_TARGET(sendMailInput),true},
    {0x53a3c7,5,{0xe8,0x94,0xa7,0xf7,0xff},MAIL_TARGET(sendMailInput),true},
    {0x4b4bb3,5,{0xe8,0x38,0x5f,0x03,0},MAIL_TARGET(mailTitlePool),true},
    {0x4b4bc9,5,{0xe8,0x22,0x5f,0x03,0},MAIL_TARGET(mailBodyPool),true},
    {0x539f5f,5,{0xe8,0x0c,0x07,0,0},MAIL_TARGET(finishMailInput),true},
    {0x53a44b,5,{0xe8,0x20,0x02,0,0},MAIL_TARGET(finishMailInput),true},
    {0x539e82,5,{0xe8,0x89,0x81,0xfe,0xff},MAIL_TARGET(mailDefaultTitle),true},
    {0x53a38b,5,{0xe8,0x80,0x7c,0xfe,0xff},MAIL_TARGET(mailDefaultTitle),true},
    {0x53ced2,5,{0xe8,0x89,0,0,0},MAIL_TARGET(mailLineLeadByte),true},
    {0x543d14,5,{0xe8,0xd7,0x6d,0xfa,0xff},MAIL_TARGET(messengerEnterBridge),true},
    {0x543ed8,5,{0xe8,0x13,0x6c,0xfa,0xff},MAIL_TARGET(messengerButtonBridge),true},
    {0x5436b3,6,{0x81,0xc2,0x76,0x5f,0x48,0},MAIL_TARGET(messengerReceivedBridge),false},
    {0x545503,5,{0x8b,0x08,0x83,0xf9,0xff},MAIL_TARGET(messengerCallSlotBridge),false},
    {0x53bc20,5,{0xe8,0xcb,0xf0,0xfa,0xff},MAIL_TARGET(displayNameCString),true},
    {0x4fd32f,5,{0xe8,0xac,0xc9,0x03,0},MAIL_TARGET(mailEditorTick),true},
    {0x4b4c93,5,{0xe8,0x08,0x2c,0,0},MAIL_TARGET(mailNativeSend),true},
    {0x4fd368,5,{0xe8,0x03,0x62,0x04,0},MAIL_TARGET(messengerTick),true}
};
#undef MAIL_TARGET
static bool installMailInput() {
    const BYTE visible[]={0x8b,0x41,0x24,0x85,0xc0};
    const BYTE mode[]={0x55,0x56,0x8b,0xf1};
    const BYTE queue[]={0x8b,0x41,0x04,0x8b,0x44,0x81,0x08,0xc3};
    if(memcmp(reinterpret_cast<void*>(0x5357f0),visible,sizeof(visible)) ||
        memcmp(reinterpret_cast<void*>(0x53a670),mode,sizeof(mode)) ||
        memcmp(reinterpret_cast<void*>(0x53d090),queue,sizeof(queue)))return false;
    const BYTE oldCleanup[]={0x8d,0x4c,0x24,0x24},newCleanup[]={0xeb,0x12,0x90,0x90};
    if (memcmp(reinterpret_cast<void*>(0x53c54f),oldCleanup,sizeof(oldCleanup))) return false;
    for (const auto& row:mailTextPatches)
        if (memcmp(reinterpret_cast<void*>(row.address),row.expected,row.size)) return false;
    for (const auto& row:mailTextPatches) {
        BYTE replacement[6]={static_cast<BYTE>(row.call?0xe8:0xe9),0,0,0,0,0x90};
        *reinterpret_cast<LONG*>(replacement+1)=static_cast<LONG>(static_cast<const BYTE*>(row.target)-
            reinterpret_cast<const BYTE*>(row.address)-5);
        if (!patchBytes(reinterpret_cast<void*>(row.address),row.expected,replacement,row.size)) return false;
    }
    // Refresh-list title no longer creates its temporary CString. Skip its
    // paired destructor/state write; the original date-column code still runs.
    return patchBytes(reinterpret_cast<void*>(0x53c54f),oldCleanup,newCleanup,sizeof(oldCleanup));
}
