#requires -Version 5.1
<#
  一次性准备 Android 构建环境（不需要 Android Studio）。

  这套工程和同一个工作区里的 tv-browser / bili-tv 共用同一份工具链：
  如果 tools-cache 已经存在（一般是指向 bili-tv\tools-cache 的目录联接）就直接用，
  否则尝试从 bili-tv 建联接；两个都没有时才走镜像下载。

  跑完得到：
    tools-cache\jdk17\                       JDK 17
    tools-cache\gradle-8.7\                  Gradle
    tools-cache\android-sdk\                 Android SDK（platforms/android-34、build-tools/34.0.0）
    local.properties                         把 SDK 路径告诉 Gradle
#>
$ErrorActionPreference = 'Stop'

$root  = Split-Path -Parent $PSScriptRoot
$cache = Join-Path $root 'tools-cache'

$needJava   = Join-Path $cache 'jdk17\bin\java.exe'
$needGradle = Join-Path $cache 'gradle-8.7\bin\gradle.bat'
$needSdk    = Join-Path $cache 'android-sdk\platforms\android-34\android.jar'

function Test-Ready {
    (Test-Path $needJava) -and (Test-Path $needGradle) -and (Test-Path $needSdk)
}

if (-not (Test-Ready)) {
    # 同工作区的 bili-tv 里已经躺着一套完整的工具链就直接共用（目录联接，不需要管理员权限）
    $shared = Join-Path (Split-Path -Parent $root) 'bili-tv\tools-cache'
    if (Test-Path (Join-Path $shared 'jdk17\bin\java.exe')) {
        Write-Host "复用 $shared"
        if (Test-Path $cache) { Remove-Item -Recurse -Force $cache }
        & cmd /c "mklink /J `"$cache`" `"$shared`"" | Out-Null
        if ($LASTEXITCODE -ne 0) { throw "建立目录联接失败：$cache → $shared" }
    }
}

if (-not (Test-Ready)) {
    throw @"
工具链不完整，且没找到可复用的 bili-tv\tools-cache。
请先跑 tv-browser 的 tools\setup-toolchain.ps1（它负责走镜像下载 JDK/Gradle/SDK），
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
