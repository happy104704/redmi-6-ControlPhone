/*
 * ControlPhoneNudge —— 由 SYSTEM 服务（复制 session 1 的 winlogon 令牌）在用户会话里拉起，
 * 作用：唤醒显示器 + 在当前输入桌面（锁屏时是 Winlogon）敲一次空格、挪一下鼠标，
 *      让 Windows 从"锁屏时钟"进到"登录表单"，凭据提供程序才有机会自动提交。
 * 每次运行都会把结果写进 C:\ProgramData\ControlPhoneUnlock\nudge.ok，供托盘回读做闭环确认。
 */
#define NTDDI_VERSION 0x0A000000
#define _WIN32_WINNT 0x0A00
#define WIN32_LEAN_AND_MEAN

#include <windows.h>
#include <stdio.h>

#define RESULT_FILE L"C:\\ProgramData\\ControlPhoneUnlock\\nudge.ok"

static void WriteResult(const wchar_t* msg)
{
    wchar_t line[512];
    SYSTEMTIME st; GetLocalTime(&st);
    _snwprintf_s(line, 512, _TRUNCATE, L"%04d-%02d-%02d %02d:%02d:%02d %s",
        st.wYear, st.wMonth, st.wDay, st.wHour, st.wMinute, st.wSecond, msg);
    FILE* f = _wfopen(RESULT_FILE, L"w, ccs=UTF-8");
    if (f) { fputws(line, f); fclose(f); }
}

int wmain(int argc, wchar_t** argv)
{
    int holdMs = 1800;
    if (argc > 1) { int v = _wtoi(argv[1]); if (v > 200 && v < 8000) holdMs = v; }

    wchar_t msg[400] = L"start";

    // 1) 先申请"显示器必须亮"的电源请求，并撑住一会儿（真能把黑屏点亮）
    SetThreadExecutionState(ES_CONTINUOUS | ES_DISPLAY_REQUIRED | ES_SYSTEM_REQUIRED);
    Sleep(300);

    // 2) 切到当前输入桌面（锁屏时 = Winlogon），敲空格 + 挪鼠标
    HDESK desk = OpenInputDesktop(0, FALSE, DESKTOP_READOBJECTS | DESKTOP_WRITEOBJECTS | DESKTOP_SWITCHDESKTOP);
    if (desk == NULL) {
        _snwprintf_s(msg, 400, _TRUNCATE, L"fail:OpenInputDesktop err=%lu", GetLastError());
        WriteResult(msg);
    } else {
        if (SetThreadDesktop(desk)) {
            keybd_event(VK_SPACE, 0, 0, 0);
            Sleep(70);
            keybd_event(VK_SPACE, 0, KEYEVENTF_KEYUP, 0);
            Sleep(70);
            mouse_event(MOUSEEVENTF_MOVE, 3, 0, 0, 0);
            Sleep(40);
            mouse_event(MOUSEEVENTF_MOVE, -3, 0, 0, 0);
            _snwprintf_s(msg, 400, _TRUNCATE, L"ok:desk=%s", L"input(Winlogon)");
        } else {
            _snwprintf_s(msg, 400, _TRUNCATE, L"fail:SetThreadDesktop err=%lu", GetLastError());
        }
        WriteResult(msg);          // 注入动作做完就先落盘，托盘能马上回读
        Sleep(holdMs);
        CloseDesktop(desk);
    }

    SetThreadExecutionState(ES_CONTINUOUS);
    WriteResult(msg);
    return 0;
}
