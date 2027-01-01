// Catalogue lookups whose group number does not match this constmsg.dat, and the unit commander card's row name.
// Author: Peppone Choi.
#pragma once
#include <windows.h>
#include "catalogue_group_data.h"

static int __cdecl officeCardName(int department,void* person) {
    const int native=reinterpret_cast<int(__thiscall*)(void*,int)>(0x4c8c40)(reinterpret_cast<void*>(0x7cd048),department);
    if (native!=1) return native;
    const unsigned id=reinterpret_cast<unsigned(__thiscall*)(void*)>(0x4b5ba0)(person);
    return logh::officeCardNameKind(native,department,
        reinterpret_cast<const BYTE*(__thiscall*)(void*,unsigned)>(0x4c9340)(reinterpret_cast<void*>(0x7cd048),id));
}
static void __declspec(naked) officeCardListName() {
    // The list keeps the person at [esp+14] before the argument push: +4 for the argument, +4 for this return.
    __asm {
        mov eax, dword ptr [esp+1ch]
        push eax
        push dword ptr [esp+8]
        call officeCardName
        add esp, 8
        ret 4
    }
}
static void __declspec(naked) officeCardDetailName() {
    __asm {
        push ebx
        push dword ptr [esp+8]
        call officeCardName
        add esp, 8
        ret 4
    }
}
struct OfficeCardNameCall { unsigned call; void (*thunk)(); };
static const OfficeCardNameCall officeCardNameCalls[]={{0x4f69fa,officeCardListName},{0x4f5d8e,officeCardDetailName}};
static bool installCatalogueGroups() {
    for (const auto& row : logh::catalogueGroupPushes) {
        const BYTE expected[2]={0x6a,row.native},replacement[2]={0x6a,row.held};
        if (!patchBytes(reinterpret_cast<void*>(row.push),expected,replacement,2)) return false;
    }
    for (const auto& row : officeCardNameCalls) {
        BYTE expected[5]={0xe8},replacement[5]={0xe8};
        *reinterpret_cast<LONG*>(expected+1)=static_cast<LONG>(0x4c8c40-row.call-5);
        *reinterpret_cast<LONG*>(replacement+1)=static_cast<LONG>(reinterpret_cast<const BYTE*>(row.thunk)-
            reinterpret_cast<const BYTE*>(row.call)-5);
        if (!patchBytes(reinterpret_cast<void*>(row.call),expected,replacement,5)) return false;
    }
    return true;
}
