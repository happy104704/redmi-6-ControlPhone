// 凭据提供程序自检工具（不注册就能验）
// 用法：
//   NfcCredProviderTest.exe           静态自检：能创建、能枚举、无令牌时 0 个凭据
//   NfcCredProviderTest.exe token     有令牌时：1 个凭据 + 自动登录 + 能打包登录序列
//
// 编译（与 DLL 同一套工具链）：
//   g++ -O2 -o NfcCredProviderTest.exe NfcCredProviderTest.cpp -lole32 -luuid

#define WIN32_LEAN_AND_MEAN
#define _CRT_SECURE_NO_WARNINGS
#include <windows.h>
#include <credentialprovider.h>
#include <ole2.h>
#include <stdio.h>
#include <string>
#include <vector>

typedef HRESULT(__stdcall* PFN_GetClassObject)(REFCLSID, REFIID, void**);

static const CLSID CLSID_NfcProvider =
{ 0x7f3e1a24, 0x9c55, 0x4e0b, { 0x9b, 0x7a, 0x2d, 0x1c, 0x6b, 0x8e, 0x4f, 0x31 } };

static int fails = 0;
static void Check(bool cond, const char* what)
{
    printf("%s %s\n", cond ? "[PASS]" : "[FAIL]", what);
    if (!cond) fails++;
}

int main(int argc, char** argv)
{
    SetConsoleOutputCP(65001);
    CoInitializeEx(NULL, COINIT_APARTMENTTHREADED);

    std::wstring path = L"C:\\ProgramData\\ControlPhoneUnlock\\NfcUnlockCredProvider.dll";
    bool wantToken = false;
    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "token") == 0) { wantToken = true; continue; }
        int n = MultiByteToWideChar(CP_ACP, 0, argv[i], -1, NULL, 0);
        if (n > 0) {
            std::vector<wchar_t> w(n);
            MultiByteToWideChar(CP_ACP, 0, argv[i], -1, &w[0], n);
            path.assign(&w[0]);
        }
    }

    HMODULE h = LoadLibraryW(path.c_str());
    if (!h) {
        printf("[FAIL] 无法加载 DLL（%ls），错误 %lu\n", path.c_str(), GetLastError());
        return 2;
    }
    printf("[PASS] DLL 已加载\n");

    PFN_GetClassObject pfn = (PFN_GetClassObject)GetProcAddress(h, "DllGetClassObject");
    Check(pfn != NULL, "导出 DllGetClassObject");
    if (!pfn) return 2;

    void* pv = NULL;
    HRESULT hr = pfn(CLSID_NfcProvider, IID_IClassFactory, &pv);
    Check(SUCCEEDED(hr) && pv != NULL, "DllGetClassObject(IClassFactory)");
    if (!pv) return 2;

    IClassFactory* cf = (IClassFactory*)pv;
    ICredentialProvider* cp = NULL;
    hr = cf->CreateInstance(NULL, IID_ICredentialProvider, (void**)&cp);
    Check(SUCCEEDED(hr) && cp != NULL, "ICredentialProvider 实例");
    cf->Release();
    if (!cp) return 2;

    hr = cp->SetUsageScenario(CPUS_UNLOCK_WORKSTATION, 0);
    Check(SUCCEEDED(hr), "SetUsageScenario(CPUS_UNLOCK_WORKSTATION)");

    DWORD nFields = 0;
    hr = cp->GetFieldDescriptorCount(&nFields);
    Check(SUCCEEDED(hr) && nFields == 3, "字段数 = 3（标题/账户/登录按钮）");

    for (DWORD i = 0; i < nFields && i < 4; i++) {
        CREDENTIAL_PROVIDER_FIELD_DESCRIPTOR* d = NULL;
        if (SUCCEEDED(cp->GetFieldDescriptorAt(i, &d)) && d) {
            printf("       字段 %lu: type=%d label=%ls\n", i, (int)d->cpft, d->pszLabel ? d->pszLabel : L"");
            CoTaskMemFree(d->pszLabel);
            CoTaskMemFree(d);
        }
    }

    

    DWORD cnt = 99, def = 99; BOOL autoLogon = TRUE;
    hr = cp->GetCredentialCount(&cnt, &def, &autoLogon);
    Check(SUCCEEDED(hr), "GetCredentialCount 可调用");
    printf("       凭据数=%lu 默认=%lu 自动登录=%d\n", cnt, def, (int)autoLogon);

    if (wantToken) {
        // 有碰卡请求（token.bin 或 auto.req）时的期望：一块磁贴 + 自动登录
        Check(cnt == 1, "有请求时凭据数 = 1");
        Check(autoLogon == TRUE, "有请求时自动登录 = TRUE");
        Check(def == 0, "有请求时默认凭据 = 0");

        ICredentialProviderCredential* cred = NULL;
        hr = cp->GetCredentialAt(0, &cred);
        Check(SUCCEEDED(hr) && cred != NULL, "GetCredentialAt(0)");
        if (cred) {
            LPWSTR text = NULL;
            hr = cred->GetStringValue(0, &text);
            printf("       凭据标题=%ls\n", (SUCCEEDED(hr) && text) ? text : L"(空)");
            if (text) CoTaskMemFree(text);

            CREDENTIAL_PROVIDER_GET_SERIALIZATION_RESPONSE resp = CPGSR_NO_CREDENTIAL_NOT_FINISHED;
            CREDENTIAL_PROVIDER_CREDENTIAL_SERIALIZATION ser;
            ZeroMemory(&ser, sizeof(ser));
            LPWSTR status = NULL;
            CREDENTIAL_PROVIDER_STATUS_ICON icon = CPSI_NONE;
            hr = cred->GetSerialization(&resp, &ser, &status, &icon);
            Check(SUCCEEDED(hr), "GetSerialization 成功");
            Check(resp == CPGSR_RETURN_CREDENTIAL_FINISHED, "序列化结果 = 完成");
            Check(ser.cbSerialization > 0 && ser.rgbSerialization != NULL, "序列化缓冲非空");
            printf("       认证包=%lu 缓冲=%lu 字节\n", ser.ulAuthenticationPackage, ser.cbSerialization);
            if (ser.rgbSerialization) CoTaskMemFree(ser.rgbSerialization);
            if (status) CoTaskMemFree(status);

            cred->ReportResult(0, S_OK, NULL, NULL);
            cred->Release();
        }
    } else {
        // 1.5.0 起磁贴常驻：有可解密码并且会话用户对得上时就是 1 块，但绝不能自动登录
        Check(cnt <= 1, "无请求时凭据数 0 或 1（不重复出块）");
        if (cnt == 1) {
            printf("       常驻磁贴：没有碰卡请求时只是提示，不参与登录\n");
            Check(autoLogon == FALSE, "无请求时自动登录 = FALSE");
            Check(def == 0 || def == CREDENTIAL_PROVIDER_NO_DEFAULT, "无请求时默认位合法（0 或 NO_DEFAULT）");
            ICredentialProviderCredential* cred0 = NULL;
            HRESULT h0 = cp->GetCredentialAt(0, &cred0);
            Check(SUCCEEDED(h0) && cred0 != NULL, "常驻磁贴可取到（GetCredentialAt(0)）");
            if (cred0) cred0->Release();
        } else {
            printf("       （本机没有可用的 cred.bin 或会话用户对不上，常驻磁贴这项跳过）\n");
        }
    }

    // 开机登录（CPUS_LOGON）场景：磁贴也常驻，但绝不会自己交密码
    cp->SetUsageScenario(CPUS_LOGON, 0);
    cnt = 99; def = 99; autoLogon = TRUE;
    cp->GetCredentialCount(&cnt, &def, &autoLogon);
    printf("       CPUS_LOGON：凭据数=%lu 默认=%lu 自动登录=%d\n", cnt, def, (int)autoLogon);
    Check(cnt <= 1, "CPUS_LOGON 时凭据数 0 或 1");
    Check(autoLogon == FALSE, "CPUS_LOGON 时不会自动登录");

    cp->Release();
    FreeLibrary(h);
    CoUninitialize();

    printf("\n%s（失败 %d 项）\n", fails ? "自检未通过" : "自检全部通过", fails);
    return fails ? 1 : 0;
}

