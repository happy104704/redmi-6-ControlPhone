# 接口：手机/脚本 → 电脑（HTTP + HMAC-SHA256）

> 这条接口是"碰标签"背后的实际数据格式。**任何能发 HTTP 的设备都能用**：脚本、树莓派、ESP32、计划任务、快捷指令。

## 1. 传输

| 项 | 约定 |
|---|---|
| 协议 | 明文 HTTP/1.1（自建 TCP 服务，不是 IIS/nginx） |
| 方法 | `POST`（服务端不校验方法，带同样头的 `GET` 也接受） |
| 请求体 | **无**（服务端只读请求头；body 会被忽略） |
| 连接 | `Connection: close`，一问一答 |
| 端口 | `config.json` 的 `port`（默认 **8769**，示例里常见 53353 只是本机改过） |
| 监听 | `bindAddress`（默认 `0.0.0.0`），需防火墙放行入站 TCP |

路径规范化：`Split('?')[0].TrimEnd('/')`，所以 `/unlock/`、`/unlock?x=1` 都等于 `/unlock`。

## 2. 端点

| 端点 | 需要签名 | 行为 | 典型耗时 |
|---|---|---|---|
| `POST /unlock` | ✅ | 唤醒显示器 →（若锁着）写 `auto.req` + 两次点屏保 → 等自动提交（≤6 s）→ 没成投令牌 + 轮询（≤20 s） | 0.3 s ～ 26 s |
| `POST /lock` | ✅ | 作废 pending → `LockWorkStation()` → 最多等 3 s 确认 | 0.2 ～ 3 s |
| `GET /status` | ❌ | 只读 WTS 会话状态 | < 50 ms |
| `GET /diag` | ❌（仅本机） | 排障文本：版本、判锁原始字节、组件是否在位 | < 50 ms |

## 3. 三个头 + 签名

```
X-CP-UID : 标签 UID，大写、无冒号            例 04A1B2C3
X-CP-TS  : Unix 时间戳「秒」（不是毫秒）       例 1798207278
X-CP-SIG : lowercase_hex( HMAC-SHA256( secret, "<path>|<UID>|<TS>" ) )
```

- `<path>` **带前导斜杠**：`/unlock`、`/lock`
- 分隔符是半角 `|`，两边无空格
- 输出 32 字节 hex、**小写**（服务端把请求头转小写后做字符串全等比较）
- 时间窗 `windowSec`（默认 60 s），两端要校时

自检向量（自己实现时先对一遍）：

```
secret = 0123456789abcdef0123456789abcdef
data   = /unlock|04A1B2C3|1798207278
sig    = <用你的实现算，和电脑端 /diag 里的校验逻辑对一下即可>
```

> 说明：仓库里不放任何真实密钥。第一次运行托盘时自己生成一个 32 位 hex 填进设置页，手机填同一个。

## 4. 校验顺序与失败

1. `secret` 为空 → `401 PC 端未配置密钥`
2. 缺 `X-CP-UID` → `401 缺少 X-CP-UID`
3. `allowedUids` 非空且不含该 UID → `401 UID xxx 不在白名单`
4. `X-CP-TS` 非整数 → `400`；时间差 > `windowSec` → `401 时间戳偏差过大`
5. 签名不等 → `401 签名不匹配`

## 5. 响应

```json
{"ok":true,"state":"unlocked","message":"已通过 NFC 解锁锁屏"}
```

| 字段 | 说明 |
|---|---|
| `ok` | 业务是否达成（`/unlock` = 会话真解开；`/lock` = 指令已发） |
| `state` | `unlocked` / `locked`（auth 错误为 `auth`，未知端点为 `none`） |
| `message` | 人可读原因，直接展示 |
| `uptime` / `uids` / `port` | 仅 `/status` |

HTTP 码：`200` 已处理（`ok` 可能 false）、`400` 请求格式/TS 非法、`401` 认证类、`404` 未知端点。

## 6. 客户端要点

1. **读超时 ≥ 30 s**（`/unlock` 最坏 26 s）。若只能设 12 s，超时后每 600 ms 轮询 `/status`，见到目标状态就算成功 —— 以状态为准，不以 HTTP 应答为准。
2. **"自动"档 = 两次请求**：先 `/status`，`unlocked` 就 `/lock`，否则 `/unlock`。
3. `/lock` 会清 pending；串行发送，别和 `/unlock` 并发。
4. 空 body + `Content-Length: 0`；有些库会发 chunked，服务端不解析 chunk，可能读超时。

## 7. 现成触发方式

### PowerShell

```powershell
$ip='192.168.1.10'; $port=8769
$secret='<你的 32 位 hex>'; $uid='04A1B2C3'; $path='/unlock'

$ts=[DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
$h=[System.Security.Cryptography.HMACSHA256]::new([Text.Encoding]::UTF8.GetBytes($secret))
$sig=(-join ($h.ComputeHash([Text.Encoding]::UTF8.GetBytes("$path|$uid|$ts")) |
        ForEach-Object { $_.ToString('x2') }))

Invoke-RestMethod -Uri "http://${ip}:${port}${path}" -Method Post -TimeoutSec 30 `
  -Headers @{ 'X-CP-UID'=$uid; 'X-CP-TS'="$ts"; 'X-CP-SIG'=$sig } | ConvertTo-Json -Compress
```

### Python（仅标准库）

```python
import hmac, hashlib, time, json, urllib.request

SECRET = b'<你的 32 位 hex>'
UID, HOST = '04A1B2C3', '192.168.1.10:8769'

def cp(path):                       # '/unlock' | '/lock' | '/status'
    ts  = str(int(time.time()))
    sig = hmac.new(SECRET, f'{path}|{UID}|{ts}'.encode(), hashlib.sha256).hexdigest()
    req = urllib.request.Request(f'http://{HOST}{path}', method='POST',
        headers={'X-CP-UID': UID, 'X-CP-TS': ts, 'X-CP-SIG': sig})
    with urllib.request.urlopen(req, timeout=30) as r:
        return json.loads(r.read())

print(cp('/status'))
print(cp('/unlock'))
```

### curl + openssl

```bash
SECRET='<你的 32 位 hex>'; UID='04A1B2C3'; P='/unlock'; TS=$(date +%s)
SIG=$(printf '%s|%s|%s' "$P" "$UID" "$TS" | openssl dgst -sha256 -hmac "$SECRET" -r | cut -c1-64)
curl -s -X POST "http://192.168.1.10:8769${P}" \
     -H "X-CP-UID: ${UID}" -H "X-CP-TS: ${TS}" -H "X-CP-SIG: ${SIG}"
```

### ESP32（mbedtls）

```cpp
String hmacHex(const char* key, const String& data);   // mbedtls_md_hmac + 逐字节 %02x 补零
// 必须 NTP 校时；ts 用秒；给 HTTPClient 设 30 s 超时；只发 /status 与 /unlock 最稳
```

## 8. 不走 HTTP 的兜底（文件级，仅本机）

托盘本质是把请求翻译成文件，路径 `C:\ProgramData\ControlPhoneUnlock\`：

- `auto.req`：`id=<随机>` / `ts=<epoch 秒>` / `uid=<大写 UID>` 三行 → CP 自动提交密码（还需 nudge 把锁屏推进凭据页）
- `token.bin`：`exp=<epoch>;uid=<UID>;nonce=<8位>` + `mac=HMAC-SHA256(secret, 该串)` → 一次性令牌，约 55 s 有效

需要写 `ProgramData` 的权限（一般 SYSTEM/管理员），只建议在自己电脑上做兜底。

## 9. 安全

- 明文 HTTP：同网段可嗅探 `secret`。只在自家局域网用，别做公网映射。
- `secret` 就是钥匙；泄露后到设置页改新的，并同步手机与标签。
- `allowedUids` 为空 = 任意 UID 放行；UID 不是安全边界，安全全靠签名。
