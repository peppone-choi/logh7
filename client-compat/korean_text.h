// Resource-only Korean text. ANSI input and UTF-16 network strings stay separate.
// Author: Peppone Choi.
#pragma once
#include "korean_catalog_data.h"
#include <windows.h>
#include <atomic>
#include <cstring>
#include <mutex>
#include <string>

namespace logh {
inline const KoreanResource* koreanResourceEntry(uint64_t key) {
    size_t left=0,right=sizeof(koreanResources)/sizeof(koreanResources[0]);
    while (left<right) {
        const size_t middle=left+(right-left)/2;
        if (koreanResources[middle].key<key) left=middle+1;
        else right=middle;
    }
    return left<sizeof(koreanResources)/sizeof(koreanResources[0]) && koreanResources[left].key==key
        ? &koreanResources[left] : nullptr;
}
inline const char* koreanResource(unsigned table, unsigned group, unsigned index, const char* original) {
    if (!original || group > 0xffff || index > 0xffff) return original;
    const uint64_t key = (static_cast<uint64_t>(table) << 32) | (group << 16) | index;
    uint64_t hash = 14695981039346656037ULL;
    size_t length = 0;
    for (auto p = reinterpret_cast<const unsigned char*>(original); *p; ++p) {
        hash = (hash ^ *p) * 1099511628211ULL;
        ++length;
    }
    const auto row=koreanResourceEntry(key);
    if (row && row->hash==hash && row->length==length) return row->text;
    return original;
}
inline const char* koreanResource(unsigned group, unsigned index, const char* original) {
    return koreanResource(0,group,index,original);
}
inline const char* koreanStaticResource(const char* original) {
    // Only an exact original-image address and matching bytes can select this
    // table. Identical text in player input or a received heap buffer is kept.
    const auto address=reinterpret_cast<uintptr_t>(original);
    if (address>0xffffffffu) return original;
    return koreanResource(65535,static_cast<unsigned>(address>>16),static_cast<unsigned>(address&0xffff),original);
}
inline const KoreanWideResource* koreanWideEntry(uintptr_t address) {
    size_t left=0,right=sizeof(koreanWideResources)/sizeof(koreanWideResources[0])-1;
    while (left<right) {
        const size_t middle=left+(right-left)/2;
        if (koreanWideResources[middle].address<address) left=middle+1;
        else right=middle;
    }
    const auto& row=koreanWideResources[left];
    return row.address && row.address==address ? &row : nullptr;
}
inline const KoreanWideResource* koreanWideResourceAt(uintptr_t address,const wchar_t* original) {
    const auto row=koreanWideEntry(address);
    if (!row || !original) return nullptr;
    uint64_t hash=14695981039346656037ULL;
    for (unsigned i=0;i<row->units;++i) {
        const unsigned unit=static_cast<unsigned>(original[i]);
        if (!unit || unit>0xffff) return nullptr;
        hash=((hash^(unit&255))*1099511628211ULL);
        hash=((hash^(unit>>8))*1099511628211ULL);
    }
    return !original[row->units] && hash==row->hash ? row : nullptr;
}
inline const KoreanWideResource* koreanWideResource(const wchar_t* original) {
    return koreanWideResourceAt(reinterpret_cast<uintptr_t>(original),original);
}
inline const wchar_t* koreanWideText(const wchar_t* original) {
    const auto row=koreanWideResource(original);
    return row ? row->text : original;
}
// These five original formats contain only narrow string arguments. Never
// walk arbitrary printf arguments (integers/doubles/wide strings differ).
struct KoreanStringFormat { uintptr_t address; uint64_t hash; unsigned bytes,arguments; };
static constexpr KoreanStringFormat koreanStringFormats[]={
    {0x76ccf4,0x11aa7f4d5bedd4d5ULL,4,2},
    {0x771e08,0x07b53d07b4815e69ULL,2,1},
    {0x788a24,0xd8588373263ac73bULL,5,2},
    {0x78c40c,0x7f64b1e64970ca8aULL,28,3},
    {0x7887d0,0x98e0ee7f12a6a7fcULL,24,3}
};
inline unsigned koreanFormatStringArguments(uintptr_t address,const char* format) {
    if (!format) return 0;
    for (const auto& row:koreanStringFormats) {
        if (row.address!=address) continue;
        if (strlen(format)!=row.bytes) return 0;
        uint64_t hash=14695981039346656037ULL;
        for (const auto* p=reinterpret_cast<const unsigned char*>(format);*p;++p)
            hash=(hash^*p)*1099511628211ULL;
        return hash==row.hash ? row.arguments : 0;
    }
    return 0;
}
// CP932 EUDC F040..F9FC carries 1880 private glyphs. The catalogue fixes the first koreanGlyphCount; any other
// Hangul syllable (a player's name, say) takes the next free slot for the life of the process, so encoding and
// restoring stay inverse within the one client that does both.
static constexpr size_t koreanGlyphSlots = 1880;
struct KoreanRuntimeGlyphs { wchar_t glyphs[koreanGlyphSlots-koreanGlyphCount]={}; std::atomic<size_t> count{0}; std::mutex append; };
inline KoreanRuntimeGlyphs& koreanRuntimeGlyphs() { static KoreanRuntimeGlyphs table; return table; }
inline wchar_t koreanGlyphAt(size_t index) {
    if (index < koreanGlyphCount) return koreanGlyphs()[index];
    auto& runtime=koreanRuntimeGlyphs();
    index-=koreanGlyphCount;
    return index<runtime.count.load(std::memory_order_acquire) ? runtime.glyphs[index] : 0;
}
// The slot of [glyph], assigning a runtime slot to an uncatalogued Hangul syllable when [assign]. False when absent/full.
inline bool koreanGlyphIndex(wchar_t glyph,size_t& index,bool assign=true) {
    const wchar_t* glyphs=koreanGlyphs();
    for (index=0;index<koreanGlyphCount;++index) if (glyphs[index]==glyph) return true;
    auto& runtime=koreanRuntimeGlyphs();
    auto find=[&](size_t count) {
        for (size_t i=0;i<count;++i) if (runtime.glyphs[i]==glyph) {index=koreanGlyphCount+i;return true;}
        return false;
    };
    if (find(runtime.count.load(std::memory_order_acquire))) return true;
    if (!assign || glyph<0xac00 || glyph>0xd7a3) return false;
    std::lock_guard<std::mutex> lock(runtime.append);
    const size_t count=runtime.count.load(std::memory_order_relaxed);
    if (find(count)) return true;
    if (koreanGlyphCount+count>=koreanGlyphSlots) return false;
    runtime.glyphs[count]=glyph;runtime.count.store(count+1,std::memory_order_release);
    index=koreanGlyphCount+count;
    return true;
}
inline void restoreKoreanGlyphs(wchar_t* text) {
    if (!text) return;
    for (; *text; ++text) {
        const unsigned index = static_cast<unsigned>(*text)-0xe000u;
        if (index >= koreanGlyphSlots) continue;
        if (const wchar_t glyph=koreanGlyphAt(index)) *text = glyph;
    }
}
inline void restoreKoreanGlyphs(std::wstring& text) {
    if (!text.empty()) restoreKoreanGlyphs(&text[0]);
}
// The catalogue's own form: ASCII stays, glyph n becomes CP932 EUDC (lead 0xf0+n/188, trail 0x40.., 0x7f skipped),
// which the CD decodes to U+E000+n and restoreKoreanGlyphs turns back into Hangul. Kanji, kana and full-width marks in
// the same text keep their exact CP932 form. False when a glyph has no slot and no exact CP932 form.
inline bool hasHangul(const wchar_t* text) {
    if (!text) return false;
    for (; *text; ++text) if (*text>=0xac00 && *text<=0xd7a3) return true;
    return false;
}
inline bool hasWideText(const wchar_t* text) {
    if (!text) return false;
    for (; *text; ++text) if (*text>127) return true;
    return false;
}
inline bool encodeKoreanResource(const wchar_t* text,std::string& out) {
    out.clear();
    if (!text) return false;
    for (; *text; ++text) {
        if (*text<128) {out.push_back(static_cast<char>(*text));continue;}
        size_t n=0;
        if (!koreanGlyphIndex(*text,n)) {
            char native[2];BOOL replaced=FALSE;
            const int size=*text>=0xe000 && *text<=0xf8ff ? 0 :
                WideCharToMultiByte(932,WC_NO_BEST_FIT_CHARS,text,1,native,2,nullptr,&replaced);
            if (size<1 || replaced) return false;
            out.append(native,static_cast<size_t>(size));
            continue;
        }
        unsigned trail=0x40+static_cast<unsigned>(n%188);
        if (trail>=0x7f) ++trail;
        out.push_back(static_cast<char>(0xf0+n/188));out.push_back(static_cast<char>(trail));
    }
    return true;
}
}
