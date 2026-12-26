# ControlPhone · 遥控手机 & 碰一碰解锁电脑

一个**全自研**的小工具集：用手机遥控另一台手机（无障碍手势 + 局域网指令），戴手表也能操作，并且**手机碰一下 NFC 标签就能解锁 / 闭锁 Windows 电脑**（走系统凭据提供程序，真正免密，不是模拟按键）。

> 全部代码为自己重写 / 自己实现，不修改、不逆向任何商业 App；不含授权校验、不含广告、不上传任何数据。

![PC 托盘设置页](docs/images/pc-settings.png)

---

## 功能

| 模块 | 能力 | 状态 |
|---|---|---|
| **手机端 App**（Android 7.0+） | 局域网被控：点击、滑动、双击、音量、快捷应用、光标/滚动条；被控端无需 root，用无障碍服务执行手势 | ✅ 真机可用 |
| **手表端快应用**（小米 Vela） | 手表当遥控器：方向/确认、音量、快捷应用、切换目标手机、显示 IP | ✅ 真机可用 |
| **NFC 解锁电脑** | 手机碰标签 → 局域网 HTTP → Windows 解锁 / 闭锁 / 查状态；锁屏由**自定义凭据提供程序**自动提交密码，解锁后直接回桌面 | ✅ 真机可用（Win10/11） |
| **后台碰卡**（1.20.2） | 退回桌面、切到别的 App 也能碰卡触发；透明中转页，不闪界面 | ✅ 真机可用 |
| **写标签** | App 内把 `CPUNLOCK:地址:端口` + AAR 写进 NFC 贴纸，桌面触发不弹“选择打开方式” | ✅ 真机可用 |

## 三个组件

```
┌──────────────────────────┐        LAN / HTTP        ┌───────────────────────────┐
│ 手机 App (Android)        │◀──── 控制指令 / 状态 ────▶│ 被控手机（同一 App）       │
│  ├ 无障碍服务执行手势      │                          │  无障碍服务 + 光标浮层      │
│  ├ 手环桥（XMS SDK）       │                          └───────────────────────────┘
│  └ NFC 页 / 后台中转页     │
└──────────┬───────────────┘
           │ HTTP + HMAC-SHA256（端口可配，默认 8769）
           ▼
┌────────────────────────────────────────────────────────────┐
│ PC 托盘（C# / WinForms）                                      │
│  ├ /unlock /lock /status  (自建 TCP + HTTP/1.1)              │
│  ├ 判锁：WTS WTSSessionInfoEx=25，SessionFlags @16            │
│  ├ 投放 auto.req / token.bin                                 │
│  └ 调 SYSTEM 服务在 Winlogon 桌面点一下，把锁屏推进凭据页       │
├────────────────────────────────────────────────────────────┤
│ 凭据提供程序 NfcUnlockCredProvider.dll（C++，LogonUI 加载）    │
│  SYSTEM 服务 ControlPhoneNudge（令牌复制 + CreateProcessAsUser）│
└────────────────────────────────────────────────────────────┘
```

原理细节（为什么普通进程无法在锁屏上“按键”、为什么必须点一下空格、判锁偏移为什么是 16）见 **[docs/architecture.md](docs/architecture.md)**。

## 快速开始（解锁电脑）

1. **电脑**：运行 `ControlPhone-PC解锁服务`（本仓库不含预编译 exe，需自行编译，见 [docs/build.md](docs/build.md)）。在设置页录入电脑登录密码与密钥，点「启用」（安装凭据 DLL 与点一下服务），放行防火墙端口。
2. **手机**：装 App → 首页「工具」→「NFC 解锁电脑」→ 填电脑 IP、端口、同一个密钥 →「学习标签」碰一下绑定 UID。
3. **用**：桌面/锁屏状态下碰标签 → 电脑自动解锁；再碰一下锁定。想彻底免弹框，先在「标签」里点「写入」把 AAR 写进贴纸。

接口层的完整协议（请求头、签名拼串、响应 JSON、PowerShell/Python/curl/ESP32 触发代码）见 **[docs/protocol.md](docs/protocol.md)** —— 你可以用任意脚本、树莓派、ESP32 触发同一套动作。

## 版本

| 组件 | 本仓库对应版本 | 说明 |
|---|---|---|
| Android App | **1.20.2（versionCode 107）** | 后台碰卡 + 写标签（[docs/nfc.md](docs/nfc.md)） |
| PC 托盘 / 凭据组件 | **1.5.7** | 判锁偏移修正（`SessionFlags` @16） |
| Vela 手环快应用 | 1.12.0 | 本仓库**未包含**（见下方“未包含内容”） |

## 仓库结构

```
android/                 Android App 源码（Kotlin + Compose，无障碍服务是执行核心）
  app/src/main/java/com/techbao/controlphone/
    MainActivity.kt          首页 / 我的 / 设置
    ControlAccessibilityService.kt  手势、节点查找、光标
    LanBridge.kt / Protocol.kt      局域网收发与被控协议
    NfcUnlockActivity.kt      碰卡解锁页（Reader Mode）
    NfcTagGate.kt             后台碰卡中转页（透明、无 UI）
    ui/components/AppUi.kt    统一深色组件
pc-unlock/
  src/Program.cs          托盘主程序：HTTP 服务、判锁、投放请求、设置页、自检
  src/LockTest.cs         判锁自检工具
  cp/NfcUnlockCredentialProvider.cpp   凭据提供程序（LogonUI 里提交密码）
  cp/NfcCredProviderTest.cpp           组件自检
  cp/Nudge.cpp            SYSTEM “点一下”服务（写 Winlogon 桌面）
docs/                    原理、协议、构建、NFC 四篇文档
```

## 构建

- **Android**：Gradle 8.9 + JDK 17 + Android SDK 34 → `:app:assembleRelease` → zipalign → apksigner。**注意 `app/libs/xms-wearable-sdk.aar` 不在仓库里**（见下）。
- **PC**：托盘用 `csc.exe` 编译（资源里嵌 DLL/exe）；DLL 与 Nudge 用 MinGW-w64 g++，见 `pc-unlock/cp/build.ps1`。

详细命令、签名、安装/卸载顺序：[docs/build.md](docs/build.md)。

## 未包含内容（有意为之）

| 项 | 原因 | 你怎么用 |
|---|---|---|
| `xms-wearable-sdk.aar`（小米穿戴 SDK） | 厂商 SDK，不允许随开源仓库分发 | 从「小米运动健康」开放平台/示例工程获取，放进 `android/app/libs/` |
| 预编译 APK / exe / 手环 rpk | 二进制不便于审阅，也避免“装来源不明的包” | 自己编译；或在你自己的 Release 里附 |
| Vela 手环快应用源码 | 基于第三方快应用骨架重打包，授权状态需评估 | 后续单独评估后再决定是否开源 |
| 本机配置 / 密钥 / 证书 | 安全 | 仓库只提供 `config.example.json` |

## 安全与合规

- 明文 HTTP、共享密钥即钥匙：**只在自己的局域网使用**，不要把端口映射到公网，不要公开你的 `secret`。
- 本项目只应作用于**你自己的设备**。把它用于他人的电脑属于非法侵入，作者不承担任何责任。
- 凭据提供程序会读取你录入的登录密码（DPAPI 加密存盘），请自行评估风险；卸载见 `docs/build.md`。
- 无任何遥测、无联网上报、无授权校验。

## 已知限制

- Android 不允许把 NFC 标签交给后台 Service，所以“后台碰卡”必然拉起一次透明 Activity（本方案已做到零 UI、只弹一个 Toast）。
- 小米/澎湃的「NFC 智能选卡」「门禁卡模拟」会和本应用抢同一张标签，必要时写 AAR 或在系统里改默认处理。
- 锁屏解锁的可靠性依赖 Windows 版本与凭据交互细节；部分机器上“点一下”没成时，屏幕会亮着但停在时钟层，需要动一下鼠标。
- 手环端依赖小米穿戴 SDK，只有 Android 手机 + 小米手环/手表组合可用。

## 路线图

- [ ] `cpctl` 命令行（内置签名与轮询），方便计划任务/快捷指令触发
- [ ] 面板显示“最后一次碰卡结果”历史
- [ ] 手环端授权评估后决定开源方式
- [ ] Linux/macOS 端（蓝牙/NFC 唤醒部分）

## License

[MIT](LICENSE)。文档与图片同许可。

---

## English (short)

**ControlPhone** is a self-built toolkit: an Android app that remote-controls another Android phone over LAN (accessibility gestures, no root), an optional Xiaomi Vela watch app, and an NFC-tag triggered **Windows unlock/lock** path that uses a custom **credential provider** (real password submission inside LogonUI, not key injection).

Three parts: Android app (`android/`), Windows tray + credential provider (`pc-unlock/`), and docs (`docs/`). HTTP protocol with HMAC-SHA256 is documented in `docs/protocol.md`, so any script/ESP32/Pi can trigger it. Vendor SDK (Xiaomi XMS aar) and prebuilt binaries are intentionally **not** included. MIT licensed. Use it only on devices you own.
