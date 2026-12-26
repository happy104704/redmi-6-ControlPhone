# NFC：为什么"只有开着那个页面才响应"，以及怎么让它后台也响应

## 1. 两种读卡方式，不能混用

| 方式 | 页面在前台 | 页面不在前台 | 需要清单声明 | 副作用 |
|---|---|---|---|---|
| **Reader Mode**（`enableReaderMode`） | ✅ | ❌ 完全收不到（`onPause` 必须注销） | 不需要 | 独占读卡，别的 NFC 应用读不到同一张卡 |
| **系统分发**（intent-filter） | 会被 Reader Mode 抢在前面 | ✅ | 必须声明 | 触发时会拉起一个 Activity |

`NfcUnlockActivity` 用的是 Reader Mode：

```kotlin
onResume() → adapter.enableReaderMode(this, { tag -> onTag(tag) }, FLAGS, null)
onPause()  → adapter.disableReaderMode(this)
```

这就是"只有停在 NFC 页面才响应"的根因：读卡能力绑在页面上，页面一走读卡器就关了。

页面不在前台时，系统按 `ACTION_NDEF_DISCOVERED` → `ACTION_TECH_DISCOVERED` → `ACTION_TAG_DISCOVERED` 的优先级，去找**清单里声明过的应用**。早期版本一条 NFC 分发都没声明，标签被系统交给了手机上别的 NFC 应用（钱包 / 门禁卡 / 快捷指令），本应用收不到——表现就是"回桌面碰卡毫无反应，电脑侧日志也没有新请求"。

## 2. 1.20.2 的做法：透明中转页

```xml
<activity
    android:name=".NfcTagGate"
    android:exported="true"
    android:theme="@android:style/Theme.Translucent.NoTitleBar"
    android:noHistory="true"
    android:excludeFromRecents="true"
    android:taskAffinity=""
    android:launchMode="singleTop">
    <intent-filter>
        <action android:name="android.nfc.action.NDEF_DISCOVERED" />
        <category android:name="android.intent.category.DEFAULT" />
        <data android:mimeType="text/plain" />
    </intent-filter>
    <intent-filter>
        <action android:name="android.nfc.action.TECH_DISCOVERED" />
        <category android:name="android.intent.category.DEFAULT" />
    </intent-filter>
    <meta-data android:name="android.nfc.action.TECH_DISCOVERED"
               android:resource="@xml/nfc_tech_filter" />
</activity>
```

`NfcTagGate.onCreate` 的顺序很关键：

1. 读 `EXTRA_TAG` → 检查开关、绑定 UID；
2. 若标签里有 `CPUNLOCK:地址:端口`，顺手把配置改成标签里的（换网段免手改）；
3. **立刻 `finish()`** —— 界面不闪；
4. 在不绑 Activity 生命周期的作用域里发 `/unlock` 或 `/lock`，用 Toast 报结果。

所以它在桌面、在别的 App、甚至锁屏状态下碰卡都能触发；页面在前台时 Reader Mode 优先，不会重复发两次请求。

`res/xml/nfc_tech_filter.xml` 覆盖 `NfcA+Ndef`、`NfcA+MifareClassic`、`NfcA+MifareUltralight`、`NdefFormatable`、`NfcB`、`NfcF`、`NfcV`、`IsoDep`。tech-list 内部是"同时具备"，多个 tech-list 之间是"或"。

## 3. 写标签：让桌面触发不弹"选择打开方式"

NFC 页「写入」按钮做两件事：

```kotlin
val text = "CPUNLOCK:$host:$port"
NdefRecord.createTextRecord("zh", text)                       // 文本记录：自带地址端口
NdefRecord.createApplicationRecord("com.techbao.controlphone") // AAR：系统直接拉起本应用
```

- **有 AAR**：系统不弹选择框，也不和别的 NFC 应用抢；
- 只读标签会回「这张标签是只读的」；未格式化的走 `NdefFormatable.format()` 自动格式化后写入；
- **写入会覆盖标签原有内容**，如果贴纸还被门禁/钱包用，就别写。

## 4. 排查顺序（桌面碰卡没反应）

1. 系统 NFC 是否打开；
2. 本应用是否被省电策略冻结（小米：应用信息 → 省电策略「无限制」、允许「后台弹出界面」/自启动）；
3. 包里是否真有 `NfcTagGate` 与两条 intent-filter：`aapt2 dump xmltree --file AndroidManifest.xml app.apk`；
4. 是否被别的 NFC 应用抢占（先用这些应用读一次、或在系统里改默认处理）；
5. 手机电脑 IP/端口/密钥是否一致（`/status` 单独能通吗）。

## 5. 边界

- Android 不允许把标签广播给后台 Service，所以"后台碰卡"必然有一次极短的应用启动；本方案做到零 UI，只弹一个 Toast，个别 ROM 仍可能有一帧白闪。
- 小米/澎湃的「NFC 智能选卡」「门禁卡模拟」优先级高于普通应用，同抢会弹选择框 → 用 AAR 或改默认处理。
- 中转页只认绑定的 UID，换标签要先进原页面「学习标签」重绑。
