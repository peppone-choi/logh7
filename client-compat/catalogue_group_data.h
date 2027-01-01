// Corrected catalogue group numbers and the unit commander card rule, apart from their hooks. Author: Peppone Choi.
#pragma once
#include <windows.h>

namespace logh {
// The EXE numbers the later groups higher than the held 119-group constmsg.dat: five higher for 96..106 and seven
// for 120. flagship_info_groups.h and the group lists in planet_layout.cpp fix other callers; these were left and
// answered NO TABLE or another table's words. Each `push` is the two-byte `6a <group>` before a call to 00522010.
struct CatalogueGroupPush { unsigned push; BYTE native,held; };
static constexpr CatalogueGroupPush catalogueGroupPushes[]={
    // 94: the ordinal prefix of the unit on the person (0054d046) and flagship (0054d81b) sheets, then the duty
    // card window's 職務 (004f512a, 004f63a7), proposal (004f5f2d) and merit-per-day (004f5ea3) labels.
    {0x54d037,0x63,0x5e},{0x54d80c,0x63,0x5e},{0x4f5123,0x63,0x5e},{0x4f639d,0x63,0x5e},{0x4f5ea1,0x63,0x5e},{0x4f5f26,0x63,0x5e},
    // 91: the unit counts by kind (fleet, patrol/ground, transport, lone ship).
    {0x57b493,0x60,0x5b},{0x57b4a7,0x60,0x5b},{0x57b4bb,0x60,0x5b},{0x57b4d2,0x60,0x5b},
    // 99: the star-system suffix after the system name.
    {0x57d7e5,0x68,0x63},
    // 101: the system window's quit, sound and title labels.
    {0x550b97,0x6a,0x65},{0x550bcd,0x6a,0x65},{0x550bf2,0x6a,0x65},
    // 113: the tactical stance list (駐留, 航行, 停泊, 戦闘).
    {0x5138f8,0x78,0x71},{0x51391e,0x78,0x71},{0x513944,0x78,0x71},{0x51396b,0x78,0x71},
    {0x5139ff,0x78,0x71},{0x513a2f,0x78,0x71},{0x513a60,0x78,0x71},{0x513a91,0x78,0x71}};

// 004f69ac (card list) and 004f5d8e (card detail) name a unit commander's card "[unit] post" from the person's own
// unit. When that unit is not in the 100-row grid cache the native branch writes nothing and the row keeps the
// previous row's CString, so several cards read alike. A unit of another kind would be named as well. Answer 2
// ("post" alone, the branch the fortress cards use) for both. Department 11..14 is unit kind 0..3.
inline int officeCardNameKind(int native,int department,const BYTE* unit) {
    if (native!=1) return native;
    return unit && unit[4]==department-11 ? 1 : 2;
}

// Stack adapters for those two calls (thiscall with one argument, so they return with ret 4). They pass the native
// department and the caller's person to the cdecl target. guard_test.cpp calls them with a fake caller stack.
static int (__cdecl* officeCardNameTarget)(int department,void* person)=nullptr;
static void __declspec(naked) officeCardListName() {
    // The list keeps the person at [esp+14] before the argument push: +4 for the argument, +4 for this return.
    __asm {
        mov eax, dword ptr [esp+1ch]
        push eax
        push dword ptr [esp+8]
        call dword ptr [officeCardNameTarget]
        add esp, 8
        ret 4
    }
}
static void __declspec(naked) officeCardDetailName() {
    __asm {
        push ebx
        push dword ptr [esp+8]
        call dword ptr [officeCardNameTarget]
        add esp, 8
        ret 4
    }
}
}
