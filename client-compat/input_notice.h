// Tell the user why a typed text was not sent. Author: Peppone Choi.
#pragma once

// Same record, windows and event as the CD's own NotifyInvalidMessage (004bc5dc), which the server also uses for its
// refusals. Nothing is sent and no waiting command is released.
static void inputNotice(const wchar_t* text) {
    auto world=*reinterpret_cast<BYTE**>(0x7ccffc);
    auto scene=*reinterpret_cast<BYTE**>(0x2215e2c);
    if(!world || !scene || !text)return;
    const int mode=at<int>(scene,0);
    void* windows=at<void*>(scene,0xc);
    if((mode!=1 && mode!=2) || !windows)return;
    BYTE* record=world+0x448600;
    unsigned length=0;
    while(length<126 && text[length])++length;
    memset(record,0,4);
    at<BYTE>(record,3)=static_cast<BYTE>(length+1);
    memcpy(record+4,text,length*sizeof(wchar_t));
    at<wchar_t>(record,4+length*sizeof(wchar_t))=0;
    BYTE event[0x34]={};
    at<unsigned>(event,0x2c)=0x500;at<void*>(event,0x30)=record;
    for(int id:{0x6f,9}) {
        if(id==0x6f && mode!=2)continue;
        void* window=reinterpret_cast<void*(__thiscall*)(void*,int)>(0x50cf40)(windows,id);
        if(!window)continue;
        void* frame=reinterpret_cast<void*(__thiscall*)(void*,int,int)>(0x502780)(window,0,0);
        reinterpret_cast<void(__thiscall*)(void*,int,void*,const void*)>(0x501e30)(window,0x17,frame,event);
    }
}
