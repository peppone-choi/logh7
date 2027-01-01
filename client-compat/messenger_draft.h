// The CD clears its messenger editor as soon as a line is sent. Keep each line until the server's answer is known.
// Author: Peppone Choi. Pure state: the editor lives in mail_input.h.
#pragma once
#include <deque>
#include <string>

namespace logh {
struct MessengerDraft {
    void* world=nullptr;
    unsigned owner=0;
    std::deque<std::wstring> lines; // Sent and unanswered, oldest first; the server answers in this order.
    std::wstring refused,shown;     // To be put back at the next window tick; last text put back.
    /** Every window tick: another session object, character or none at all ends the remembered lines. */
    void observe(void* session,unsigned character) {
        if(session && character && session==world && character==owner)return;
        *this=MessengerDraft{};
        if(session && character) {world=session;owner=character;}
    }
    void sent(void* session,const std::wstring& line) {
        if(world!=session) {*this=MessengerDraft{};world=session;}
        if(lines.size()>=64)lines.pop_front();
        lines.push_back(line);
    }
    /** The server returns an accepted line to its sender. A line that never left the client is skipped with it. */
    void accepted(void* session,const std::wstring& line) {
        if(!session || session!=world)return;
        for(size_t i=0;i<lines.size();++i)if(lines[i]==line) {
            lines.erase(lines.begin(),lines.begin()+static_cast<std::ptrdiff_t>(i)+1);return;
        }
    }
    void rejected(void* session,unsigned type) {
        if(type!=0x0f0f || !session || session!=world || lines.empty())return;
        if(!refused.empty())refused+=L' ';
        refused+=lines.front();lines.pop_front();
    }
    /** The text for the live editor holding [typed]. Anything the user typed since then is left alone. */
    bool restore(void* session,const std::wstring& typed,std::wstring& text) {
        if(!session || session!=world) {*this=MessengerDraft{};return false;}
        if(refused.empty())return false;
        std::wstring value;value.swap(refused);
        if(!typed.empty()) {
            if(typed!=shown)return false;
            value=shown+L' '+value; // Several refused lines come back together.
        }
        if(value.size()>511)return false;
        shown=value;text.swap(value);return true;
    }
    void closed() {refused.clear();shown.clear();}
};
}
