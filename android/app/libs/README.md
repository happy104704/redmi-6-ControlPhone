# app/libs —— 厂商 SDK 放这里

本目录**故意不含** `xms-wearable-sdk.aar`：

- 它属于小米穿戴（XMS）SDK，授权不允许随本仓库分发；
- 应用里 `WearableBridge.kt` 依赖 `com.xiaomi.xms.wearable.*`，没有它 Gradle 会编译失败。

获取方式：

1. 到小米穿戴开放平台 / 「小米运动健康」开发者示例工程下载 XMS SDK；
2. 把 `xms-wearable-sdk.aar` 放到本目录；
3. 确认 `app/build.gradle.kts` 里有：

```kotlin
implementation(files("libs/xms-wearable-sdk.aar"))
```

4. `proguard-rules.pro` 已保留 `-dontwarn com.xiaomi.**`，aar 自带 `proguard.txt`，无需额外 keep。

> 只想用「手机遥控手机 + NFC 解锁电脑」、不用手环的话，可以把 `WearableBridge.kt` 及其调用一起摘掉（首页手环入口、`Protocol` 里的手环消息分支），这样不依赖厂商 SDK 也能编。
