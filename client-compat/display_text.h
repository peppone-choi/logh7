// Lossless names inside display-only native ANSI CStrings. Author: Peppone Choi.
// These escaped segments never replace input, network or saved strings.
#pragma once
#include "korean_text.h"
#include <string>
#include <cstring>
#include <cwchar>

namespace logh {
static constexpr unsigned displayNameUnits=28;
static constexpr char displayNamePrefix[]="\x1eL7U:";
static constexpr wchar_t wideDisplayNamePrefix[]=L"\x1eL7U:";
inline bool validDisplayUnits(const std::wstring& text) {
    for (size_t i=0;i<text.size();++i) {
        unsigned ch=static_cast<unsigned>(text[i]);
        if (!ch || ch>0xffff || (ch>=0xdc00 && ch<=0xdfff)) return false;
        if (ch>=0xd800 && ch<=0xdbff) {
            if (++i==text.size() || text[i]<0xdc00 || text[i]>0xdfff) return false;
        }
    }
    return true;
}
inline bool storeDisplayName(const wchar_t* text,std::string& result,unsigned capacity=displayNameUnits) {
    if (!text || !capacity || capacity>displayNameUnits) return false;
    std::wstring original;
    unsigned i=0;
    for (;i<capacity && text[i];++i) original+=text[i];
    // The supported native name fields include their NUL in this bound.
    // Leave longer/unavailable fields to the original conversion.
    if (i==capacity || !validDisplayUnits(original)) return false;
    static constexpr char digits[]="0123456789ABCDEF";
    std::string stored(displayNamePrefix);
    for (wchar_t ch:original) {
        unsigned unit=static_cast<unsigned>(ch);
        for (int shift=12;shift>=0;shift-=4) stored+=digits[(unit>>shift)&15];
    }
    stored+='\x1f';
    result.swap(stored);
    return true;
}
// A text the two forms below cannot hold whole (longer than a name field, with a letter that has neither a glyph slot nor
// a CP932 form): only such letters are escaped, the rest keeps the resource form. The result never exceeds the size those
// forms already reach (58 bytes for a name, two bytes a unit otherwise); past that, and for a lone surrogate, the letter
// becomes '?'. Without this the whole text went through the ACP and came back as half-width kana.
inline void narrowMixedText(const std::wstring& text,std::string& out) {
    static constexpr char digits[]="0123456789ABCDEF";
    std::string encoded;
    size_t remaining=0;                  // bytes the letters still to come take at least
    auto plain=[&](size_t i) {return encodeKoreanResource(text.substr(i,1).c_str(),encoded);};
    for (size_t i=0;i<text.size();++i) remaining+=plain(i) ? encoded.size() : 1;
    const size_t limit=text.size()*2>58 ? text.size()*2 : 58;
    std::string result;
    unsigned open=0;                     // units in the escaped segment being written
    for (size_t i=0;i<text.size();) {
        if (plain(i)) {
            if (open) {result+='\x1f';open=0;}
            result+=encoded;remaining-=encoded.size();++i;continue;
        }
        const size_t units=text[i]>=0xd800 && text[i]<=0xdbff && i+1<text.size() &&
            text[i+1]>=0xdc00 && text[i+1]<=0xdfff ? 2 : 1;
        remaining-=units;
        const bool join=open && open+units<displayNameUnits;
        const size_t size=result.size()+(join ? 0 : (open ? 1 : 0)+sizeof(displayNamePrefix)-1)+4*units+1+remaining;
        if (!validDisplayUnits(text.substr(i,units)) || size>limit) {
            if (open) {result+='\x1f';open=0;}
            result+='?';i+=units;
            continue;
        }
        if (!join) {if (open) result+='\x1f';result+=displayNamePrefix;open=0;}
        for (size_t n=0;n<units;++n) for (int shift=12;shift>=0;shift-=4)
            result+=digits[(static_cast<unsigned>(text[i+n])>>shift)&15];
        open+=static_cast<unsigned>(units);i+=units;
    }
    if (open) result+='\x1f';
    out.swap(result);
}
// A runtime (not catalogue) wide text narrowed for the CD's CP932 decode. False leaves ASCII text native.
// The escaped form takes four bytes a unit, so it is limited to the 13 units of a native name field: some callers copy
// the narrow name into a 128-byte stack array (namecard question).
static constexpr unsigned runtimeNameUnits=14;
inline bool narrowRuntimeName(const wchar_t* text,std::string& out) {
    if (!hasWideText(text)) return false;
    if (!encodeKoreanResource(text,out) && !storeDisplayName(text,out,runtimeNameUnits)) narrowMixedText(text,out);
    return true;
}
// A UTF-16 name for a native "%s" ANSI format, which reads char*. ASCII is copied.
inline const char* formatNameArgument(const wchar_t* name,std::string& out) {
    if (name && narrowRuntimeName(name,out)) return out.c_str();
    out.clear();
    for (;name && *name;++name) out+=static_cast<char>(*name);
    return out.c_str();
}
inline int displayHex(wchar_t ch) {
    if (ch>=L'0' && ch<=L'9') return ch-L'0';
    if (ch>=L'A' && ch<=L'F') return ch-L'A'+10;
    return -1;
}
inline bool restoreDisplayNames(std::wstring& text) {
    std::wstring result;
    bool changed=false;
    const size_t prefix=sizeof(wideDisplayNamePrefix)/sizeof(wchar_t)-1;
    for (size_t i=0;i<text.size();) {
        if (text.compare(i,prefix,wideDisplayNamePrefix)) {result+=text[i++];continue;}
        changed=true;i+=prefix;
        std::wstring name;
        while (i<text.size() && text[i]!=L'\x1f') {
            if (name.size()>=displayNameUnits-1 || text.size()-i<4) return false;
            unsigned unit=0;
            for (unsigned digit=0;digit<4;++digit) {
                int value=displayHex(text[i++]);
                if (value<0) return false;
                unit=(unit<<4)|static_cast<unsigned>(value);
            }
            name+=static_cast<wchar_t>(unit);
        }
        if (i==text.size() || !validDisplayUnits(name)) return false;
        ++i;result+=name;
    }
    if (changed) text.swap(result);
    return changed;
}
inline bool restoreDisplayNames(wchar_t* text) {
    if (!text) return false;
    std::wstring decoded(text);
    if (!restoreDisplayNames(decoded)) return false;
    // Every escaped segment shrinks; keep the original allocator and lifetime.
    memcpy(text,decoded.c_str(),(decoded.size()+1)*sizeof(wchar_t));
    return true;
}
}
