# build.ps1 —— 编译锁屏解锁三件套（DLL + 组件自检 + 「点一下」服务端程序）
#
# 需要 MinGW-w64 的 g++（脚本依次找：环境变量 MINGW_BIN 指定的目录、仓库内 _toolchain\mingw64\bin、PATH）
#
#   pwsh -File build.ps1
#
# 产物全部落在本目录下的 build\，不会碰任何交付目录。

$ErrorActionPreference = 'Stop'
$here   = Split-Path -Parent $MyInvocation.MyCommand.Path
$outDir = Join-Path $here 'build'
if (-not (Test-Path $outDir)) { New-Item -ItemType Directory -Path $outDir -Force | Out-Null }

$candidates = @()
if ($env:MINGW_BIN) { $candidates += (Join-Path $env:MINGW_BIN 'g++.exe') }
$candidates += (Join-Path $here '..\..\_toolchain\mingw64\bin\g++.exe')
$candidates += (Join-Path $here '..\..\_toolchain\mingw64\mingw64\bin\g++.exe')

$gpp = $null
foreach ($c in $candidates) { if (Test-Path -LiteralPath $c) { $gpp = $c; break } }
if (-not $gpp) {
    $cmd = Get-Command g++ -ErrorAction SilentlyContinue
    if ($cmd) { $gpp = $cmd.Source }
}
if (-not $gpp) {
    throw '找不到 g++。请安装 MinGW-w64（x86_64），把它的 bin 加进 PATH，或设置环境变量 MINGW_BIN 指向该目录。'
}
Write-Host "使用编译器：$gpp"

$common = @('-O2', '-s', '-Wall', '-Wno-unknown-pragmas', '-static')

# 1) 凭据提供程序（LogonUI 加载的 DLL）
Write-Host '编译 NfcUnlockCredProvider.dll …'
& $gpp @($common + @(
    '-shared', '-o', (Join-Path $outDir 'NfcUnlockCredProvider.dll'),
    (Join-Path $here 'NfcUnlockCredentialProvider.cpp'),
    '-static-libgcc', '-static-libstdc++',
    '-lole32', '-loleaut32', '-lsecur32', '-lcrypt32', '-ladvapi32', '-lwtsapi32', '-lcredui', '-luuid'
))
if ($LASTEXITCODE -ne 0) { throw "DLL 编译失败（$LASTEXITCODE）" }

# 2) 组件自检（不登录也能验证 DLL 能否被加载、枚举与序列化是否正常）
Write-Host '编译 NfcCredProviderTest.exe …'
& $gpp @($common + @(
    '-o', (Join-Path $outDir 'NfcCredProviderTest.exe'),
    (Join-Path $here 'NfcCredProviderTest.cpp'),
    '-static-libgcc', '-static-libstdc++', '-lole32', '-luuid'
))
if ($LASTEXITCODE -ne 0) { throw "自检工具编译失败（$LASTEXITCODE）" }

# 3)「点一下」——由 SYSTEM 服务在 Winlogon 桌面拉起，敲空格把锁屏推进到凭据页
Write-Host '编译 ControlPhoneNudge.exe …'
& $gpp @($common + @(
    '-municode', '-o', (Join-Path $outDir 'ControlPhoneNudge.exe'),
    (Join-Path $here 'Nudge.cpp'),
    '-static-libgcc', '-static-libstdc++', '-luser32', '-lkernel32'
))
if ($LASTEXITCODE -ne 0) { throw "Nudge 编译失败（$LASTEXITCODE）" }

Get-ChildItem $outDir | ForEach-Object { "  {0,-30} {1,10:N0} B" -f $_.Name, $_.Length }
Write-Host '完成。下一步：把三个产物放好，编译托盘（见 docs/build.md 第 2 节）。' -ForegroundColor Green
