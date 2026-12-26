# 原理：碰一碰解锁 / 闭锁 Windows

> 这一篇只讲机制，不讲怎么装。想直接发请求看 [protocol.md](protocol.md)，想编译看 [build.md](build.md)。

## 一句话

**闭锁 = 调一条系统 API；解锁 = 让 Windows 自己的凭据提供程序把密码交出去。**

## 1. 为什么不"模拟按键输密码"

Windows 锁屏后的桌面结构：

```
Session 1
├─ Default 桌面   你的程序平时跑在这里
└─ Winlogon 桌面  安全桌面：LogonUI.exe 画锁屏、跑凭据提供程序，LSA 在这里校验密码
```

`WinSta0\Winlogon` 是受保护桌面：普通用户态进程连读都不行，`SendInput` / 合成按键在它上面无效。所以：

- ❌ 模拟键盘输入密码 —— 进不去安全桌面
- ❌ 计划任务里拉个进程去"点一下" —— 进不了 LogonUI 的枚举流程
- ❌ 改注册表自动登录 —— 那管的是"下次登录"，不是"解锁当前锁屏"

唯一合法路径：**让 LogonUI 自己认为"用户已授权"，并替用户提交密码**。

## 2. 凭据提供程序（Credential Provider，CP）

`NfcUnlockCredProvider.dll` 由 LogonUI 加载，运行在可信进程里。它做三件事：

1. **枚举时看前情**：`GetCredentialCount` 检查 `C:\ProgramData\ControlPhoneUnlock\auto.req` 是否存在；存在就把自己这块磁贴顶成默认并带 `pbAutoLogonWithDefault`。
2. **自己组装序列化**：`GetSerialization` 按 `KERB_INTERACTIVE_UNLOCK_LOGON` 填用户名/密码，交给 LSA —— 这一步不需要任何按键。
3. **回执与消费**：`ReportResult` 成功（`0x00000000`）或密码错（`0xC000006A`）/ 无此用户（`0xC0000064`）时才删 `auto.req`。

> ⚠ 关键坑：**提交过程中绝对不能删 `auto.req`**。`GetCredentialCount` 会被反复调用，删早了第二次枚举就看不到请求，磁贴回退、登录被取消。表现就是"`cp.log` 里明明 `LogonUI 回报结果 0x00000000`，桌面却没开"。

密码只存在 `cred.bin`（DPAPI 加密），由 CP 在 LogonUI 进程里解密读取，**从不经过 HTTP**。

序列化还有两个老坑（都已在代码里处理）：

- 结构里的字符串必须用**相对偏移**（`PWSTR` 指向自己的缓冲区），不能用绝对指针，否则 LSASS 恒回 `0xC000000D`；
- 认证包 ID = 0 不是失败，别拿它当判错依据。

## 3. 为什么还要"点一下空格"

锁屏有个前置状态：**只显示时钟/壁纸**。停在这一层时 LogonUI 根本不枚举凭据提供程序——写了 `auto.req` 也没人看。这就是"碰了卡还得手动动一下鼠标才弹出密码框"的真相。

解法：SYSTEM 的 `ControlPhoneNudge` 服务复制 winlogon 进程令牌，用 `CreateProcessAsUser` 把 `ControlPhoneNudge.exe` 送进 `WinSta0\Winlogon` 桌面，`SetThreadDesktop` 之后合成两次空格（写请求后 350 ms 与 1.2 s 各一次）：

- 第一次：把锁屏从"时钟层"推进到"凭据页"；
- 一旦推进，LogonUI 开始枚举 CP → 看到 `auto.req` → 磁贴顶成默认 → Windows 自己提交密码 → 解锁。

必须闭环：动作做完写 `nudge.ok` / `ok:injected` 回执、日志固定 `C:\ProgramData\ControlPhoneUnlock\svc.log`。没有回执就只能如实报"没成"，不能猜。

## 4. 判锁：WTS，不是"看起来锁没锁"

`WTSQuerySessionInformation(WTS_CURRENT_SERVER_HANDLE, sid, WTSSessionInfoEx = 25, …)` 返回的 `WTSINFOEX` 实际布局：

| 偏移 | 字段 |
|---|---|
| @0 | Level（=1） |
| @4 | 填充 |
| @8 | SessionId |
| @12 | **SessionState**（活跃会话恒 0 = WTSActive） |
| @16 | **SessionFlags**（0 = locked，1 = unlocked） |
| @20 | WinStationName（`Console`） |

历史 bug（v1.5.6 及更早）：读的是 **@12**，那是 `SessionState`，活跃会话永远是 0 → **永远判成 locked**。后果是每次碰卡都当"需要解锁"去投请求、快速路径永远"没解开"、掉进 20 秒令牌兜底；手机等到超时查 `/status` 又看到 `locked`，于是报"电脑没解开"，可电脑其实早开了。

v1.5.7 的修法：先用 `WTSGetActiveConsoleSessionId()` 反推——`@8` 命中就读 @16，`@4` 命中就读 @12，值只接受 0/1，异常返回负码再由 `SessionState()` 退回桌面名判法。

## 5. 完整时序

| 步 | 发生什么 | 为什么必须 |
|---|---|---|
| 1 | 手机算 `HMAC-SHA256(secret, "/unlock\|UID\|TS")` 发 `POST /unlock` | 电脑只认签名，UID 只是标识 |
| 2 | 托盘校验密钥、白名单、±60 s 时间窗、签名 | 否则同网段任何人都能开你的电脑 |
| 3 | **唤醒显示器**，250 ms 后再读一次状态 | 显示器 DPMS 关闭时 LogonUI 可能没起来，注入与枚举都落空 |
| 4 | 若 `locked` → 写 `auto.req`（`id`/`ts`/`uid` 三行） | 给 CP 的"有人授权"凭证 |
| 5 | 同时触发两次 nudge（350 ms、1.2 s） | 把锁屏从时钟层推进到凭据页 |
| 6 | LogonUI 枚举 CP → 磁贴默认 → `GetSerialization` 提交 → LSA 校验 | 唯一合法路径 |
| 7 | `ReportResult` 成功 → 消费 `auto.req` → `SessionFlags` 变 1 | 状态变了才算解锁成功 |
| 8 | 等最多 6 s；没成就投兜底令牌 `token.bin`（`exp`/`uid`/`nonce` + `mac`）+ 再点一次，轮询最多 20 s | CP 没及时看到请求、或多套认证方案被拒（`0xC000000D`）时的第二条路 |
| 9 | 返回 `{"ok":true,"state":"unlocked","message":"…"}` | 手机据此判定；超时则手机自己轮询 `/status` 定性 |

## 6. 闭锁为什么简单

```
POST /lock → 作废未消费的 auto.req / token.bin
           → LockWorkStation()（等价 Win+L）
           → 轮询 20 次 × 150 ms 确认 SessionFlags 变 1
```

先作废很关键：否则下次锁屏时残留的解锁请求会自动把密码提交一遍，等于"刚锁上又解开"。`LockWorkStation` 是异步生效的，只能等状态真变 `locked` 再回报。

## 7. 三条走过但不通的路（省得再试）

| 做法 | 为什么不行 |
|---|---|
| 模拟键盘输入密码 | 安全桌面不接受外来输入注入 |
| 计划任务 / SYSTEM 跑 ps1 "点屏保" | 拉不起能在 Winlogon 桌面输入的进程（必须复制 winlogon 令牌 + `CreateProcessAsUser`） |
| 纯后台服务收 NFC | Android 不允许把标签交给 Service，必须起 Activity（见 [nfc.md](nfc.md)） |
| 直接改自动登录 | 只影响下次登录，不解当前锁屏 |
