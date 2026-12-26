# 参与贡献

欢迎 PR，但请先读这三条，能省很多来回。

## 1. 提交前必须自测

| 改动 | 最低验证 |
|---|---|
| Android | 编译通过 + 真机安装 + 相关页面能走通（碰卡改动必须桌面/锁屏都试一次） |
| 凭据组件 / Nudge | `NfcCredProviderTest.exe` 通过 + 锁屏实测一次解锁 |
| 托盘 | `/status` `/unlock` `/lock` 三条 curl 全过 |
| 文档 | 命令能照抄执行；不要写死某个人的 IP/密钥 |

## 2. 不要提交

- `config.json`、`cred.bin`、`token.bin`、`auto.req` 等运行期文件
- keystore、证书、密码、`.env`
- 预编译的 APK / exe / rpk（放你自己的 Release，不进仓库）
- 厂商 SDK（`*.aar`），请让使用者自行获取

## 3. 代码约定

- Android：Kotlin + Compose，2 空格缩进；新 UI 走 `ui/components/AppUi.kt` 的统一组件，别再写一套颜色。
- 托盘：单文件 `Program.cs`（.NET Framework 4.x，只用 csc 能编的语法），不要引 NuGet。
- C++：MinGW 与 MSVC 都要能编（别用只有 cl 支持的扩展）。
- 注释写"为什么"，不写"做了什么"；踩过的坑把现象+根因写清（这个项目一半价值在踩坑记录里）。

## 4. 提交信息

```
<模块>: <一句话结论>

<为什么这么改 / 复现步骤 / 验证方式>
```

例：`pc: 判锁改读 SessionFlags@16，修"电脑解开了还报失败"`
