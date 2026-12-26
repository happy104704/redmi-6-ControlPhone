# build-tray.ps1 —— 编译 PC 托盘（.NET Framework / WinForms，单文件 exe）
#
# 依赖：Windows 自带的 csc.exe（.NET Framework 4.x），以及先用 cp\build.ps1 生成的三个产物
#   cp\build\NfcUnlockCredProvider.dll
#   cp\build\NfcCredProviderTest.exe
#   cp\build\ControlPhoneNudge.exe
#
# 用法：pwsh -File build-tray.ps1        →  产物 dist\ControlPhone-PC解锁服务.exe
#
# 三个产物会以“资源”嵌进 exe：托盘第一次点「启用」时把它们写到
# C:\ProgramData\ControlPhoneUnlock\，所以交付时只需要一个 exe。

$ErrorActionPreference = 'Stop'
$here = Split-Path -Parent $MyInvocation.MyCommand.Path

$csc = 'C:\Windows\Microsoft.NET\Framework64\v4.0.30319\csc.exe'
if (-not (Test-Path -LiteralPath $csc)) { throw "找不到 csc.exe（$csc）。请确认系统装了 .NET Framework 4.x。" }

$res = @{}
foreach ($n in 'NfcUnlockCredProvider.dll', 'NfcCredProviderTest.exe', 'ControlPhoneNudge.exe') {
    $p = Join-Path $here "cp\build\$n"
    if (-not (Test-Path -LiteralPath $p)) { throw "缺少 $p —— 先跑 cd cp; pwsh -File build.ps1" }
    $res[$n] = $p
}

$distDir = Join-Path $here 'dist'
if (-not (Test-Path $distDir)) { New-Item -ItemType Directory -Path $distDir -Force | Out-Null }
$out = Join-Path $distDir 'ControlPhone-PC解锁服务.exe'

$args = @(
    '/nologo', '/target:winexe', '/optimize', '/platform:anycpu', '/codepage:65001',
    "/win32icon:$(Join-Path $here 'src\app.ico')",
    "/out:$out"
)
foreach ($n in $res.Keys) { $args += "/resource:$($res[$n]),$n" }
$args += '/r:System.dll', '/r:System.Windows.Forms.dll', '/r:System.Drawing.dll',
         '/r:System.ServiceProcess.dll', '/r:System.Management.dll', '/r:System.Web.Extensions.dll'
$args += (Join-Path $here 'src\Program.cs')

Write-Host "csc 编译托盘 …"
& $csc @args
if ($LASTEXITCODE -ne 0) { throw "编译失败（$LASTEXITCODE）：参数必须用数组 & $csc @args 传，否则 /resource:… 会被拆开报 CS1566" }

$fi = Get-Item -LiteralPath $out
"  产物：{0}  {1:N0} B" -f $fi.Name, $fi.Length
(Get-Item $out).VersionInfo | Select-Object FileVersion, ProductVersion | Format-List | Out-String
Write-Host '完成。直接运行这个 exe 即出现托盘图标；第一次用请在设置页点「启用」。' -ForegroundColor Green
