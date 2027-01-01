// The CD clears its messenger editor as soon as a line is sent. Keep that line until the server's answer is known.
// Author: Peppone Choi. Pure state: the editor lives in mail_input.h.
#pragma once
#include <string>

namespace logh {
struct MessengerDraft {
    void* context=nullptr;
    void* world=nullptr;
    std::wstring text;
    void sent(void* editor,void* session,const std::wstring& line) {context=editor;world=session;text=line;}
    /** The refused line, once, for the session that sent it. Anything typed since then is left alone by the caller. */
    bool rejected(void* session,unsigned type,std::wstring& line) {
        if(type!=0x0f0f || !context || !session || session!=world || text.empty())return false;
        line.swap(text);text.clear();return true;
    }
};
}
