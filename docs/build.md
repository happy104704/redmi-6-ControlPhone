# 构建与安装

## 0. 环境

| 组件 | 需要 |
|---|---|
| Android | JDK 17、Gradle 8.9、Android SDK Platform 34 + Build-Tools（zipalign / apksigner） |
| 厂商 SDK | `app/libs/xms-wearable-sdk.aar`（小米穿戴 SDK，**不在仓库里**，自己从官方开放平台/示例拿到） |
| PC 托盘 | Windows 自带的 `csc.exe`（.NET Framework 4.x）+ `System.Web.Extensions.dll` |
| 凭据组件 | MinGW-w64（x86_64）的 `g++`，或 Visual Studio 的 cl（本仓库脚本走 MinGW） |
| 签名 | 任意自签名 keystore（自己生成，**不要**用别人的） |

---

## 1. Android App

```bash
export JAVA_HOME=/path/to/jdk-17
export ANDROID_HOME=/path/to/Android/Sdk

cd android
gradle :app:assembleRelease --no-daemon --console=plain
# 产物：app/build/outputs/apk/release/app-release-unsigned.apk
```

> 仓库根目录的 `android/` 就是原工程根（`rootProject.name = "ControlPhone"`、`include(":app")`），
> 没有 Gradle Wrapper，用系统 gradle 或自己 `gradle wrapper` 生成。

对齐 + 签名（**输出先落临时目录，确认无误再拷到你要发布的位置**）：

```bash
BT=$ANDROID_HOME/build-tools/34.0.0
$BT/zipalign -f 4 app-release-unsigned.apk /tmp/aligned.apk
$BT/apksigner sign --ks my.jks --ks-pass pass:****** --key-pass pass:****** \
  --ks-key-alias mykey --v1-signing-enabled true --v2-signing-enabled true \
  --v3-signing-enabled true --out ControlPhone-signed.apk /tmp/aligned.apk
$BT/apksigner verify --print-certs ControlPhone-signed.apk
```

版本号在 `app/build.gradle.kts`（当前 `versionCode 107` / `versionName "1.20.2"`）；关于页显示的是**运行时读 `PackageManager`** 的真值，不用改常量。

**没有 AAR 时**：Kotlin 会因找不到 `com.xiaomi.xms.wearable` 编译失败。把 aar 放进 `android/app/libs/` 即可；`app/build.gradle.kts` 里已有 `implementation(files("libs/xms-wearable-sdk.aar"))`，并且 `proguard-rules.pro` 已留 `-dontwarn com.xiaomi.**`。

---

## 2. PC 端三件套

### 2.1 编译 DLL / 自检 / Nudge

```powershell
cd pc-unlock\cp
pwsh -File build.ps1
# 产物：cp\build\NfcUnlockCredProvider.dll / NfcCredProviderTest.exe / ControlPhoneNudge.exe
```

找不到 g++ 时，设置 `MINGW_BIN` 指向 MinGW 的 `bin`，或把 `_toolchain\mingw64\bin` 放好。

### 2.2 编译托盘（把三件套嵌进 exe）

```powershell
cd pc-unlock
pwsh -File build-tray.ps1
# 产物：pc-unlock\dist\ControlPhone-PC解锁服务.exe
```

注意：`csc` 的参数必须用数组 `& $csc @args` 传，否则 `/resource:path,name` 会被拆开、报 CS1566。

---

## 3. 安装（电脑）

1. 把 `ControlPhone-PC解锁服务.exe` 放到一个固定目录（建议 `D:\Tools\ControlPhone\`），双击运行 → 托盘出现图标。
2. 右键托盘 →「设置」：
   - **端口**（默认 8769）、**密钥**（自己生成 32 位 hex）；
   - **电脑登录密码**（写进 `cred.bin`，DPAPI 加密）；
   - **白名单**：勾「允许任意标签」= 任意 UID 放行；否则填手机页「学习标签」读到的 UID。
3. 点「**启用**」。它会做这些事（都是幂等的，重复点等于重装/升级）：
   - 把内嵌的三个产物写到 `C:\ProgramData\ControlPhoneUnlock\`；
   - 注册凭据提供程序 CLSID `{7F3E1A24-9C55-4E0B-9B7A-2D1C6B8E4F31}` 与过滤器 `{9C1E2B77-4A31-4C0E-8D2A-5F6B9E3A1C48}`；
   - 安装 SYSTEM 服务 `ControlPhoneNudge`（`ImagePath` = 本 exe `--service`）；
   - `netsh advfirewall` 放行入站 TCP 端口（域/专用/公用三个配置文件）。
4. 点「保存」写回 `config.json`（与 exe 同目录）。

> 全部步骤都收在界面按钮里，不需要手跑脚本 —— 少一步就会出"组件是旧版/没装"的问题。

---

## 4. 安装（手机）

1. 装 APK（同签名可覆盖升级）。
2. 打开无障碍服务：设置 → 无障碍 → 遥控手机 → 开启（这是被控手势的执行核心）。
3. 首页「工具」→「NFC 解锁电脑」：填电脑局域网 IP、端口、同一个密钥 → 「学习标签」碰一下绑定 UID。
4. 想桌面触发免弹框：在「标签」里点「写入」并把贴纸碰一下（会覆盖标签原内容，写 `CPUNLOCK:ip:port` + AAR）。

权限说明（只有这些，没有通讯录/短信/定位）：

```
NFC、INTERNET、ACCESS_NETWORK_STATE、WAKE_LOCK、TURN_SCREEN_ON、
REQUEST_INSTALL_PACKAGES、MODIFY_AUDIO_SETTINGS、QUERY_ALL_PACKAGES（列出全部可启动应用，供快捷应用选择）
```

---

## 5. 验收（4 步）

1. 手机/脚本 `GET /status` → `{"ok":true,"state":"unlocked"|"locked","message":"agent 在线"}`
2. 故意用错密钥发 `/unlock` → `401 签名不匹配`（证明校验在工作）
3. 锁屏后 `POST /unlock` → 1～6 s 内桌面自动出现；日志三份对得上：
   `%TEMP%\ControlPhoneUnlock\pc.log`（请求与状态）、`C:\ProgramData\ControlPhoneUnlock\cp.log`（`LogonUI 回报结果 0x00000000` / `解锁成功`）、`svc.log`（`注入结果 = True`）
4. `POST /lock` → `{"ok":true,"state":"locked"}`；再 `/unlock` 能开

---

## 6. 卸载

1. 托盘设置页点「停用/卸载」（移除 CLSID 注册、停止并删除 `ControlPhoneNudge` 服务、清防火墙规则）。
2. 手动兜底（管理员 PowerShell）：

```powershell
sc.exe stop ControlPhoneNudge
sc.exe delete ControlPhoneNudge
Remove-Item 'C:\ProgramData\ControlPhoneUnlock' -Recurse -Force
```

3. 手机端：卸载 App 即可（NFC 页与中转页随包卸载）。

---

## 7. 常见问题

| 现象 | 原因 | 处置 |
|---|---|---|
| 手机连不上 | 防火墙/端口/IP 不对 | `/status` 单独测；`bindAddress 0.0.0.0`；同网段 |
| 碰卡只亮屏、不进屋 | 凭据组件是旧版或没启用 | 托盘设置页重新点「启用」 |
| 电脑解开了但手机报失败 | 判锁偏移读错 / 读超时太短 | 用 1.5.7 及以上；读超时 ≥ 30 s 或超时后轮询 `/status` |
| 锁屏停在时钟层 | nudge 没注入成功 | 看 `svc.log` 的 `注入结果`；重装「点一下」服务 |
| `0xC000006D` / `0xC000006A` | 密码或用户名不对 | 设置页重录登录密码 |
| `0xC000000D` | 认证方案被拒（已自动换下一套） | 再碰一次 |
| 桌面碰卡无反应 | NFC 分发没声明 / 被别家抢占 | 见 [nfc.md](nfc.md) 排查顺序 |
| 手环端装机即重启 | rpk 骨架与 manifest 不一致 | 本仓库未含手环端，暂不涉及 |
