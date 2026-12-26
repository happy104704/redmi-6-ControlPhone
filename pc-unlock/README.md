# pc-unlock —— Windows 端

三件东西，一份源码：

| 文件 | 作用 |
|---|---|
| `src/Program.cs` | 托盘主程序（单文件，.NET Framework WinForms）：HTTP 服务、判锁、投放 `auto.req`/`token.bin`、设置页、自检、安装/卸载凭据组件与服务 |
| `src/LockTest.cs` | 判锁自检工具：直接打印 WTS 原始字节、识别 `SessionFlags` 的真实偏移 |
| `cp/NfcUnlockCredentialProvider.cpp` | 凭据提供程序（LogonUI 加载，替用户提交密码） |
| `cp/NfcCredProviderTest.cpp` | 组件自检：能否加载、枚举、序列化 |
| `cp/Nudge.cpp` | 由 SYSTEM 服务在 `WinSta0\Winlogon` 桌面拉起，点一下空格把锁屏推进到凭据页 |

## 编译

```powershell
cd cp
pwsh -File build.ps1          # 产出 cp\build\*.dll / *.exe
cd ..
pwsh -File build-tray.ps1     # 把上面三个产物嵌进 dist\ControlPhone-PC解锁服务.exe
```

步骤、安装顺序、验收与卸载见 [../docs/build.md](../docs/build.md)；机制见 [../docs/architecture.md](../docs/architecture.md)。

## 运行期文件（都不进仓库）

```
C:\ProgramData\ControlPhoneUnlock\
  cred.bin      登录密码（DPAPI 加密）
  auto.req      待处理解锁请求（CP 枚举时消费）
  token.bin     兜底令牌（exp;uid;nonce + HMAC）
  cp.log        凭据组件日志（LogonUI 回报结果）
  svc.log       点一下服务日志（注入结果）
  nudge.ok      点一下回执
  NfcUnlockCredProvider.dll / ControlPhoneNudge.exe / NfcCredProviderTest.exe
```

托盘日志在 `%TEMP%\ControlPhoneUnlock\pc.log`。
