// Pure size and coordinate rules of the whole-screen UI scale (ui_scale.h). Author: Peppone Choi.
#pragma once
#include <windows.h>
#include <math.h>
#include <stdlib.h>

inline float uiScaleSetting(int viewHeight) {
    char text[16] = {};
    DWORD length = GetEnvironmentVariableA("LOGH7_UI_SCALE", text, sizeof(text));
    if (length && length < sizeof(text) && _stricmp(text, "auto")) {
        float value = static_cast<float>(atof(text));
        return value >= 1 && value <= 4 ? value : 1;
    }
    return viewHeight > 1080 ? viewHeight / 1080.0f : 1;
}
// Render size for a game-screen view; returns false when no scaling applies.
// The render keeps at least 800x600 (the client's smallest screen size), which also satisfies the
// HUD overlay helpers (hudFrame: 743x600), so a large fixed scale is reduced instead of failing.
inline bool uiScaleRender(int viewWidth, int viewHeight, int& width, int& height) {
    float scale = uiScaleSetting(viewHeight);
    if (viewWidth > 0 && viewHeight > 0) {
        if (scale > viewWidth / 800.0f) scale = viewWidth / 800.0f;
        if (scale > viewHeight / 600.0f) scale = viewHeight / 600.0f;
    }
    if (scale <= 1.001f) return false;
    const int scaledWidth = static_cast<int>(viewWidth / scale + 0.5f), scaledHeight = static_cast<int>(viewHeight / scale + 0.5f);
    if (scaledWidth < 800 || scaledHeight < 600) return false; // width/height keep the view size
    width = scaledWidth;
    height = scaledHeight;
    return true;
}
// View pixel -> render pixel: the exact inverse of uiScaleForward (render -> view, rounded). Truncating instead
// lost one pixel on every ClientToScreen/ScreenToClient round trip at a fractional scale (1440p: 4 -> 5 -> 3).
// A pixel inside the view stays inside the render, and one left of or above it stays negative.
inline int uiScaleForward(int value, float scale) { return static_cast<int>(value * scale + (value >= 0 ? 0.5f : -0.5f)); }
inline int uiScaleInverse(int value, float scale) { return static_cast<int>(floor((value + 0.5) / scale)); }
inline LPARAM uiScaleMousePoint(LPARAM lParam, float scaleX, float scaleY) {
    const int x = static_cast<short>(LOWORD(lParam)), y = static_cast<short>(HIWORD(lParam));
    return MAKELPARAM(static_cast<short>(uiScaleInverse(x, scaleX)), static_cast<short>(uiScaleInverse(y, scaleY)));
}
