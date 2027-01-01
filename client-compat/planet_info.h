// Dedicated planet browser. Native GUI and authoritative decoded responses.
// Reconstructed layout; original command dialogs are not borrowed.
// All quantities come from fresh decoded server responses. Author: Peppone Choi.
#pragma once
#include <stdio.h>
#include <stdlib.h>
#include "planet_info_data.h"
#include "planet_units.h"
static bool openStationedOutfit(void* manager,unsigned id,unsigned kind,unsigned power,unsigned number,unsigned base);
static bool stationedOutfitVisible(void* manager);
static bool openOwnOutfit(void* manager);
// The own-outfit window opened from info categories 1/3/5 needs the same per-frame tab driving.
static bool ownOutfitShown=false;
// 0054bb50 hides window 13 after this selection returns when it already exists, so open on the next frame.
static bool ownOutfitPending=false;
static bool updateStationedOutfit(void* manager);
static void closeStationedOutfit(void* manager);
static bool outfitInformationPending();

static struct PlanetInformation {
    void* world;
    void* popup;
    unsigned character, originGrid, grid, ids[4], count, index, page, unitsRevision, unitReturnPage, unitReplyWait, facilitySeen;
    logh::PlanetSystemIndex systems;
    logh::PlanetDirectory directory;
    logh::PlanetPlaces places;
    bool placesReady;
    logh::PlanetOfficeLookup governor,garrison;
    bool directoryVisible, directoryLocal, tactical;
    unsigned directoryRows[350], directoryCount, directoryPage;
    ULONGLONG directorySentAt;
    bool conditionsReady, warehouseReady, warehouseStale, displayed, timeoutShown, detailOpen;
    ULONGLONG requestedAt, acceptAfter;
    BYTE condition[0x180], warehouse[0x300];
} planetInformation = {};
// Outlives planetInformation: a reply can arrive after the window closed or reopened.
static logh::PlanetOfficeWire planetOfficeWire;

#include "planet_window.h"

// Strategy and tactical views have different ready/grid fields. Queries use the
// same authoritative world cache; never borrow the strategy grid during combat.
static unsigned planetInformationGrid(void* world) {
    if (!world || at<BYTE>(world,0x3579cc)) return 5000;
    auto own=at<void*>(world,8);
    if (!own || !at<BYTE>(own,0)) return 5000;
    if (at<BYTE>(world,0x126718)) {
        unsigned grid=at<unsigned>(own,0x320);
        return grid<5000 ? grid : 5000;
    }
    if (!at<BYTE>(world,0x2a58f8) || !at<BYTE>(world,0x2b6a6c)) return 5000;
    return at<unsigned>(world,0x2b6a70);
}

static bool selectPlanetSystem(unsigned grid) {
    auto& info = planetInformation;
    unsigned ids[4] = {}, count = 0;
    const BYTE* bases[4] = {};
    for (unsigned slot = 0; slot < 350; ++slot) {
        auto base = static_cast<const BYTE*>(info.world) + 0x2eb800 + slot * 0x250;
        if (!base[0] || logh::infoWord(base, 8) != 2 || logh::infoShort(base, 0x10) != grid) continue;
        if (count == 4) return false;
        float radius; memcpy(&radius, base + 0x34, sizeof(radius));
        unsigned index = count++;
        while (index) {
            float previous; memcpy(&previous, bases[index - 1] + 0x34, sizeof(previous));
            if (previous <= radius) break;
            bases[index] = bases[index - 1]; ids[index] = ids[index - 1]; --index;
        }
        bases[index] = base;
        ids[index] = logh::infoWord(static_cast<const BYTE*>(info.world), 0x2eb288 + slot * 4);
    }
    info.grid = grid; info.count = count; info.index = info.page = 0;
    memcpy(info.ids, ids, sizeof(ids));
    return true;
}

static void closePlanetInformation() {
    resetFacilityGuide();
    stopPlanetUnits();
    if (planetInformation.detailOpen) closeStationedOutfit(planetWindowManager);
    planetInformation.detailOpen=false;
    if (planetInformation.popup)
        reinterpret_cast<void(__thiscall*)(void*, int)>(0x502ea0)(planetInformation.popup, 0);
    planetInformation.popup = nullptr;
    planetInformation.world = nullptr;
    planetOfficeWire.abandon();
    closeHomeReport();
}

static void requestPlanetInformation() {
    resetFacilityGuide();
    stopPlanetUnits();
    auto& info = planetInformation;
    info.conditionsReady = info.warehouseReady = info.warehouseStale = info.placesReady = info.displayed = false;
    info.places = {};
    info.governor={};info.garrison={};
    planetOfficeWire.abandon();
    info.timeoutShown = false;
    info.page = 0;
    info.requestedAt = GetTickCount64();
    info.acceptAfter = info.requestedAt + 200;
    memset(info.condition, 0, sizeof(info.condition));
    memset(info.warehouse, 0, sizeof(info.warehouse));
    // Preserve the original network serializer and encryption. No CP command.
    struct Query { BYTE count, padding[3]; unsigned ids[4]; } query = {};
    query.count = 1; query.ids[0] = info.ids[info.index];
    auto send = reinterpret_cast<unsigned(__thiscall*)(void*, char, unsigned, const void*)>(0x4b78a0);
    send(info.world, 0, 0x21, &query); // 031e -> 031f conditions
    send(info.world, 0, 0x22, &query); // 0320 -> 0321 institutions/spots
    unsigned warehouse[] = {query.ids[0], 0};
    send(info.world, 0, 0x17, warehouse); // 0326 -> 0327 warehouse
    // A base change or refresh drops the old ticket; an open report view asks again for this base only.
    restartHomeReport();
}
// Explicit 첩보 보고 click: switch between the public details and the stored report of the selected base.
static void togglePlanetReport() {
    auto& info = planetInformation;
    stopPlanetUnits();
    planetWindowTab = 0; info.page = 0;
    // A disabled button may still report a hit; never enter the view without the confirmed capability.
    planetReportView = !planetReportView && info.count > 0 && homeReportAvailable(info.world, info.character);
    restartHomeReport();
    info.displayed = false;
}

// Both callbacks run in the native world dispatcher, after its validated decode
// and copy, on the game thread. Never reuse an earlier query cache on opening.
static void __cdecl receivedPlanetConditions(void* world) {
    receiveSystemAffiliation(world);
    taxConditions(world);
    auto& info = planetInformation;
    if (!info.popup || info.world != world) return;
    auto response = static_cast<BYTE*>(world) + 0x3facf4;
    if (info.directoryVisible && response[0] <= 4) {
        for (unsigned i = 0; i < response[0]; ++i)
            if (info.directory.accept(response + 4 + i * 0x180)) info.displayed = false;
        return;
    }
    if (!info.count) return;
    auto record = logh::findPlanetCondition(static_cast<BYTE*>(world) + 0x3facf4, info.ids[info.index], info.grid);
    // Occupied while open: drop the former owner's officers and stock and ask again from the menu frame.
    if (record && info.conditionsReady && logh::planetOwnerChanged(info.condition,record)) {
        info.governor={};info.garrison={};planetOfficeWire.abandon();
        info.warehouseReady=false;info.warehouseStale=true;info.timeoutShown=false;
        memset(info.warehouse,0,sizeof(info.warehouse));
        if (planetWindowTab==2) info.page=0;
        info.requestedAt=GetTickCount64();
    }
    if (record) { memcpy(info.condition, record, sizeof(info.condition)); info.conditionsReady = true; info.displayed = false; }
}
static logh::FacilityMenuRefresh facilityMenuRefresh;
static bool strategyPlacesWorld(void* world) {
    return world && world==*reinterpret_cast<void**>(0x7ccffc) && !at<BYTE>(world,0x126718) &&
        planetInformationGrid(world)<5000;
}
// A fresh 0321 changes only the current base in 004c4170's strategy copy, then asks the native menu to rebuild.
static void receivedStrategyPlaces(void* world) {
    if (!strategyPlacesWorld(world)) return;
    const unsigned base=at<unsigned>(at<void*>(world,8),0x358);
    if (logh::replaceStrategyPlaces(static_cast<BYTE*>(world)+0x2b7078,static_cast<const BYTE*>(world)+0x3fb2f8,base))
        facilityMenuRefresh.received(world,base);
}
// 004fd2fb calls 005909b0(menu,flag*) every frame with menu=esi+0xab8. After its click
// handling, an open list (root [menu], visible root+4) is rebuilt like opening, with (1,1).
static unsigned __fastcall facilityMenuFrame(void* menu,void*,void* flag) {
    const unsigned result=reinterpret_cast<unsigned(__thiscall*)(void*,void*)>(0x5909b0)(menu,flag);
    if (facilityMenuRefresh.pending) {
        void* world=*reinterpret_cast<void**>(0x7ccffc);
        const bool strategy=strategyPlacesWorld(world);
        auto root=at<BYTE*>(menu,0);
        if (facilityMenuRefresh.due(world,strategy ? at<unsigned>(at<void*>(world,8),0x358) : 0,strategy,
                root && root[4],at<unsigned>(menu,0xa0c),at<unsigned>(menu,0xa28)))
            reinterpret_cast<void(__thiscall*)(void*,int,int)>(0x591970)(menu,1,1);
    }
    return result;
}
static void __cdecl receivedPlanetPlaces(void* world) {
    receivedStrategyPlaces(world);
    auto& info=planetInformation;
    if (!info.popup || info.world!=world || info.directoryVisible || !info.count) return;
    if (info.places.accept(static_cast<const BYTE*>(world)+0x3fb2f8,info.ids[info.index])) {
        info.placesReady=true;info.displayed=false;
    }
}
static void __cdecl receivedPlanetGovernor(void* world) {
    auto response=static_cast<const BYTE*>(world)+0x3d4994;
    // Before any window check: a hidden or closed window must still release the slot.
    if (!planetOfficeWire.settle(logh::infoShort(response,0))) return;
    auto& info=planetInformation;
    if (!info.popup || info.world!=world || info.directoryVisible || !info.count) return;
    auto& office=info.governor.state==logh::PlanetOfficeLookup::waiting ? info.governor : info.garrison;
    office.receive(response,info.ids[info.index]);
    if (office.state!=logh::PlanetOfficeLookup::sending) info.displayed=false;
}
static unsigned placesResume=0x4bdd33;
static void __declspec(naked) planetGovernorCopied() {
    __asm {
        pushfd
        pushad
        push dword ptr [ebp-0x14]
        call receivedPlanetGovernor
        add esp,4
        popad
        popfd
        jmp dword ptr [placesResume]
    }
}
static void __declspec(naked) planetPlacesCopied() {
    __asm {
        pushfd
        pushad
        push edx
        call receivedPlanetPlaces
        add esp,4
        popad
        popfd
        jmp dword ptr [placesResume]
    }
}
static unsigned conditionsResume = 0x4bdd33;
static void __declspec(naked) planetConditionsCopied() {
    __asm {
        pushfd
        pushad
        push eax
        call receivedPlanetConditions
        add esp, 4
        popad
        popfd
        jmp dword ptr [conditionsResume]
    }
}
static void __fastcall receivedPlanetWarehouse(void* world, void*, void* message) {
    outfitWarehouseResponse(world,static_cast<const BYTE*>(message));
    auto& info = planetInformation;
    if (info.popup && info.world == world && info.count &&
        logh::matchingPlanetWarehouse(static_cast<BYTE*>(message), info.ids[info.index])) {
        memcpy(info.warehouse, message, sizeof(info.warehouse));
        info.warehouseReady = true;
        info.displayed = false;
    }
    reinterpret_cast<void(__thiscall*)(void*, void*)>(0x4bef50)(world, message);
}

static void showPlanetInformation() {
    renderPlanetWindow();
    planetInformation.displayed = true;
    if (GetTickCount64() - planetInformation.requestedAt >= 5000) planetInformation.timeoutShown = true;
}
static unsigned planetCountrySeen=0;

static void updatePlanetWarehouse() {
    auto& info=planetInformation;
    if (!info.warehouseStale || !info.count) return;
    info.warehouseStale=false;
    unsigned warehouse[]={info.ids[info.index],0};
    reinterpret_cast<unsigned(__thiscall*)(void*,char,unsigned,const void*)>(0x4b78a0)(info.world,0,0x17,warehouse);
}
static void updatePlanetGovernor() {
    auto& info=planetInformation;
    if (!info.conditionsReady) return;
    using Lookup=logh::PlanetOfficeLookup;
    const auto now=GetTickCount64();
    if (planetOfficeWire.overdue(now)) {
        auto& late=info.governor.state==Lookup::waiting ? info.governor : info.garrison;
        late.state=Lookup::unconfirmed;info.displayed=false;
    }
    if (info.governor.state==Lookup::unstarted || info.garrison.state==Lookup::unstarted) {
        auto offices=logh::planetOfficeKinds(planetBase(info.ids[info.index]),info.condition[4],info.condition[5]);
        if (info.governor.state==Lookup::unstarted) info.governor.start(offices.first);
        if (info.garrison.state==Lookup::unstarted && info.governor.state>=Lookup::ready) info.garrison.start(offices.second);
    }
    auto& office=info.governor.state==Lookup::sending ? info.governor : info.garrison;
    if (office.state!=Lookup::sending) return;
    if (!planetOfficeWire.available(now)) {
        // Held by an abandoned query. A reply here could belong to it, so do not guess.
        if (now-info.requestedAt>=planetOfficeWire.replyLimit) {office.state=Lookup::unconfirmed;info.displayed=false;}
        return;
    }
    unsigned query=logh::planetOfficeQuery(office.card,office.page);
    office.state=Lookup::waiting;
    planetOfficeWire.sent(office.card,now);
    reinterpret_cast<unsigned(__thiscall*)(void*,char,unsigned,const void*)>(0x4b78a0)(info.world,0,0x16,&query);
}
static void updatePlanetDirectory() {
    auto& info=planetInformation;
    auto now=GetTickCount64();
    if (info.directory.pending() && now-info.directorySentAt>=5000) {
        info.directory.expire();info.displayed=false;
    }
    if (info.directory.pending() || now-info.directorySentAt<100) return;
    struct Query { BYTE count,padding[3];unsigned ids[4]; } query={};
    query.count=static_cast<BYTE>(info.directory.begin(query.ids));
    if (!query.count) return;
    info.directorySentAt=now;
    reinterpret_cast<unsigned(__thiscall*)(void*,char,unsigned,const void*)>(0x4b78a0)(info.world,0,0x21,&query);
}

static bool openDirectoryPlanet(unsigned row) {
    auto& info=planetInformation;
    unsigned index=logh::PlanetDirectory::viewRow(info.directoryCount,info.directoryPage,row);
    if (index==info.directoryCount) return false;
    auto entry=info.directory.rows[info.directoryRows[index]];
    if (!selectPlanetSystem(entry.grid)) return false;
    for (unsigned i=0;i<info.count;++i) if (info.ids[i]==entry.id) {
        info.index=i;info.directoryVisible=false;info.directory.cancel();
        requestPlanetInformation();return true;
    }
    return false;
}

static int __cdecl planetInfoMenu(void* gui) {
    pollCountryPaint(*reinterpret_cast<void**>(0x7ccffc));
    pollSpotPortraits(*reinterpret_cast<void**>(0x7ccffc));
    pollOutfitAffiliations(*reinterpret_cast<void**>(0x7ccffc));
    pollTacticalCamps(*reinterpret_cast<void**>(0x7ccffc));
    refreshTacticalRelations(*reinterpret_cast<void**>(0x7ccffc));
    updateTacticalDetectionContext(*reinterpret_cast<void**>(0x7ccffc));
    if(updateSessionEnding(gui))return -1;
    updateCharacterInformation(gui);
    updateOutfitInformation(gui);
    updateOutfitListColumns(gui);
    if (updateGroundWindow()) return -1;
    syncInspectWindow(gui);
    if (updateUnitWindow()) return -1;
    if (updateTaxWindow(gui)) return -1;
    auto& info = planetInformation;
    void* world = *reinterpret_cast<void**>(0x7ccffc);
    if (planetInformationGrid(world)>=5000) resetPlanetUnitConnection();
    if (ownOutfitPending) {
        ownOutfitPending=false;
        ownOutfitShown=openOwnOutfit(gui);
    }
    if (ownOutfitShown) {
        if (updateStationedOutfit(gui)) return -1;
        ownOutfitShown=false;
    }
    if (info.popup) {
        auto character = world ? at<void*>(world, 8) : nullptr;
        if (world != info.world || !character || !at<BYTE>(character, 0) ||
            planetInformationGrid(world) != info.originGrid ||
            (at<BYTE>(world,0x126718)!=0) != info.tactical ||
            at<unsigned>(character, 0x24) != info.character)
            closePlanetInformation();
        else {
            if (info.detailOpen) {
                if (updateStationedOutfit(gui)) return -1;
                info.detailOpen=false;
                unsigned page=info.unitReturnPage;
                requestPlanetInformation();info.page=page;
                info.unitReplyWait=outfitInformationPending() ? 1 : 0;
                reinterpret_cast<void(__thiscall*)(void*,int)>(0x506280)(info.popup,12);
                reinterpret_cast<void(__thiscall*)(void*,void*)>(0x50beb0)(gui,info.popup);
                info.acceptAfter=GetTickCount64()+250;
            }
            const unsigned countrySequence=countryNameSequence.load();
            if(planetCountrySeen!=countrySequence) {planetCountrySeen=countrySequence;info.displayed=false;}
            if (info.directoryVisible) {
                updatePlanetDirectory();
                BYTE event[52]={};
                if (GetTickCount64()>=info.acceptAfter) {
                    if (reinterpret_cast<BYTE(__thiscall*)(void*,int,void*,void*,int)>(0x5015f0)
                        (info.popup,0xe,planetDirectoryList,event,0)) {
                        unsigned row=logh::infoWord(event,28);
                        if (openDirectoryPlanet(row)) info.acceptAfter=GetTickCount64()+200;
                    }
                    if (info.directoryVisible) for (int i=23;i<=28;++i) {
                        if (!reinterpret_cast<BYTE(__thiscall*)(void*,int,void*,void*,int)>(0x5015f0)
                            (info.popup,2,planetWidget(i),event,0)) continue;
                        info.acceptAfter=GetTickCount64()+200;
                        if (i==26) {closePlanetInformation();break;}
                        if (i==25) {info.directory.refresh();info.directorySentAt=GetTickCount64();info.displayed=false;}
                        else if (i==23 && info.directoryPage) {--info.directoryPage;rebuildPlanetDirectory();}
                        else if (i==24 && (info.directoryPage+1)*logh::PlanetDirectory::pageCapacity<info.directoryCount) {
                            ++info.directoryPage;rebuildPlanetDirectory();
                        } else if (i>=27) {info.directoryLocal=i==27;info.directoryPage=0;rebuildPlanetDirectory();}
                        break;
                    }
                }
                if (info.popup && !info.displayed) showPlanetInformation();
                return -1;
            }
            updatePlanetWarehouse();
            updatePlanetGovernor();
            if (pollHomeReportGate()) info.displayed=false;
            if (planetReportView) {
                const unsigned sequence=pollHomeReport();
                if (sequence!=homeReportSeen) {homeReportSeen=sequence;info.displayed=false;}
            }
            if (planetWindowTab==4 && info.count) {
                auto own=at<BYTE*>(info.world,8);
                unsigned power=own ? own[0x28] : 0;
                bool pending=outfitInformationPending();
                if (pending && !info.unitReplyWait) {info.unitReplyWait=1;info.displayed=false;}
                if (info.unitReplyWait && !pending) {info.unitReplyWait=0;info.displayed=false;}
                if (info.unitReplyWait==1 && GetTickCount64()-info.requestedAt>=5000) {info.unitReplyWait=2;info.displayed=false;}
                if (!info.unitReplyWait && (power==2 || power==3)) updatePlanetUnits(info.world,info.ids[info.index],info.grid,power);
                unsigned revision=planetUnitsRevision();
                if (revision!=info.unitsRevision) {info.unitsRevision=revision;info.displayed=false;}
            }
            if(planetWindowTab==3) {
                unsigned target=facilityGuideSelected;
                if(!target && info.placesReady)for(unsigned row=0;row<8 && info.page*8+row<info.places.count;++row) {
                    unsigned id=info.places.rows[info.page*8+row].institution;
                    if(facilityGuideNeedsRefresh(id)){target=id;break;}
                }
                pollFacilityGuide(info.world,target);
                logh::FacilityGuide guide;bool loading=false,failed=false;unsigned sequence=0;
                facilityGuideView(facilityGuideSelected,guide,loading,failed,sequence);
                if(sequence!=info.facilitySeen){info.facilitySeen=sequence;info.displayed=false;}
            }
            BYTE event[52] = {};
            if(planetWindowTab==3 && GetTickCount64()>=info.acceptAfter) {
                if(facilityGuideSelected) {
                    for(unsigned button=85;button<=88;++button) {
                        if(!reinterpret_cast<BYTE(__thiscall*)(void*,int,void*,void*,int)>(0x5015f0)
                            (info.popup,2,planetWidget(button),event,0))continue;
                        if(button==88)facilityGuideSelected=0;else facilityGuideTab=button-85;
                        info.displayed=false;info.acceptAfter=GetTickCount64()+200;break;
                    }
                } else for(unsigned button=72;button<80;++button) {
                    unsigned row=info.page*8+button-72;
                    if(!info.placesReady || row>=info.places.count)break;
                    if(!reinterpret_cast<BYTE(__thiscall*)(void*,int,void*,void*,int)>(0x5015f0)
                        (info.popup,2,planetWidget(button),event,0))continue;
                    facilityGuideSelected=info.places.rows[row].institution;facilityGuideTab=0;
                    info.displayed=false;info.acceptAfter=GetTickCount64()+200;break;
                }
            }
            if (planetWindowTab==4 && GetTickCount64()>=info.acceptAfter) {
                for (unsigned button=72;button<80;++button) {
                    if (!reinterpret_cast<BYTE(__thiscall*)(void*,int,void*,void*,int)>(0x5015f0)
                        (info.popup,2,planetWidget(button),event,0)) continue;
                    logh::PlanetUnitRows::Row row={};unsigned power=0;
                    AcquireSRWLockShared(&planetUnitLock);
                    const auto& q=planetUnitQuery;
                    unsigned index=info.page*8+button-72;
                    if (q.active && q.world==info.world && q.base==info.ids[info.index] && q.phase==3 && index<q.data.count) {
                        row=q.data.rows[index];power=q.power;
                    }
                    ReleaseSRWLockShared(&planetUnitLock);
                    info.acceptAfter=GetTickCount64()+250;
                    if (row.id && openStationedOutfit(gui,row.id,row.kind,power,row.number,info.ids[info.index])) {
                        info.detailOpen=true;info.unitReturnPage=info.page;stopPlanetUnits();
                        reinterpret_cast<void(__thiscall*)(void*,int)>(0x502ea0)(info.popup,0);
                        return -1;
                    }
                    break;
                }
            }
            if (GetTickCount64() >= info.acceptAfter && info.count &&
                reinterpret_cast<BYTE(__thiscall*)(void*, int, void*, void*, int)>(0x5015f0)(info.popup, 2, planetWidget(33), event, 0)) {
                info.acceptAfter = GetTickCount64() + 200;
                togglePlanetReport();
            }
            if (GetTickCount64() >= info.acceptAfter) for (int index = 10; index <= 32; ++index) {
                if (index > 13 && index < 20) continue;
                auto widget = planetWidget(index);
                if (!reinterpret_cast<BYTE(__thiscall*)(void*, int, void*, void*, int)>(0x5015f0)
                    (info.popup, 2, widget, event, 0)) continue;
                info.acceptAfter = GetTickCount64() + 200;
                if (index == 26) { closePlanetInformation(); break; }
                if (index == 30) {stopPlanetUnits();closeHomeReport();info.directoryVisible=true;rebuildPlanetDirectory();break;}
                if (index <= 13 && static_cast<unsigned>(index - 10) < info.count && info.index != static_cast<unsigned>(index - 10)) {
                    info.index = index - 10; requestPlanetInformation();
                } else if ((index >= 20 && index <= 22) || index == 31 || index == 32) {
                    stopPlanetUnits();closeHomeReport();
                    planetWindowTab = index >= 31 ? index-28 : index - 20; info.page = 0; info.displayed = false;
                } else if (index == 23 && info.page) { facilityGuideSelected=0; --info.page; info.displayed = false; }
                else if (index == 24 && info.page + 1 < planetStockPages()) { facilityGuideSelected=0; ++info.page; info.displayed = false; }
                else if (index == 25 && info.count) requestPlanetInformation();
                else if (index >= 27 && index <= 29) {
                    unsigned target = index == 29 ? info.originGrid : info.systems.adjacent(info.grid, index == 28);
                    if (target != info.grid && selectPlanetSystem(target)) {
                        if (info.count) requestPlanetInformation();
                        else { stopPlanetUnits();info.displayed = false; info.conditionsReady = info.warehouseReady = false; }
                    }
                }
                break;
            }
            if (info.popup && (!info.displayed || (!info.timeoutShown && (!info.conditionsReady || !info.warehouseReady || !info.placesReady) &&
                GetTickCount64() - info.requestedAt >= 5000))) showPlanetInformation();
            return -1;
        }
    }
    int selected = reinterpret_cast<int(__cdecl*)(void*)>(0x54be80)(gui);
    // Categories 1/3/5 (ship, squadron, ground troops) have no CD window; 0054bb50 only deselects them.
    // Reconstructed ground battle window: the ground category reopens it while a battle runs on this grid.
    if (selected == 5 && !*reinterpret_cast<void**>(0xc9e2f8) && openGroundWindow(gui)) return -1;
    // Reconstructed ship information: in tactics the ship category shows the selected unit (stage 2).
    if (selected == 1 && !*reinterpret_cast<void**>(0xc9e2f8) && openUnitWindow(gui)) return -1;
    if ((selected == 1 || selected == 3 || selected == 5) && !*reinterpret_cast<void**>(0xc9e2f8)) {
        ownOutfitPending=true;
        return selected;
    }
    if (selected != 6 || planetInformationGrid(world)>=5000 ||
        *reinterpret_cast<void**>(0xc9e2f8)) return selected;
    auto character = at<void*>(world, 8);
    unsigned grid = planetInformationGrid(world);
    if (!character || grid >= 5000 || !createPlanetWindow(gui)) return selected;
    closeHomeReport();
    info = {}; info.world = world; info.character = at<unsigned>(character, 0x24); info.originGrid = grid;
    info.popup = planetWindowRoot; info.tactical=at<BYTE>(world,0x126718)!=0; planetWindowTab = 0;
    for (unsigned slot = 0; slot < 350; ++slot) {
        auto base = static_cast<BYTE*>(world) + 0x2eb800 + slot * 0x250;
        if (at<BYTE>(base, 0) && at<int>(base, 8) == 2) {
            info.systems.add(at<unsigned short>(base, 0x10));
            info.directory.add(at<unsigned>(world,0x2eb288+slot*4),at<unsigned short>(base,0x10),slot);
        }
    }
    if (!selectPlanetSystem(grid)) { closePlanetInformation(); return selected; }
    info.acceptAfter = GetTickCount64() + 250;
    reinterpret_cast<void(__thiscall*)(void*, int)>(0x506280)(info.popup, 12);
    reinterpret_cast<void(__thiscall*)(void*, void*)>(0x50beb0)(gui, info.popup);
    info.directoryVisible=true;rebuildPlanetDirectory();
    showPlanetInformation();
    return selected;
}

static bool installPlanetInformation() {
    const unsigned addresses[] = {0x54bc01, 0x4bae89, 0x4babc2, 0x4baeb4, 0x4bb4bd, 0x4fd2fb};
    const BYTE expected[][5] = {{0xe8,0x7a,0x02,0,0}, {0xe9,0xa5,0x2e,0,0}, {0xe8,0x89,0x43,0,0}, {0xe9,0x7a,0x2e,0,0}, {0xe9,0x71,0x28,0,0},
        {0xe8,0xb0,0x36,0x09,0}};
    const void* functions[] = {&planetInfoMenu, &planetConditionsCopied, &receivedPlanetWarehouse, &planetPlacesCopied, &planetGovernorCopied,
        &facilityMenuFrame};
    const unsigned gridDecoder=0x41c5f0;
    if (memcmp(reinterpret_cast<void*>(0x66c4b4),&gridDecoder,4)) return false;
    // 004fd2f4 lea ecx,[esi+0xab8]: the per-frame facility menu call passes that object.
    const BYTE menuThis[] = {0x8d,0x8e,0xb8,0x0a,0,0};
    if (memcmp(reinterpret_cast<void*>(0x4fd2f4),menuThis,sizeof(menuThis))) return false;
    for (unsigned i = 0; i < 6; ++i)
        if (memcmp(reinterpret_cast<void*>(addresses[i]), expected[i], 5)) return false;
    for (unsigned i = 0; i < 6; ++i) {
        auto target = reinterpret_cast<BYTE*>(addresses[i]);
        BYTE replacement[5]; replacement[0] = expected[i][0];
        *reinterpret_cast<LONG*>(replacement + 1) = static_cast<LONG>(static_cast<const BYTE*>(functions[i]) - target - 5);
        if (!patchBytes(target, expected[i], replacement, 5)) return false;
    }
    auto replacement=reinterpret_cast<unsigned>(&decodedPlanetUnitGrid);
    return patchBytes(reinterpret_cast<void*>(0x66c4b4),&gridDecoder,&replacement,4);
}
