// One personal mail at a time; the native editor remains the draft. An office recipient (00539d57) is every current
// holder: the CD sends the same text once per person in one tick, so they wait here for their turn.
// Author: Peppone Choi. Pure state: sockets, clock and widgets live in mail_input.h.
#pragma once
#include <string>
#include <utility>
#include <vector>

namespace logh {
struct MailDelivery {
    /** One request number per recipient of a letter. The server stores a number once and answers a repeat with the
     * stored mail (Communication.send), so an unanswered or refused person can be asked again without a second copy. */
    struct Attempt {unsigned recipient,high,low;bool stored;};
    static constexpr unsigned answerWait=20000; // Milliseconds of GetTickCount.
    static constexpr size_t maximum=100;
    // The letter and everyone it was sent to. Kept after a partial failure until the text changes or all have it.
    void* world=nullptr;
    unsigned sender=0;
    std::wstring title,body;
    std::vector<Attempt> attempts;
    std::vector<unsigned> wanted; // Everyone ever chosen for this letter, also those not asked yet.
    // The current press of the send button.
    void* context=nullptr;
    std::vector<unsigned> recipients;
    size_t position=0;
    unsigned mode=1,option=0,sentAt=0;
    bool pending=false,collecting=false,draftOpen=false,waiting=false;
    bool incomplete=false,unanswered=false;
    std::wstring reason; // The server's last refusal, for one combined notice.

    /** 0053ce40 breaks lines at 76 cells on every send, so a restored draft gains line breaks: they do not make a new letter. */
    static bool sameText(const std::wstring& a,const std::wstring& b) {
        size_t i=0,j=0;
        for(;;) {
            while(i<a.size() && a[i]==L'\n')++i;
            while(j<b.size() && b[j]==L'\n')++j;
            if(i==a.size() || j==b.size())return i==a.size() && j==b.size();
            if(a[i++]!=b[j++])return false;
        }
    }
    Attempt* attempt(unsigned to) {
        for(auto& row:attempts)if(row.recipient==to)return &row;
        return nullptr;
    }
    bool holds(unsigned to) {const auto row=attempt(to);return row && row->stored;}
    /** The remembered letter again. Checked before the length limit: added line breaks may push a restored draft over it. */
    bool same(void* session,unsigned from,const std::wstring& subject,const std::wstring& text) const {
        return session && world==session && sender==from && title==subject && sameText(body,text);
    }
    /** One recipient of a press. False: this person is not part of it, and the draft must stay open. */
    bool add(void* editor,void* session,unsigned from,unsigned to,const std::wstring& subject,const std::wstring& text) {
        if(!editor || !session || !from || !to)return false;
        if(!pending) {
            if(!same(session,from,subject,text)) {
                std::wstring nextTitle=subject,nextBody=text;
                attempts.clear();wanted.clear();world=session;sender=from;title.swap(nextTitle);body.swap(nextBody);
            }
            recipients.clear();position=0;reason.clear();context=editor;mode=1;option=0;
            pending=collecting=draftOpen=true;waiting=incomplete=unanswered=false;
        } else if(!collecting)return false; // The previous press still runs; it is not affected.
        else if(context!=editor || !same(session,from,subject,text)) {
            incomplete=true;return false;
        }
        bool known=false;
        for(unsigned id:wanted)known=known || id==to;
        if(!known)wanted.push_back(to);
        if(holds(to))return true; // Already has this very letter.
        for(unsigned id:recipients)if(id==to)return true;
        if(recipients.size()>=maximum) {incomplete=true;return false;}
        recipients.push_back(to);return true;
    }
    /** Drops a press of which nothing was sent yet. */
    void cancel() {if(collecting)stop();}
    /** Ends the press but remembers the letter, so a late answer still counts. */
    void stop() {
        pending=collecting=draftOpen=waiting=false;context=nullptr;recipients.clear();position=0;
    }
    unsigned recipient() const {return position<recipients.size()?recipients[position]:0;}
    bool ready() const {return pending && !collecting && !waiting && position<recipients.size();}
    bool finished() const {return pending && !collecting && !waiting && position>=recipients.size();}
    /** Starts the next recipient. The offered number is used only for a person who has none yet. */
    const Attempt* send(unsigned high,unsigned low,unsigned now) {
        if(!ready())return nullptr;
        auto row=attempt(recipient());
        if(!row) {
            if(high==0xffffffff || !(high&0x80000000))return nullptr;
            attempts.push_back({recipient(),high,low,false});row=&attempts.back();
        }
        waiting=true;sentAt=now;return row;
    }
    /** Nobody further is asked in this press. */
    void giveUp() {incomplete=true;waiting=false;position=recipients.size();}
    /** No answer: the connection is in doubt, so the rest is not sent either. True once. */
    bool expire(unsigned now) {
        if(!pending || !waiting || now-sentAt<answerWait)return false;
        unanswered=true;giveUp();return true;
    }
    void accepted(void* session,unsigned from,unsigned to,unsigned reference) {
        if(!session || world!=session || sender!=from)return;
        const auto row=attempt(to);
        if(!row || row->low!=reference)return;
        row->stored=true; // Also when the answer is late.
        if(pending && waiting && recipient()==to) {waiting=false;++position;}
    }
    void rejected(void* session,unsigned type,const std::wstring& text=std::wstring()) {
        // 0500 has no request number. Only one personal send may be waiting on this UI thread; should it belong to an
        // expired one, the wrongly skipped person keeps the number and is asked again with it.
        if(pending && waiting && world==session && type==0x0f10) {waiting=false;++position;reason=text;}
    }
    /** The draft may close only when everyone of this press has the letter. */
    bool complete() {
        if(!finished() || incomplete)return false;
        for(unsigned id:recipients)if(!holds(id))return false;
        return true;
    }
    /** A complete press of which nobody was asked: everyone chosen already has the letter. */
    bool repeated() {return complete() && recipients.empty();}
    /** After a complete press. Once everyone ever chosen has the letter, the same text is a new one; until then it is
     * remembered, so a later press for the rest does not reach the others twice. */
    void settle() {
        bool all=true;
        for(unsigned id:wanted)all=all && holds(id);
        if(all)reset();else stop();
    }
    /** A new entry into the game, possibly another session: ask the server again, with the same numbers. It answers
     * a number it has stored without a second copy. */
    void reconnected() {
        for(auto& row:attempts)row.stored=false;
        if(pending && !collecting) {unanswered=true;giveUp();}
    }
    unsigned delivered() const {
        unsigned count=0;
        for(const auto& row:attempts)if(row.stored)++count;
        return count;
    }
    /** What the sender must know after an incomplete press; empty when the server's own refusal says it all. */
    std::wstring notice() const {
        const unsigned count=delivered();
        std::wstring text;
        if(count)text=L"이미 "+std::to_wstring(count)+L"명에게 전달했습니다. 같은 글을 다시 보내면 받지 못한 사람에게만 보냅니다.";
        else if(unanswered)text=L"같은 글을 다시 보내도 한 번만 전달됩니다.";
        else if(reason.empty())text=L"편지를 보내지 못했습니다. 작성한 내용은 그대로 있습니다. 잠시 뒤 다시 보내 주세요.";
        else return text;
        if(unanswered)text=L"응답이 없어 전달 여부를 확인하지 못했습니다. "+text;
        else if(!reason.empty() && text.size()+1+reason.size()<=126)text+=L" "+reason;
        return text;
    }
    void reset() { *this=MailDelivery{}; }
};
}
