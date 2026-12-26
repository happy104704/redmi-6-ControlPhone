// ControlPhone · Windows 锁屏 NFC 解锁 —— 凭据提供程序（64 位 COM DLL）
//
// 工作方式：
//   1. 平时没有一次性令牌 → GetCredentialCount() 返回 0 → 锁屏界面与未安装时完全一样。
//   2. 手机碰 NFC → PC 端托盘程序校验 HMAC 通过 → 写一次性令牌（≤30 秒）。
//   3. 本 DLL 后台线程发现令牌 → ICredentialProviderEvents::CredentialsChanged 通知 LogonUI 刷新
//      → 返回 1 个凭据且 pbAutoLogonWithDefault = TRUE → LogonUI 自动提交登录序列。
//   4. 凭据密码来自 DPAPI（机器范围）加密的 cred.bin，只有 SYSTEM/管理员能解。
//   5. 密码错误时只是"解锁失败"，原密码框仍在，手动输入照常可登录。
//
// 编译（build.ps1 调用）：
//   g++ -shared -O2 -municode -static-libgcc -static-libstdc++ \
//       -o NfcUnlockCredProvider.dll NfcUnlockCredentialProvider.cpp \
//       -lole32 -loleaut32 -lsecur32 -lcrypt32 -ladvapi32 -lwtsapi32 -luuid

#define WIN32_LEAN_AND_MEAN
#define _CRT_SECURE_NO_WARNINGS
#define _WIN32_WINNT 0x0A00
#define NTDDI_VERSION 0x0A000000
#include <windows.h>
#include <credentialprovider.h>
#include <wincrypt.h>
#include <wtsapi32.h>
#include <sddl.h>
#include <wincred.h>
#include <ole2.h>
#include <stdio.h>
#include <stdarg.h>
#include <string.h>
#include <wchar.h>
#include <ctype.h>
#include <string>
#include <vector>

typedef LONG CPSTATUS;

// ------------------------------------------------------------------ 常量
static const CLSID CLSID_NfcProvider =
{ 0x7f3e1a24, 0x9c55, 0x4e0b, { 0x9b, 0x7a, 0x2d, 0x1c, 0x6b, 0x8e, 0x4f, 0x31 } };

// 凭据筛选器：令牌有效时只放行本提供程序，等价于 Windows Hello 的表现（界面不等选择、直接自动提交）
static const CLSID CLSID_NfcFilter =
{ 0x9c1e2b77, 0x4a31, 0x4c0e, { 0x8d, 0x2a, 0x5f, 0x6b, 0x9e, 0x3a, 0x1c, 0x48 } };

static const wchar_t* kCredFile  = L"C:\\ProgramData\\ControlPhoneUnlock\\cred.bin";
static const wchar_t* kTokenFile = L"C:\\ProgramData\\ControlPhoneUnlock\\token.bin";
static const wchar_t* kReqFile   = L"C:\\ProgramData\\ControlPhoneUnlock\\auto.req";
static const wchar_t* kFailFile  = L"C:\\ProgramData\\ControlPhoneUnlock\\fail.stamp";
static const wchar_t* kLogFile   = L"C:\\ProgramData\\ControlPhoneUnlock\\cp.log";

// 自动解锁请求的有效期（秒）：手机碰卡后这么久之内，锁屏界面允许自动提交密码
#define AUTO_WINDOW 20

#define FIELD_LABEL 0
#define FIELD_USER  1
#define FIELD_SUBMIT 2
#define FIELD_COUNT 3

#define TOKEN_MAX_TTL 120     // 令牌有效期上限（秒）：留足"先碰标签、再点一下屏幕/按键"的时间
#define TOKEN_LOOKBACK 2      // 允许的时钟偏差（秒）

// ------------------------------------------------------------------ 日志
static FILE* OpenLog()
{
    FILE* f = _wfopen(kLogFile, L"ab");
    return f;
}

static void CpLog(const char* fmt, ...)
{
    char buf[900];
    va_list ap; va_start(ap, fmt);
    _vsnprintf(buf, sizeof(buf) - 1, fmt, ap);
    va_end(ap);
    buf[sizeof(buf) - 1] = 0;
    FILE* f = OpenLog();
    if (f) {
        SYSTEMTIME st; GetLocalTime(&st);
        fprintf(f, "[%04d-%02d-%02d %02d:%02d:%02d] %s\r\n",
                st.wYear, st.wMonth, st.wDay, st.wHour, st.wMinute, st.wSecond, buf);
        fclose(f);
    }
}

// ------------------------------------------------------------------ SHA-256 / HMAC-SHA256
namespace hash {

struct Ctx {
    unsigned int len[2];
    unsigned int state[8];
    unsigned char buf[64];
};

static const unsigned int K[64] = {
    0x428a2f98,0x71374491,0xb5c0fbcf,0xe9b5dba5,0x3956c25b,0x59f111f1,0x923f82a4,0xab1c5ed5,
    0xd807aa98,0x12835b01,0x243185be,0x550c7dc3,0x72be5d74,0x80deb1fe,0x9bdc06a7,0xc19bf174,
    0xe49b69c1,0xefbe4786,0x0fc19dc6,0x240ca1cc,0x2de92c6f,0x4a7484aa,0x5cb0a9dc,0x76f988da,
    0x983e5152,0xa831c66d,0xb00327c8,0xbf597fc7,0xc6e00bf3,0xd5a79147,0x06ca6351,0x14292967,
    0x27b70a85,0x2e1b2138,0x4d2c6dfc,0x53380d13,0x650a7354,0x766a0abb,0x81c2c92e,0x92722c85,
    0xa2bfe8a1,0xa81a664b,0xc24b8b70,0xc76c51a3,0xd192e819,0xd6990624,0xf40e3585,0x106aa070,
    0x19a4c116,0x1e376c08,0x2748774c,0x34b0bcb5,0x391c0cb3,0x4ed8aa4a,0x5b9cca4f,0x682e6ff3,
    0x748f82ee,0x78a5636f,0x84c87814,0x8cc70208,0x90befffa,0xa4506ceb,0xbef9a3f7,0xc67178f2
};

static inline unsigned int ROTR(unsigned int x, unsigned int n) { return (x >> n) | (x << (32 - n)); }

static void Init(Ctx* c)
{
    c->len[0] = c->len[1] = 0;
    c->state[0] = 0x6a09e667; c->state[1] = 0xbb67ae85;
    c->state[2] = 0x3c6ef372; c->state[3] = 0xa54ff53a;
    c->state[4] = 0x510e527f; c->state[5] = 0x9b05688c;
    c->state[6] = 0x1f83d9ab; c->state[7] = 0x5be0cd19;
    memset(c->buf, 0, sizeof(c->buf));
}

static void Block(Ctx* c, const unsigned char* p)
{
    unsigned int a,b,cc,d,e,f,g,h,t1,t2,m[64];
    for (int i = 0; i < 16; i++)
        m[i] = ((unsigned int)p[i*4] << 24) | ((unsigned int)p[i*4+1] << 16)
             | ((unsigned int)p[i*4+2] << 8) | (unsigned int)p[i*4+3];
    for (int i = 16; i < 64; i++) {
        unsigned int s0 = ROTR(m[i-15],7) ^ ROTR(m[i-15],18) ^ (m[i-15] >> 3);
        unsigned int s1 = ROTR(m[i-2],17) ^ ROTR(m[i-2],19) ^ (m[i-2] >> 10);
        m[i] = m[i-16] + s0 + m[i-7] + s1;
    }
    a=c->state[0]; b=c->state[1]; cc=c->state[2]; d=c->state[3];
    e=c->state[4]; f=c->state[5]; g=c->state[6]; h=c->state[7];
    for (int i = 0; i < 64; i++) {
        unsigned int S1 = ROTR(e,6) ^ ROTR(e,11) ^ ROTR(e,25);
        unsigned int ch = (e & f) ^ ((~e) & g);
        t1 = h + S1 + ch + K[i] + m[i];
        unsigned int S0 = ROTR(a,2) ^ ROTR(a,13) ^ ROTR(a,22);
        unsigned int maj = (a & b) ^ (a & cc) ^ (b & cc);
        t2 = S0 + maj;
        h=g; g=f; f=e; e=d+t1; d=cc; cc=b; b=a; a=t1+t2;
    }
    c->state[0]+=a; c->state[1]+=b; c->state[2]+=cc; c->state[3]+=d;
    c->state[4]+=e; c->state[5]+=f; c->state[6]+=g; c->state[7]+=h;
}

static void Update(Ctx* c, const unsigned char* data, unsigned int n)
{
    unsigned int i = (c->len[0] >> 3) & 63;
    unsigned int add = n << 3;
    if ((c->len[0] += add) < add) c->len[1]++;
    c->len[1] += (n >> 29);

    if (i) {
        unsigned int need = 64 - i;
        if (n < need) { memcpy(&c->buf[i], data, n); return; }
        memcpy(&c->buf[i], data, need);
        Block(c, c->buf);
        data += need; n -= need;
    }
    while (n >= 64) { Block(c, data); data += 64; n -= 64; }
    if (n) memcpy(c->buf, data, n);
}

static void Finish(Ctx* c, unsigned char out[32])
{
    static const unsigned char pad[64] = { 0x80 };
    unsigned char bits[8];
    for (int i = 0; i < 4; i++) bits[i]   = (unsigned char)((c->len[1] >> (24 - i*8)) & 0xff);
    for (int i = 0; i < 4; i++) bits[i+4] = (unsigned char)((c->len[0] >> (24 - i*8)) & 0xff);

    unsigned int i = (c->len[0] >> 3) & 63;
    unsigned int need = (i < 56) ? (56 - i) : (120 - i);
    Update(c, pad, need);
    Update(c, bits, 8);

    for (int j = 0; j < 8; j++) {
        out[j*4]   = (unsigned char)((c->state[j] >> 24) & 0xff);
        out[j*4+1] = (unsigned char)((c->state[j] >> 16) & 0xff);
        out[j*4+2] = (unsigned char)((c->state[j] >> 8) & 0xff);
        out[j*4+3] = (unsigned char)(c->state[j] & 0xff);
    }
}

static std::string Hex(const unsigned char* p, size_t n)
{
    std::string s; s.reserve(n * 2);
    for (size_t i = 0; i < n; i++) {
        char b[4]; sprintf(b, "%02x", p[i]);
        s += b[0]; s += b[1];
    }
    return s;
}

// HMAC-SHA256
static void Hmac(const std::string& key, const std::string& msg, unsigned char out[32])
{
    unsigned char k[64]; memset(k, 0, sizeof(k));
    if (key.size() <= 64) {
        memcpy(k, key.data(), key.size());
    } else {
        Ctx t; Init(&t);
        Update(&t, (const unsigned char*)key.data(), (unsigned int)key.size());
        Finish(&t, k);
    }
    unsigned char ipad[64], opad[64];
    for (int i = 0; i < 64; i++) { ipad[i] = (unsigned char)(k[i] ^ 0x36); opad[i] = (unsigned char)(k[i] ^ 0x5c); }

    Ctx c; unsigned char inner[32];
    Init(&c); Update(&c, ipad, 64);
    Update(&c, (const unsigned char*)msg.data(), (unsigned int)msg.size());
    Finish(&c, inner);

    Init(&c); Update(&c, opad, 64);
    Update(&c, inner, 32);
    Finish(&c, out);
}

} // namespace hash

// ------------------------------------------------------------------ 小工具
static std::string ReadUtf8(const wchar_t* path)
{
    std::string out;
    FILE* f = _wfopen(path, L"rb");
    if (!f) return out;
    char buf[4096]; size_t n;
    while ((n = fread(buf, 1, sizeof(buf), f)) > 0) out.append(buf, n);
    fclose(f);
    return out;
}

static std::string GetValue(const std::string& text, const char* key)
{
    std::string pat = std::string(key) + "=";
    size_t pos = text.find(pat);
    if (pos == std::string::npos) return std::string();
    pos += pat.size();
    size_t end = text.find_first_of("\r\n;", pos);
    std::string v = text.substr(pos, (end == std::string::npos ? text.size() : end) - pos);
    while (!v.empty() && (v[0] == ' ' || v[0] == '\t')) v.erase(0, 1);
    while (!v.empty() && (v[v.size()-1] == ' ' || v[v.size()-1] == '\t')) v.erase(v.size()-1);
    return v;
}

static std::wstring ToW(const std::string& s)
{
    if (s.empty()) return std::wstring();
    int n = MultiByteToWideChar(CP_UTF8, 0, s.c_str(), (int)s.size(), NULL, 0);
    if (n <= 0) return std::wstring();
    std::vector<wchar_t> w((size_t)n + 1);
    MultiByteToWideChar(CP_UTF8, 0, s.c_str(), (int)s.size(), &w[0], n);
    w[(size_t)n] = 0;
    return std::wstring(&w[0]);
}

static long long NowSec()
{
    FILETIME ft; GetSystemTimeAsFileTime(&ft);
    ULARGE_INTEGER u; u.LowPart = ft.dwLowDateTime; u.HighPart = ft.dwHighDateTime;
    return (long long)((u.QuadPart / 10000000ULL) - 11644473600ULL);
}

// ------------------------------------------------------------------ 凭据存储（DPAPI 机器范围）
struct CredStore {
    std::wstring user;
    std::wstring domain;      // 本地账户可为空，运行时用机器名补
    std::wstring password;
    std::string  secret;
    std::string  allowedUids; // 逗号分隔，空表示不校验
};

static bool LoadCredStore(CredStore* cs, unsigned long* errStage = NULL)
{
    std::string raw = ReadUtf8(kCredFile);
    if (raw.empty()) { if (errStage) *errStage = 1; return false; }

    DATA_BLOB in, out;
    in.cbData = (DWORD)raw.size();
    in.pbData = (BYTE*)raw.data();
    out.cbData = 0; out.pbData = NULL;
    if (!CryptUnprotectData(&in, NULL, NULL, NULL, NULL, 0, &out)) {
        if (errStage) *errStage = 2;
        return false;
    }

    std::string plain((char*)out.pbData, out.cbData);
    LocalFree(out.pbData);

    std::vector<std::string> lines;
    size_t start = 0;
    for (;;) {
        size_t nl = plain.find('\n', start);
        std::string ln = plain.substr(start, (nl == std::string::npos ? plain.size() : nl) - start);
        while (!ln.empty() && (ln[ln.size()-1] == '\r' || ln[ln.size()-1] == ' ')) ln.erase(ln.size()-1);
        lines.push_back(ln);
        if (nl == std::string::npos) break;
        start = nl + 1;
    }
    if (lines.size() < 4) { if (errStage) *errStage = 3; return false; }

    cs->user     = ToW(lines[0]);
    cs->domain   = ToW(lines[1]);
    cs->password = ToW(lines[2]);
    cs->secret   = lines[3];
    if (lines.size() >= 5) cs->allowedUids = lines[4];

    if (cs->user.empty() || cs->password.empty() || cs->secret.empty()) {
        if (errStage) *errStage = 4;
        return false;
    }
    return true;
}

// ------------------------------------------------------------------ 一次性令牌
struct Token {
    long long exp;
    std::string uid;
    std::string nonce;
};

static bool ReadToken(Token* tk)
{
    std::string raw = ReadUtf8(kTokenFile);
    if (raw.empty()) return false;
    std::string exp = GetValue(raw, "exp");
    if (exp.empty()) return false;
    tk->exp = _atoi64(exp.c_str());
    tk->uid = GetValue(raw, "uid");
    for (size_t i = 0; i < tk->uid.size(); i++) tk->uid[i] = (char)toupper(tk->uid[i]);
    tk->nonce = GetValue(raw, "nonce");
    return tk->uid.size() > 0 && tk->nonce.size() > 0;
}

static bool TokenUsable(const CredStore& cs, Token* tkOut)
{
    Token tk;
    if (!ReadToken(&tk)) return false;

    long long now = NowSec();
    if (tk.exp < now - TOKEN_LOOKBACK) return false;   // 已过期
    if (tk.exp > now + TOKEN_MAX_TTL) return false;    // 有效期异常长（防篡改时钟）

    char msg[300];
    sprintf(msg, "exp=%lld;uid=%s;nonce=%s", tk.exp, tk.uid.c_str(), tk.nonce.c_str());
    unsigned char mac[32];
    hash::Hmac(cs.secret, std::string(msg), mac);
    std::string expect = hash::Hex(mac, 32);

    std::string got = GetValue(ReadUtf8(kTokenFile), "mac");
    for (size_t i = 0; i < got.size(); i++) got[i] = (char)tolower(got[i]);
    if (expect != got) {
        CpLog("令牌 MAC 校验失败");
        return false;
    }

    if (!cs.allowedUids.empty()) {
        std::string list = "," + cs.allowedUids + ",";
        for (size_t i = 0; i < list.size(); i++) list[i] = (char)toupper(list[i]);
        if (list.find("," + tk.uid + ",") == std::string::npos) {
            CpLog("令牌 uid %s 不在白名单", tk.uid.c_str());
            return false;
        }
    }
    if (tkOut) *tkOut = tk;
    return true;
}

static void ConsumeToken()
{
    DeleteFileW(kTokenFile);
}

// ---------------------------------------------------------------- 自动解锁请求（新机制）
// 托盘下单：写 auto.req（id / ts / uid），本 DLL 一看到就 CredentialsChanged，
// 让 LogonUI 重新选中本磁贴，SetSelected 返回 autoLogon=TRUE → Windows 自己提交密码，
// 全程不需要任何人按键盘（BandKey 同款做法）。
struct AutoReq {
    long long id;
    long long ts;
    std::string uid;
};

static bool ReadAutoReq(AutoReq* out)
{
    std::string raw = ReadUtf8(kReqFile);
    if (raw.empty()) return false;
    std::string sId = GetValue(raw, "id");
    std::string sTs = GetValue(raw, "ts");
    if (sId.empty() || sTs.empty()) return false;
    out->id = _atoi64(sId.c_str());
    out->ts = _atoi64(sTs.c_str());
    out->uid = GetValue(raw, "uid");
    return out->id > 0;
}

static bool AutoReqPending(AutoReq* out = NULL)
{
    AutoReq r;
    if (!ReadAutoReq(&r)) return false;
    long long age = NowSec() - r.ts;
    if (age < -2 || age > AUTO_WINDOW) return false;   // 太旧（或时钟倒挂）就别自动提交了
    if (out) *out = r;
    return true;
}

static void ConsumeAutoReq()
{
    DeleteFileW(kReqFile);
}

// 失败印记：自动提交被 Windows 拒了之后，20 秒内不再把自己顶成默认凭据，
// 免得"只剩一块没密码框的 NFC 磁贴"把密码登录堵住。
static void WriteFailStamp()
{
    FILE* f = _wfopen(kFailFile, L"wb");
    if (!f) return;
    char b[32]; sprintf(b, "%lld", NowSec());
    fwrite(b, 1, strlen(b), f);
    fclose(f);
}

static bool FailRecent()
{
    std::string s = ReadUtf8(kFailFile);
    if (s.empty()) return false;
    long long ts = _atoi64(s.c_str());
    long long age = NowSec() - ts;
    return ts > 0 && age >= -2 && age <= 20;
}

// 这次锁屏能不能"自动把密码交上去"：新请求在有效期内，或旧的一次性令牌还有效
static bool AutoSubmitReady(const CredStore* cs)
{
    if (AutoReqPending(NULL)) return true;
    if (!cs) return false;
    return TokenUsable(*cs, NULL);
}

// 能不能把磁贴顶成默认凭据让 LogonUI 自动提交（刚失败过的 20 秒内不顶，优先让密码框可用）
static bool AutoSubmittable(const CredStore* cs)
{
    if (FailRecent()) return false;
    return AutoSubmitReady(cs);
}

static bool CurrentConsoleUser(std::wstring* user)
{
    DWORD sid = WTSGetActiveConsoleSessionId();
    if (sid == 0xFFFFFFFF) return false;
    LPWSTR buf = NULL; DWORD cb = 0;
    if (!WTSQuerySessionInformationW(WTS_CURRENT_SERVER_HANDLE, sid, WTSUserName, &buf, &cb)) return false;
    if (buf && cb > 1) user->assign(buf);
    if (buf) WTSFreeMemory(buf);
    return !user->empty();
}

// ------------------------------------------------------------------ 登录序列打包（KERB_INTERACTIVE_UNLOCK_LOGON）
typedef struct _CP_UNICODE_STRING {
    USHORT Length;
    USHORT MaximumLength;
    PWSTR  Buffer;
} CP_UNICODE_STRING;

typedef struct _CP_KERB_INTERACTIVE_LOGON {
    USHORT MessageType;            // 2 = KerbInteractiveLogon
    CP_UNICODE_STRING LogonDomainName;
    CP_UNICODE_STRING UserName;
    CP_UNICODE_STRING Password;
} CP_KERB_INTERACTIVE_LOGON;

typedef struct _CP_KERB_INTERACTIVE_UNLOCK_LOGON {
    CP_KERB_INTERACTIVE_LOGON Logon;
    ULONG64 LogonId;               // LUID
} CP_KERB_INTERACTIVE_UNLOCK_LOGON;

extern "C" {
    LONG __stdcall LsaConnectUntrusted(PHANDLE LsaHandle);
    LONG __stdcall LsaLookupAuthenticationPackage(HANDLE LsaHandle, void* PackageName, ULONG* AuthenticationPackage);
    LONG __stdcall LsaDeregisterLogonProcess(HANDLE LsaHandle);
}

typedef struct _CP_LSA_STRING {
    USHORT Length;
    USHORT MaximumLength;
    PCHAR  Buffer;
} CP_LSA_STRING;

// 注意：Negotiate 包在本机是"查得到、ID=0"（实测 NTSTATUS=0x0，ID=0），
// 所以不能用 ID==0 判断失败，必须看 NTSTATUS。
static bool LookupPackageId(const char* name, ULONG* outId)
{
    if (outId) *outId = 0;
    HANDLE h = NULL;
    if (LsaConnectUntrusted(&h) != 0 || !h) return false;
    CP_LSA_STRING s;
    s.Buffer = (PCHAR)name;
    s.Length = (USHORT)strlen(name);
    s.MaximumLength = (USHORT)(s.Length + 2);
    ULONG id = 0;
    LONG r = LsaLookupAuthenticationPackage(h, &s, &id);
    LsaDeregisterLogonProcess(h);
    if (r != 0) return false;
    if (outId) *outId = id;
    return true;
}

// 认证包选择 + 消息类型（解锁 7 = KerbWorkstationUnlockLogon；登录 2 = KerbInteractiveLogon）
// 梯子顺序：0 Negotiate(官方示例做法) → 1 Kerberos → 2 MSV1_0(明文消息 2) → 3 NTLM(消息 2)
// 失败由 ReportResult 自动换下一档，成功后固化到 pkgmode.bin
static const wchar_t* kModeFile = L"C:\\ProgramData\\ControlPhoneUnlock\\pkgmode.bin";

static int LoadMode()
{
    std::string s = ReadUtf8(kModeFile);
    if (s.empty()) return 0;
    int m = atoi(s.c_str());
    return (m >= 0 && m <= 3) ? m : 0;
}

static void SaveMode(int m)
{
    FILE* f = _wfopen(kModeFile, L"wb");
    if (!f) return;
    char b[8]; sprintf(b, "%d", m);
    fwrite(b, 1, strlen(b), f);
    fclose(f);
    CpLog("认证方案切换为 %d", m);
}

static bool PickPackage(int mode, ULONG* pkg, int* usedMode, int* msgType)
{
    if (pkg) *pkg = 0;
    if (usedMode) *usedMode = mode;

    switch (mode)
    {
    case 0:
        if (LookupPackageId("Negotiate", pkg)) { if (msgType) *msgType = 7; return true; }
        // 退到 Kerberos
        // fallthrough
    case 1:
        if (LookupPackageId("Kerberos", pkg)) { if (usedMode) *usedMode = 1; if (msgType) *msgType = 7; return true; }
        // fallthrough
    case 2:
        if (LookupPackageId("MICROSOFT_AUTHENTICATION_PACKAGE_V1_0", pkg))
        {
            if (usedMode) *usedMode = 2; if (msgType) *msgType = 2; return true;
        }
        // fallthrough
    default:
        if (LookupPackageId("NTLM", pkg)) { if (usedMode) *usedMode = 3; if (msgType) *msgType = 2; return true; }
    }
    return false;
}

// 解锁场景必须把密码用 CredProtect 包一层，LSASS 才会解开（登录场景明文即可）
static std::wstring CredProtectPwd(const std::wstring& pw)
{
    if (pw.empty()) return pw;
    DWORD cch = 0;
    CRED_PROTECTION_TYPE type = CredUnprotected;
    if (!CredProtectW(FALSE, (LPWSTR)pw.c_str(), (DWORD)(pw.size() + 1), NULL, &cch, &type))
    {
        if (GetLastError() != ERROR_INSUFFICIENT_BUFFER) return std::wstring();
    }
    if (cch == 0) cch = (DWORD)pw.size() * 4 + 64;
    std::vector<wchar_t> buf((size_t)cch + 2);
    DWORD cap = (DWORD)buf.size();
    if (!CredProtectW(FALSE, (LPWSTR)pw.c_str(), (DWORD)(pw.size() + 1), &buf[0], &cap, &type))
        return std::wstring();
    buf[cap] = 0;
    return std::wstring(&buf[0]);
}

static HRESULT PackUnlockSerialization(const CredStore& csIn,
                                       CREDENTIAL_PROVIDER_USAGE_SCENARIO cpus,
                                       CREDENTIAL_PROVIDER_CREDENTIAL_SERIALIZATION* pcpcs)
{
    CredStore cs = csIn;
    if (cs.domain.empty()) {
        wchar_t name[256] = {0};
        DWORD len = 255;
        if (GetComputerNameW(name, &len)) cs.domain.assign(name);
    }

    int mode = LoadMode();
    int usedMode = mode;
    int msgType = (cpus == CPUS_UNLOCK_WORKSTATION) ? 7 : 2;
    ULONG pkg = 0;
    if (!PickPackage(mode, &pkg, &usedMode, &msgType)) {
        CpLog("找不到认证包（方案 %d）", mode);
        return E_FAIL;
    }
    // 登录场景固定用 2（KerbInteractiveLogon），解锁按方案走
    if (cpus != CPUS_UNLOCK_WORKSTATION) msgType = 2;


    std::wstring pwd = cs.password;
    if (cpus == CPUS_UNLOCK_WORKSTATION) {
        std::wstring prot = CredProtectPwd(cs.password);
        if (!prot.empty()) pwd = prot;
        else CpLog("CredProtect 失败（错误 %lu），退回明文", GetLastError());
    }

    size_t dwLen = cs.domain.size() * sizeof(wchar_t);
    size_t usLen = cs.user.size() * sizeof(wchar_t);
    size_t pwLen = pwd.size() * sizeof(wchar_t);
    size_t header = sizeof(CP_KERB_INTERACTIVE_UNLOCK_LOGON);
    size_t total = header + dwLen + usLen + pwLen + 3 * sizeof(wchar_t); // 末尾留 3 个 0

    BYTE* buf = (BYTE*)CoTaskMemAlloc(total);
    if (!buf) return E_OUTOFMEMORY;
    ZeroMemory(buf, total);

    CP_KERB_INTERACTIVE_UNLOCK_LOGON* kl = (CP_KERB_INTERACTIVE_UNLOCK_LOGON*)buf;
    kl->Logon.MessageType = (USHORT)msgType;
    kl->LogonId = 0;
    BYTE* p = buf + header;

    // 关键：三个 UNICODE_STRING 的 Buffer 必须是"相对本结构起始地址的字节偏移"，
    // 绝对指针会把 LSASS 带偏，直接回 0xC000000D（参数错误）。
    if (dwLen) {
        memcpy(p, cs.domain.c_str(), dwLen);
        kl->Logon.LogonDomainName.Buffer = (PWSTR)(p - buf);
        kl->Logon.LogonDomainName.Length = (USHORT)dwLen;
        kl->Logon.LogonDomainName.MaximumLength = (USHORT)(dwLen + sizeof(wchar_t));
        p += dwLen;
    } else {
        kl->Logon.LogonDomainName.Buffer = (PWSTR)(p - buf);
    }

    memcpy(p, cs.user.c_str(), usLen);
    kl->Logon.UserName.Buffer = (PWSTR)(p - buf);
    kl->Logon.UserName.Length = (USHORT)usLen;
    kl->Logon.UserName.MaximumLength = (USHORT)(usLen + sizeof(wchar_t));
    p += usLen;

    memcpy(p, pwd.c_str(), pwLen);
    kl->Logon.Password.Buffer = (PWSTR)(p - buf);
    kl->Logon.Password.Length = (USHORT)pwLen;
    kl->Logon.Password.MaximumLength = (USHORT)(pwLen + sizeof(wchar_t));

    pcpcs->ulAuthenticationPackage = pkg;
    pcpcs->clsidCredentialProvider = CLSID_NfcProvider;
    pcpcs->cbSerialization = (ULONG)total;
    pcpcs->rgbSerialization = buf;

    CpLog("打包 cpus=%d msg=%d pkg=%lu(方案%d) 域=%ls 用户=%ls 密码%s 共 %lu 字节",
          (int)cpus, msgType, pkg, usedMode, cs.domain.c_str(), cs.user.c_str(),
          (cpus == CPUS_UNLOCK_WORKSTATION) ? "已CredProtect" : "明文", (ULONG)total);
    return S_OK;
}

// ------------------------------------------------------------------ 凭据
static std::wstring SidOfUser(const std::wstring& domain, const std::wstring& user)
{
    std::wstring dom = domain;
    if (dom.empty()) {
        wchar_t name[256] = {0}; DWORD len = 255;
        if (GetComputerNameW(name, &len)) dom.assign(name);
    }
    PSID sid = NULL;
    SID_NAME_USE use;
    wchar_t sdom[256] = {0}; DWORD sdLen = 255;
    DWORD sidLen = 0;
    if (!LookupAccountNameW(dom.empty() ? NULL : dom.c_str(), user.c_str(), NULL, &sidLen, sdom, &sdLen, &use))
        if (GetLastError() != ERROR_INSUFFICIENT_BUFFER) return std::wstring();
    sid = (PSID)LocalAlloc(LMEM_FIXED, sidLen);
    if (!sid) return std::wstring();
    sdLen = 255;
    std::wstring out;
    if (LookupAccountNameW(dom.empty() ? NULL : dom.c_str(), user.c_str(), sid, &sidLen, sdom, &sdLen, &use)) {
        LPWSTR str = NULL;
        if (ConvertSidToStringSidW(sid, &str) && str) {
            out.assign(str);
            LocalFree(str);
        }
    }
    LocalFree(sid);
    return out;
}

class NfcCredential : public ICredentialProviderCredential2
{
public:
    NfcCredential(const CredStore& cs, CREDENTIAL_PROVIDER_USAGE_SCENARIO cpus)
        : _ref(1), _store(cs), _cpus(cpus)
    {
        _sid = SidOfUser(cs.domain, cs.user);
    }

    STDMETHODIMP QueryInterface(REFIID riid, void** ppv)
    {
        if (!ppv) return E_INVALIDARG;
        *ppv = NULL;
        if (IsEqualIID(riid, IID_IUnknown) || IsEqualIID(riid, IID_ICredentialProviderCredential))
        {
            *ppv = static_cast<ICredentialProviderCredential*>(this);
            AddRef();
            return S_OK;
        }
        if (IsEqualIID(riid, IID_ICredentialProviderCredential2))
        {
            *ppv = static_cast<ICredentialProviderCredential2*>(this);
            AddRef();
            return S_OK;
        }
        return E_NOINTERFACE;
    }
    STDMETHODIMP_(ULONG) AddRef() { return (ULONG)InterlockedIncrement((LONG*)&_ref); }
    STDMETHODIMP_(ULONG) Release()
    {
        LONG c = InterlockedDecrement((LONG*)&_ref);
        if (c == 0) delete this;
        return (ULONG)c;
    }

    // ICredentialProviderCredential2：告诉登录界面这个凭据属于哪个账户
    STDMETHODIMP GetUserSid(LPWSTR* ppszSid)
    {
        if (!ppszSid) return E_INVALIDARG;
        *ppszSid = NULL;
        if (_sid.empty()) return E_NOTIMPL;
        size_t cb = (_sid.size() + 1) * sizeof(wchar_t);
        LPWSTR p = (LPWSTR)CoTaskMemAlloc(cb);
        if (!p) return E_OUTOFMEMORY;
        memcpy(p, _sid.c_str(), cb);
        *ppszSid = p;
        return S_OK;
    }

    STDMETHODIMP Advise(ICredentialProviderCredentialEvents*) { return E_NOTIMPL; }
    STDMETHODIMP UnAdvise() { return E_NOTIMPL; }
    // 关键：磁贴被选中时，只有"确实有手机碰卡请求"才让 LogonUI 自动提交；
    // 否则老老实实等着，绝不乱猜密码。
    STDMETHODIMP SetSelected(BOOL* pbAutoLogon)
    {
        if (pbAutoLogon) *pbAutoLogon = AutoSubmittable(&_store) ? TRUE : FALSE;
        CpLog("SetSelected autoLogon=%d", (pbAutoLogon && *pbAutoLogon) ? 1 : 0);
        return S_OK;
    }
    STDMETHODIMP SetDeselected() { return S_OK; }

    STDMETHODIMP GetFieldState(DWORD dwFieldID,
                               CREDENTIAL_PROVIDER_FIELD_STATE* pcpfs,
                               CREDENTIAL_PROVIDER_FIELD_INTERACTIVE_STATE* pcpfis)
    {
        if (!pcpfs || !pcpfis || dwFieldID >= FIELD_COUNT) return E_INVALIDARG;
        *pcpfis = CPFIS_NONE;
        *pcpfs = CPFS_DISPLAY_IN_BOTH;
        return S_OK;
    }

    STDMETHODIMP GetStringValue(DWORD dwFieldID, LPWSTR* ppwsz)
    {
        if (!ppwsz) return E_INVALIDARG;
        *ppwsz = NULL;
        std::wstring v;
        if (dwFieldID == FIELD_LABEL) v = AutoSubmittable(&_store) ? L"正在用手机解锁…" : (FailRecent() ? L"上次没被接受，请照常输密码" : L"手机碰一下 NFC 标签");
        else if (dwFieldID == FIELD_USER) v = _store.user;
        else if (dwFieldID == FIELD_SUBMIT) v = L"";    // 按钮不显示文字
        else return E_INVALIDARG;

        size_t cb = (v.size() + 1) * sizeof(wchar_t);
        LPWSTR p = (LPWSTR)CoTaskMemAlloc(cb);
        if (!p) return E_OUTOFMEMORY;
        memcpy(p, v.c_str(), cb);
        *ppwsz = p;
        return S_OK;
    }

    STDMETHODIMP GetBitmapValue(DWORD, HBITMAP*) { return E_NOTIMPL; }
    STDMETHODIMP GetCheckboxValue(DWORD, BOOL*, LPWSTR*) { return E_NOTIMPL; }
    STDMETHODIMP GetSubmitButtonValue(DWORD dwFieldID, DWORD* pdwAdjacentTo)
    {
        if (!pdwAdjacentTo || dwFieldID != FIELD_SUBMIT) return E_INVALIDARG;
        *pdwAdjacentTo = FIELD_USER;
        return S_OK;
    }
    STDMETHODIMP GetComboBoxValueCount(DWORD, DWORD*, DWORD*) { return E_NOTIMPL; }
    STDMETHODIMP GetComboBoxValueAt(DWORD, DWORD, LPWSTR*) { return E_NOTIMPL; }
    STDMETHODIMP SetStringValue(DWORD, LPCWSTR) { return E_NOTIMPL; }
    STDMETHODIMP SetCheckboxValue(DWORD, BOOL) { return E_NOTIMPL; }
    STDMETHODIMP SetComboBoxSelectedValue(DWORD, DWORD) { return E_NOTIMPL; }
    STDMETHODIMP CommandLinkClicked(DWORD dwFieldID)
    {
        CpLog("用户点了登录按钮（磁贴有请求=%d）", AutoSubmittable(&_store) ? 1 : 0);
        return S_OK;
    }

    STDMETHODIMP GetSerialization(CREDENTIAL_PROVIDER_GET_SERIALIZATION_RESPONSE* pcpgsr,
                                  CREDENTIAL_PROVIDER_CREDENTIAL_SERIALIZATION* pcpcs,
                                  LPWSTR* ppwszOptionalStatusText,
                                  CREDENTIAL_PROVIDER_STATUS_ICON* pcpsiOptionalStatusIcon)
    {
        if (!pcpgsr || !pcpcs) return E_INVALIDARG;
        *pcpgsr = CPGSR_NO_CREDENTIAL_NOT_FINISHED;
        if (ppwszOptionalStatusText) *ppwszOptionalStatusText = NULL;
        if (pcpsiOptionalStatusIcon) *pcpsiOptionalStatusIcon = CPSI_NONE;
        ZeroMemory(pcpcs, sizeof(*pcpcs));

        // 没有手机碰卡请求就绝不交密码：避免 Windows 因为枚举顺序把保存的密码乱试一遍
        if (!AutoSubmitReady(&_store)) {
            CpLog("GetSerialization: 没有待处理的碰卡请求，拒绝提交");
            if (ppwszOptionalStatusText) {
                const wchar_t* msg = L"请先把手机碰一下 NFC 标签";
                size_t cb = (wcslen(msg) + 1) * sizeof(wchar_t);
                LPWSTR p = (LPWSTR)CoTaskMemAlloc(cb);
                if (p) { memcpy(p, msg, cb); *ppwszOptionalStatusText = p; }
            }
            return S_OK;
        }

        AutoReq req;
        bool byReq = AutoReqPending(&req);
        HRESULT hr = PackUnlockSerialization(_store, _cpus, pcpcs);
        if (FAILED(hr)) {
            CpLog("打包失败 hr=0x%08x", (unsigned)hr);
            return hr;
        }
        ConsumeToken();
        // 注意：这里不消费 auto.req。锁屏还停在"只显示时钟"那层时，这次提交会被 LogonUI 丢掉
        // （实测 20:29:03：打包+提交都发生了，但从不回报结果）。请求要留到锁屏被推进到凭据页后
        // 重新枚举那一次再提交，才能真正被采纳；成功时由 ReportResult 里的 ConsumeAutoReq 收尾。
        CpLog("提交解锁凭据 user=%ls pkg=%lu 来源=%s reqId=%lld（请求保留，等锁屏推进后重试）",
              _store.user.c_str(), pcpcs->ulAuthenticationPackage,
              byReq ? "auto.req" : "token.bin", byReq ? req.id : 0);
        *pcpgsr = CPGSR_RETURN_CREDENTIAL_FINISHED;
        return S_OK;
    }

    STDMETHODIMP ReportResult(LONG ntstatus, LONG, LPWSTR* ppwszOptionalStatusText,
                              CREDENTIAL_PROVIDER_STATUS_ICON* pcpsiOptionalStatusIcon)
    {
        if (ppwszOptionalStatusText) *ppwszOptionalStatusText = NULL;
        if (pcpsiOptionalStatusIcon) *pcpsiOptionalStatusIcon = CPSI_NONE;
        CpLog("LogonUI 回报结果 0x%08x", (unsigned)ntstatus);

        // 自愈阶梯：结构/包不被接受时，下次换下一个认证方案再试
        if ((unsigned)ntstatus == 0xC000000D ||   // STATUS_INVALID_PARAMETER
            (unsigned)ntstatus == 0xC00000BB ||   // STATUS_NOT_SUPPORTED
            (unsigned)ntstatus == 0xC00000FE)     // STATUS_NO_SUCH_PACKAGE
        {
            int m = LoadMode();
            if (m < 3) SaveMode(m + 1);
            else CpLog("四个认证方案都试过了仍被拒（需人工定档）");
        } else if ((unsigned)ntstatus == 0) {
            CpLog("解锁成功（方案 %d）", LoadMode());
        } else {
            // 密码错 / 用户不存在等，不换方案，保留当前档
            CpLog("认证失败（非结构问题）0x%08x，方案 %d 保持不变", (unsigned)ntstatus, LoadMode());
        }
        // 结果分档：只有"真被采纳"或"密码/用户错"才收尾；结构类失败保留请求重试
        if ((unsigned)ntstatus == 0) {
            ConsumeAutoReq();          // 成功：请求用完即弃，下次碰卡再写
        } else if ((unsigned)ntstatus == 0xC000006D ||   // STATUS_LOGON_FAILURE
                   (unsigned)ntstatus == 0xC0000064) {   // STATUS_NO_SUCH_USER
            ConsumeToken(); ConsumeAutoReq(); WriteFailStamp();
        } else {
            CpLog("结构类失败，保留 auto.req 等锁屏推进后再提交一次");
        }
        return S_OK;
    }

private:
    ~NfcCredential() {}
    volatile LONG _ref;
    CredStore _store;
    CREDENTIAL_PROVIDER_USAGE_SCENARIO _cpus;
    std::wstring _sid;
};

// ------------------------------------------------------------------ 提供程序
class NfcProvider;
static DWORD WINAPI PollProc(LPVOID param);

class NfcProvider : public ICredentialProvider
{
    friend DWORD WINAPI PollProc(LPVOID);

public:
    NfcProvider() : _ref(1), _cpus(CPUS_INVALID), _events(NULL), _ctx(0),
                    _thread(NULL), _stop(0) {}
    ~NfcProvider()
    {
        StopPoll();
        if (_events) {
            ICredentialProviderEvents* e = _events; _events = NULL; e->Release();
        }
    }

    STDMETHODIMP QueryInterface(REFIID riid, void** ppv)
    {
        if (!ppv) return E_INVALIDARG;
        *ppv = NULL;
        if (IsEqualIID(riid, IID_IUnknown) || IsEqualIID(riid, IID_ICredentialProvider))
        {
            *ppv = static_cast<ICredentialProvider*>(this);
            AddRef();
            return S_OK;
        }
        return E_NOINTERFACE;
    }
    STDMETHODIMP_(ULONG) AddRef() { return (ULONG)InterlockedIncrement((LONG*)&_ref); }
    STDMETHODIMP_(ULONG) Release()
    {
        LONG c = InterlockedDecrement((LONG*)&_ref);
        if (c == 0) delete this;
        return (ULONG)c;
    }

    STDMETHODIMP SetUsageScenario(CREDENTIAL_PROVIDER_USAGE_SCENARIO cpus, DWORD)
    {
        _cpus = cpus;
        CpLog("SetUsageScenario cpus=%d", (int)cpus);
        return S_OK;
    }

    STDMETHODIMP SetSerialization(const CREDENTIAL_PROVIDER_CREDENTIAL_SERIALIZATION*)
    {
        return E_NOTIMPL;
    }

    STDMETHODIMP Advise(ICredentialProviderEvents* pcpe, UINT_PTR upAdviseContext)
    {
        if (_events) { _events->Release(); }
        _events = pcpe;
        if (_events) _events->AddRef();
        _ctx = upAdviseContext;
        StartPoll();
        return S_OK;
    }

    STDMETHODIMP UnAdvise()
    {
        StopPoll();
        if (_events) { ICredentialProviderEvents* e = _events; _events = NULL; e->Release(); }
        _ctx = 0;
        return S_OK;
    }

    STDMETHODIMP GetFieldDescriptorCount(DWORD* pdwCount)
    {
        if (!pdwCount) return E_INVALIDARG;
        *pdwCount = FIELD_COUNT;
        return S_OK;
    }

    STDMETHODIMP GetFieldDescriptorAt(DWORD dwIndex, CREDENTIAL_PROVIDER_FIELD_DESCRIPTOR** ppcpfd)
    {
        if (!ppcpfd || dwIndex >= FIELD_COUNT) return E_INVALIDARG;
        *ppcpfd = NULL;

        CREDENTIAL_PROVIDER_FIELD_DESCRIPTOR* d = (CREDENTIAL_PROVIDER_FIELD_DESCRIPTOR*)
            CoTaskMemAlloc(sizeof(CREDENTIAL_PROVIDER_FIELD_DESCRIPTOR));
        if (!d) return E_OUTOFMEMORY;
        ZeroMemory(d, sizeof(*d));
        d->dwFieldID = dwIndex;
        d->guidFieldType = GUID_NULL;

        const wchar_t* label = (dwIndex == FIELD_LABEL) ? L"NFC 解锁" : (dwIndex == FIELD_USER ? L"账户" : L"登录");
        if (dwIndex == FIELD_LABEL) d->cpft = CPFT_LARGE_TEXT;
        else if (dwIndex == FIELD_USER) d->cpft = CPFT_SMALL_TEXT;
        else d->cpft = CPFT_SUBMIT_BUTTON;   // BandKey 同款：带一个登录按钮，LogonUI 才把它当"可提交"的凭据

        size_t cb = (wcslen(label) + 1) * sizeof(wchar_t);
        d->pszLabel = (LPWSTR)CoTaskMemAlloc(cb);
        if (!d->pszLabel) { CoTaskMemFree(d); return E_OUTOFMEMORY; }
        memcpy(d->pszLabel, label, cb);

        *ppcpfd = d;
        return S_OK;
    }

    STDMETHODIMP GetCredentialCount(DWORD* pdwCount, DWORD* pdwDefault, BOOL* pbAutoLogonWithDefault)
    {
        if (!pdwCount) return E_INVALIDARG;
        *pdwCount = 0;
        if (pdwDefault) *pdwDefault = CREDENTIAL_PROVIDER_NO_DEFAULT;
        if (pbAutoLogonWithDefault) *pbAutoLogonWithDefault = FALSE;

        // 解锁 cpus=2；Win10 常把解锁走成 cpus=1(LOGON)，两者都支持
        if (_cpus != CPUS_UNLOCK_WORKSTATION && _cpus != CPUS_LOGON) return S_OK;

        CredStore cs;
        unsigned long stage = 0;
        if (!LoadCredStore(&cs, &stage)) {
            CpLog("cred.bin 不可用 stage=%lu", stage);
            return S_OK;
        }

        std::wstring cur;
        if (!CurrentConsoleUser(&cur)) return S_OK;
        if (_wcsicmp(cur.c_str(), cs.user.c_str()) != 0) {
            CpLog("用户不匹配 会话=%ls 存储=%ls", cur.c_str(), cs.user.c_str());
            return S_OK;
        }

        // 实测结论（2026-12-25 19:40 自检）：只有"枚举那一刻就已经有待处理请求"时，
        // LogonUI 才会走 pbAutoLogonWithDefault 这条自动提交路（220ms 解开、无人按键）。
        // 所以平时必须 0 块（和 BandKey 空闲时一样），请求一到再变 1 块：
        // 数量 0→1 会让 LogonUI 重新枚举，那一轮就是"枚举时已有请求"，自动提交才会发生。
        bool ready = AutoSubmittable(&cs);
        if (!ready) {
            CpLog("GetCredentialCount 空闲 → 0 块（等碰卡请求）");
            return S_OK;                      // 0 块 + NO_DEFAULT + 不自动登录，密码框照常是默认
        }
        *pdwCount = 1;
        if (pdwDefault) *pdwDefault = 0;
        if (pbAutoLogonWithDefault) *pbAutoLogonWithDefault = TRUE;
        CpLog("GetCredentialCount 有碰卡请求 → 1 块 default=0 autologon=1");
        return S_OK;
    }

    STDMETHODIMP GetCredentialAt(DWORD dwIndex, ICredentialProviderCredential** ppcpc)
    {
        if (!ppcpc || dwIndex != 0) return E_INVALIDARG;
        *ppcpc = NULL;

        CredStore cs;
        if (!LoadCredStore(&cs)) return E_FAIL;
        std::wstring cur;
        if (!CurrentConsoleUser(&cur)) return E_FAIL;
        if (_wcsicmp(cur.c_str(), cs.user.c_str()) != 0) return E_FAIL;
        // 只在有请求时才给这块凭据，和 GetCredentialCount 的 0→1 保持一致
        if (!AutoSubmittable(&cs)) return E_FAIL;
        NfcCredential* c = new NfcCredential(cs, _cpus);
        if (!c) return E_OUTOFMEMORY;
        *ppcpc = c;
        return S_OK;
    }

private:
    void StartPoll()
    {
        if (_thread) return;
        _stop = 0;
        _thread = CreateThread(NULL, 0, PollProc, this, 0, NULL);
        if (_thread) CpLog("令牌轮询线程已启动");
    }
    void StopPoll()
    {
        _stop = 1;
        if (_thread) {
            WaitForSingleObject(_thread, 1500);
            CloseHandle(_thread);
            _thread = NULL;
        }
    }
    void NotifyChange()
    {
        if (_events) {
            CpLog("发现令牌 → 通知 LogonUI 刷新");
            _events->CredentialsChanged(_ctx);
        }
    }
    bool Ready()
    {
        CredStore cs;
        if (!LoadCredStore(&cs)) return false;
        return AutoSubmitReady(&cs);
    }
    long long ReqId()
    {
        AutoReq r;
        return AutoReqPending(&r) ? r.id : 0;
    }

    volatile LONG _ref;
    CREDENTIAL_PROVIDER_USAGE_SCENARIO _cpus;
    ICredentialProviderEvents* _events;
    UINT_PTR _ctx;
    HANDLE _thread;
    volatile LONG _stop;
};

static DWORD WINAPI PollProc(LPVOID param)
{
    NfcProvider* p = (NfcProvider*)param;
    bool lastReady = false;
    long long lastId = 0;
    while (p->_stop == 0)
    {
        Sleep(200);
        if (p->_stop) break;
        if (p->_cpus != CPUS_UNLOCK_WORKSTATION && p->_cpus != CPUS_LOGON) continue;
        bool now = p->Ready();
        long long id = now ? p->ReqId() : 0;
        // 请求出现、换新的请求、或请求失效（被取用/超时）→ 都通知 LogonUI 重新枚举
        if (now != lastReady || (now && id != lastId)) {
            lastReady = now;
            lastId = id;
            p->NotifyChange();
            if (now) CpLog("发现碰卡请求 id=%lld → 通知 LogonUI", id);
            else CpLog("碰卡请求已失效 → 通知 LogonUI 复位");
        }
    }
    return 0;
}

// ------------------------------------------------------------------ 凭据筛选器
// 令牌有效且会话用户与存储一致时，把密码/PIN 等其它磁贴先藏起来：
// LogonUI 手里只剩"我们这一个"可选凭据，就会像 Windows Hello 那样直接在锁屏时钟界面自动提交，
// 不需要任何人按键盘把界面切到"输入密码"状态。
class NfcFilter : public ICredentialProviderFilter
{
public:
    NfcFilter() : _ref(1) {}

    STDMETHODIMP QueryInterface(REFIID riid, void** ppv)
    {
        if (!ppv) return E_INVALIDARG;
        *ppv = NULL;
        if (IsEqualIID(riid, IID_IUnknown) || IsEqualIID(riid, IID_ICredentialProviderFilter))
        {
            *ppv = static_cast<ICredentialProviderFilter*>(this);
            AddRef();
            return S_OK;
        }
        return E_NOINTERFACE;
    }
    STDMETHODIMP_(ULONG) AddRef() { return (ULONG)InterlockedIncrement((LONG*)&_ref); }
    STDMETHODIMP_(ULONG) Release()
    {
        LONG c = InterlockedDecrement((LONG*)&_ref);
        if (c == 0) delete this;
        return (ULONG)c;
    }

    STDMETHODIMP Filter(CREDENTIAL_PROVIDER_USAGE_SCENARIO cpus, DWORD dwFlags,
                        GUID* rgclsidProviders, BOOL* rgbAllow, DWORD cProviders)
    {
        // 1.5.0 起磁贴常驻、靠 auto.req 触发自动提交，不再隐藏密码/PIN 磁贴：
        // 万一自动提交被拒，用户仍能照常输密码登录，不会把自己锁在门外。
        (void)cpus; (void)dwFlags; (void)rgclsidProviders; (void)cProviders;
        if (rgbAllow) return S_OK;
        return S_OK;
    }

    STDMETHODIMP UpdateRemoteCredential(const CREDENTIAL_PROVIDER_CREDENTIAL_SERIALIZATION*,
                                        CREDENTIAL_PROVIDER_CREDENTIAL_SERIALIZATION*)
    {
        return E_NOTIMPL;
    }

private:
    ~NfcFilter() {}
    volatile LONG _ref;
};

// ------------------------------------------------------------------ 类厂与导出
class NfcClassFactory : public IClassFactory
{
public:
    NfcClassFactory(bool filter) : _ref(1), _filter(filter) {}
    STDMETHODIMP QueryInterface(REFIID riid, void** ppv)
    {
        if (!ppv) return E_INVALIDARG;
        *ppv = NULL;
        if (IsEqualIID(riid, IID_IUnknown) || IsEqualIID(riid, IID_IClassFactory))
        {
            *ppv = static_cast<IClassFactory*>(this);
            AddRef();
            return S_OK;
        }
        return E_NOINTERFACE;
    }
    STDMETHODIMP_(ULONG) AddRef() { return (ULONG)InterlockedIncrement((LONG*)&_ref); }
    STDMETHODIMP_(ULONG) Release()
    {
        LONG c = InterlockedDecrement((LONG*)&_ref);
        if (c == 0) delete this;
        return (ULONG)c;
    }
    STDMETHODIMP CreateInstance(IUnknown* pUnkOuter, REFIID riid, void** ppv)
    {
        if (pUnkOuter) return CLASS_E_NOAGGREGATION;
        IUnknown* p = _filter ? (IUnknown*)(ICredentialProviderFilter*)new NfcFilter()
                              : (IUnknown*)(ICredentialProvider*)new NfcProvider();
        if (!p) return E_OUTOFMEMORY;
        HRESULT hr = p->QueryInterface(riid, ppv);
        p->Release();
        return hr;
    }
    STDMETHODIMP LockServer(BOOL) { return S_OK; }

private:
    ~NfcClassFactory() {}
    volatile LONG _ref;
    bool _filter;
};

extern "C" __declspec(dllexport) HRESULT __stdcall DllGetClassObject(REFCLSID rclsid, REFIID riid, void** ppv)
{
    if (!ppv) return E_INVALIDARG;
    *ppv = NULL;
    bool isProv = IsEqualCLSID(rclsid, CLSID_NfcProvider);
    bool isFilt = IsEqualCLSID(rclsid, CLSID_NfcFilter);
    if (!isProv && !isFilt) return CLASS_E_CLASSNOTAVAILABLE;
    CpLog("DllGetClassObject 被调用（%s）", isFilt ? "筛选器" : "凭据提供程序");

    NfcClassFactory* f = new NfcClassFactory(isFilt);
    if (!f) return E_OUTOFMEMORY;
    HRESULT hr = f->QueryInterface(riid, ppv);
    f->Release();
    return hr;
}

extern "C" __declspec(dllexport) HRESULT __stdcall DllCanUnloadNow()
{
    return S_FALSE;   // 简单起见常驻不解载
}

extern "C" BOOL __stdcall DllMain(HINSTANCE hInst, DWORD reason, LPVOID)
{
    if (reason == DLL_PROCESS_ATTACH) {
        DisableThreadLibraryCalls(hInst);
        CpLog("DLL 载入");
    }
    return TRUE;
}
