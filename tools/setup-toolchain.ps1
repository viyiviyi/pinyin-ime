#requires -Version 5.1
<#
  一次性准备 Android 构建环境（不需要 Android Studio）。

  这套工程和同一个工作区里的 tv-browser / bili-tv / lan-audio-share 共用同一份工具链。
  宿主是**工作区根**下的 tools-cache（不在任何项目目录里），本工程的 tools-cache 是
  指向它的目录联接；已经读得到就直接用，读不到就按工作区根那份重建联接，都没有时报错。

  跑完得到：
    tools-cache\jdk17\                       JDK 17
    tools-cache\gradle-8.7\                  Gradle
    tools-cache\android-sdk\                 Android SDK（platforms/android-34、build-tools/34.0.0）
    local.properties                         把 SDK 路径告诉 Gradle
#>
$ErrorActionPreference = 'Stop'

$root  = Split-Path -Parent $PSScriptRoot
$cache = Join-Path $root 'tools-cache'
# 共享工具链的宿主：工作区根下独立一份，不属于任何项目
$shared = Join-Path (Split-Path -Parent $root) 'tools-cache'

$needJava   = Join-Path $cache 'jdk17\bin\java.exe'
$needGradle = Join-Path $cache 'gradle-8.7\bin\gradle.bat'
$needSdk    = Join-Path $cache 'android-sdk\platforms\android-34\android.jar'

function Test-Ready {
    (Test-Path $needJava) -and (Test-Path $needGradle) -and (Test-Path $needSdk)
}

if (-not (Test-Ready)) {
    # 工作区根那份就是共享工具链本体，这里用目录联接指过去（不需要管理员权限）
    if (Test-Path (Join-Path $shared 'jdk17\bin\java.exe')) {
        Write-Host "复用 $shared"
        $existing = Get-Item -LiteralPath $cache -Force -ErrorAction SilentlyContinue
        if ($null -ne $existing) {
            if ($existing.LinkType -eq 'Junction') {
                # 目录联接只能用 rmdir 删链接本身：Remove-Item -Recurse 会顺着链接
                # 把工作区根那份共享工具链整个删掉
                & cmd /c "rmdir `"$cache`""
            } else {
                Remove-Item -Recurse -Force $cache
            }
        }
        & cmd /c "mklink /J `"$cache`" `"$shared`"" | Out-Null
        if ($LASTEXITCODE -ne 0) { throw "建立目录联接失败：$cache → $shared" }
    }
}

if (-not (Test-Ready)) {
    throw @"
工具链不完整，工作区根下也没有可复用的共享工具链：$shared
请先跑 tv-browser 或 bili-tv 的 tools\setup-toolchain.ps1（它们负责走镜像下载 JDK/Gradle/SDK），
跑完再回到本工程执行本脚本。
"@
}

$sdk = Join-Path $cache 'android-sdk'
$sdkEscaped = $sdk -replace '\\', '\\'
"sdk.dir=$sdkEscaped" | Set-Content -Path (Join-Path $root 'local.properties') -Encoding ascii

Write-Host '== 检查 =='
$prev = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
& cmd /c "`"$needJava`" -version 2>&1" | Select-Object -First 1
$ErrorActionPreference = $prev
Write-Host ("platform  : " + (Test-Path $needSdk))
Write-Host ("build-tool: " + (Test-Path (Join-Path $sdk 'build-tools\34.0.0\aapt2.exe')))
Write-Host ("adb       : " + (Test-Path (Join-Path $sdk 'platform-tools\adb.exe')))
Write-Host ("gradle    : " + (Test-Path $needGradle))
Write-Host '环境就绪。下一步： powershell -File tools\build.ps1'
