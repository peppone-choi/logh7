// One outstanding personal mail; the native editor remains the draft. An office recipient (00539d57) is every current
// holder: the CD sends the same text once per person in one tick, so the others wait here for their turn.
// Author: Peppone Choi.
#pragma once
#include <string>
#include <utility>
#include <vector>

namespace logh {
struct MailDelivery {
    void* context=nullptr;
    void* world=nullptr;
    unsigned sender=0,recipient=0,requestId=0,requestReference=0;
    unsigned mode=1,option=0,response=0;
    bool pending=false,draftOpen=false;
    bool collecting=false,refused=false;
    std::vector<unsigned> following;
    std::wstring title,body;
    bool begin(void* editor,void* session,unsigned from,unsigned to,unsigned high,unsigned low,
        const std::wstring& subject,const std::wstring& text) {
        if (pending || !editor || !session || !from || !to || high==0xffffffff || !(high&0x80000000)) return false;
        MailDelivery next;
        next.context=editor;next.world=session;next.sender=from;next.recipient=to;
        next.requestId=high;next.requestReference=low;next.title=subject;next.body=text;
        next.pending=true;next.draftOpen=true;next.collecting=true;
        *this=std::move(next);return true;
    }
    /** Another recipient of the same press of the send button. */
    bool follow(void* editor,void* session,unsigned from,unsigned to,const std::wstring& subject,const std::wstring& text) {
        if (!pending || !collecting || context!=editor || world!=session || sender!=from || !to ||
            title!=subject || body!=text || following.size()>=100) return false;
        if (to==recipient) return true;
        for (unsigned id:following) if (id==to) return true;
        following.push_back(to);return true;
    }
    /** After an answer: turns to the next recipient with a fresh request number, or reports that none is left. */
    bool next(unsigned high,unsigned low) {
        if (!pending || !response || following.empty() || high==0xffffffff || !(high&0x80000000)) return false;
        refused=refused || response==2;
        recipient=following.front();following.erase(following.begin());
        requestId=high;requestReference=low;response=0;return true;
    }
    /** The draft may close only when every recipient's mail was stored. */
    bool stored() const { return response==1 && !refused; }
    void accepted(void* session,unsigned from,unsigned to,unsigned reference) {
        if (pending && world==session && sender==from && recipient==to && requestReference==reference) response=1;
    }
    void rejected(void* session,unsigned type) {
        // 0500 has no nonce. Only one personal send may be pending on this UI thread.
        if (pending && world==session && type==0x0f10) response=2;
    }
    void reset() { *this=MailDelivery{}; }
};
}
