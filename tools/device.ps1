#requires -Version 5.1
<#
  在 Genymotion 模拟器上验输入法界面时用的遥控器。

  为什么不直接用 dsh 的 android_* 工具集：那套工具靠 ADB 环境变量或 PATH 找 adb，
  而 dsh 主进程的环境变量是它启动那一刻的快照，改完要重启 dsh 才生效。这里把 adb
  的全路径写死，随手就能用。

  用法（坐标都是设备像素，和设备截图上的像素一致）：
    .\device.ps1 status                    看设备、默认输入法、软键盘开关
    .\device.ps1 setup                     准备就绪（启用本输入法 + 允许软键盘弹出）
    .\device.ps1 shot [路径]               截图，默认丢到临时目录
    .\device.ps1 tap x y                   点一下（走 adb input，只对应用窗口有效）
    .\device.ps1 long x y [毫秒]           长按，默认 800ms
    .\device.ps1 swipe x1 y1 x2 y2 [毫秒]  滑动，默认 300ms
    .\device.ps1 ktap x y                  点一下**键盘**（走 sendevent，见下）
    .\device.ps1 klong x y [毫秒]          长按键盘
    .\device.ps1 kswipe x1 y1 x2 y2        在键盘上滑动（用于按键上滑/下滑）
    .\device.ps1 key back                  按键：back/home/enter/delete/...
    .\device.ps1 text nihao                输入 ASCII（中文得走输入法自己）
    .\device.ps1 ui [过滤词]               列出可点控件与所有输入框的内容
    .\device.ps1 rot 0|1                   转屏：0 竖屏、1 横屏（关掉自动旋转）
    .\device.ps1 ime on|off                切到本输入法 / 切回系统键盘

  为什么键盘必须用 ktap 而不是 tap：
    adb 的 `input tap` 注入的事件**不会分发给输入法窗口**（Android 的有意限制，
    防止应用伪造输入法按键）。实测：input tap 点搜索页的返回箭头能把焦点退回
    Settings，但点键盘上任何一个键都毫无反应 —— 而 `input keyevent` 反而能被
    输入法收到。所以要测键盘/候选栏，只能绕到内核输入设备层直接写事件：
    Genymotion 的触摸设备是 /dev/input/event5（name "Genymotion Virtual Input"），
    坐标范围正好 0-569 / 0-1229 与屏幕一致，adb shell 用户在 input 组、有写权限。
    ktap/klong/kswipe 就是照 type B 多点触控协议拼的 sendevent 序列
    （ABS_MT_SLOT → TRACKING_ID → POSITION_X/Y → BTN_TOUCH → SYN_REPORT，
    抬手时 TRACKING_ID 置 -1）。
#>
param(
    [Parameter(Position = 0)][string]$Action = 'status',
    [Parameter(Position = 1)][string]$A1,
    [Parameter(Position = 2)][string]$A2,
    [Parameter(Position = 3)][string]$A3,
    [Parameter(Position = 4)][string]$A4,
    [Parameter(Position = 5)][string]$A5
)

$ErrorActionPreference = 'Stop'

$Serial = if ($env:IME_SERIAL) { $env:IME_SERIAL } else { '192.168.56.102:5555' }
$Adb = 'C:\apps\dsh_workspace\tools-cache\android-sdk\platform-tools\adb.exe'
$Ime = 'com.dsh.pinyinime/.PinyinInputMethod'
$SystemIme = 'com.android.inputmethod.latin/.LatinIME'
# 触摸设备节点：Genymotion 上是 event5（"Genymotion Virtual Input"）。
# 确认方法：getevent -pl 看哪个设备带 ABS_MT_POSITION_X/Y，且范围等于屏幕分辨率。
$TouchDev = if ($env:IME_TOUCHDEV) { $env:IME_TOUCHDEV } else { '/dev/input/event5' }

if (-not (Test-Path $Adb)) { throw "找不到 adb：$Adb" }

# 故意不写 param 块：这样 $args 能原样接住 -l 这类以短横线开头的参数
function Invoke-Adb {
    & $Adb -s $Serial @args
}

function Get-ShotPath([string]$name) {
    if ($name) { return $name }
    return Join-Path $env:TEMP ("ime-shot-{0:HHmmss}.png" -f (Get-Date))
}

switch ($Action) {

    'status' {
        Write-Output "== 设备 =="
        Invoke-Adb devices -l | Select-String $Serial
        Write-Output "== 系统信息 =="
        Invoke-Adb shell 'getprop ro.build.version.release; getprop ro.build.version.sdk; wm size; wm density' |
            ForEach-Object { "  $_" }
        Write-Output "== 默认输入法 =="
        "  " + (Invoke-Adb shell settings get secure default_input_method)
        Write-Output "== 有硬件键盘时是否弹软键盘（必须是 1）=="
        "  " + (Invoke-Adb shell settings get secure show_ime_with_hard_keyboard)
        Write-Output "== 键盘是否正在显示 =="
        Invoke-Adb shell "dumpsys input_method | grep -E 'mInputShown|mCurMethodId'" | ForEach-Object { "  $_" }
    }

    'setup' {
        Write-Output "== 等待设备 =="
        Invoke-Adb wait-for-device
        Write-Output "== 启用并选中本输入法 =="
        Invoke-Adb shell ime enable $Ime
        Invoke-Adb shell ime set $Ime
        Write-Output "== 允许有硬件键盘时也弹软键盘（不设这个模拟器永远不弹）=="
        Invoke-Adb shell settings put secure show_ime_with_hard_keyboard 1
        "  show_ime_with_hard_keyboard = " + (Invoke-Adb shell settings get secure show_ime_with_hard_keyboard)
        "  默认输入法 = " + (Invoke-Adb shell settings get secure default_input_method)
    }

    'shot' {
        $path = Get-ShotPath $A1
        Invoke-Adb shell screencap -p /sdcard/_dev_shot.png | Out-Null
        Invoke-Adb pull /sdcard/_dev_shot.png $path | Out-Null
        "截图: $path  ({0:N0} 字节)" -f (Get-Item $path).Length
    }

    'tap' {
        if (-not $A1 -or -not $A2) { throw '用法：device.ps1 tap x y' }
        Invoke-Adb shell input tap $A1 $A2
        "点了 ($A1, $A2)"
    }

    'long' {
        if (-not $A1 -or -not $A2) { throw '用法：device.ps1 long x y [毫秒]' }
        $ms = if ($A3) { $A3 } else { 800 }
        # 同一点按住不动就是长按；input 没有单独的长按命令
        Invoke-Adb shell input swipe $A1 $A2 $A1 $A2 $ms
        "长按 ($A1, $A2) ${ms}ms"
    }

    'swipe' {
        if (-not ($A1 -and $A2 -and $A3 -and $A4)) { throw '用法：device.ps1 swipe x1 y1 x2 y2 [毫秒]' }
        $ms = if ($A5) { $A5 } else { 300 }
        Invoke-Adb shell input swipe $A1 $A2 $A3 $A4 $ms
        "滑动 ($A1,$A2) -> ($A3,$A4) ${ms}ms"
    }

    # ---- 下面三条走 sendevent，能点动输入法窗口（见头部注释）----

    'ktap' {
        if (-not $A1 -or -not $A2) { throw '用法：device.ps1 ktap x y' }
        $seq = "sendevent $TouchDev 3 47 0; sendevent $TouchDev 3 57 1; " +
               "sendevent $TouchDev 3 53 $A1; sendevent $TouchDev 3 54 $A2; " +
               "sendevent $TouchDev 1 330 1; sendevent $TouchDev 0 0 0; sleep 0.10; " +
               "sendevent $TouchDev 3 57 -1; sendevent $TouchDev 1 330 0; sendevent $TouchDev 0 0 0"
        Invoke-Adb shell $seq | Out-Null
        "ktap ($A1, $A2)"
    }

    'klong' {
        if (-not $A1 -or -not $A2) { throw '用法：device.ps1 klong x y [毫秒]' }
        $sec = if ($A3) { [double]$A3 / 1000.0 } else { 0.8 }
        $seq = "sendevent $TouchDev 3 47 0; sendevent $TouchDev 3 57 1; " +
               "sendevent $TouchDev 3 53 $A1; sendevent $TouchDev 3 54 $A2; " +
               "sendevent $TouchDev 1 330 1; sendevent $TouchDev 0 0 0; sleep $sec; " +
               "sendevent $TouchDev 3 57 -1; sendevent $TouchDev 1 330 0; sendevent $TouchDev 0 0 0"
        Invoke-Adb shell $seq | Out-Null
        "klong ($A1, $A2) ${sec}s"
    }

    'kswipe' {
        if (-not ($A1 -and $A2 -and $A3 -and $A4)) { throw '用法：device.ps1 kswipe x1 y1 x2 y2' }
        $x1 = [int]$A1; $y1 = [int]$A2; $x2 = [int]$A3; $y2 = [int]$A4
        $steps = 6
        $seq = "sendevent $TouchDev 3 47 0; sendevent $TouchDev 3 57 1; " +
               "sendevent $TouchDev 3 53 $x1; sendevent $TouchDev 3 54 $y1; " +
               "sendevent $TouchDev 1 330 1; sendevent $TouchDev 0 0 0; sleep 0.05"
        for ($i = 1; $i -le $steps; $i++) {
            $x = [int]($x1 + ($x2 - $x1) * $i / $steps)
            $y = [int]($y1 + ($y2 - $y1) * $i / $steps)
            $seq += "; sendevent $TouchDev 3 53 $x; sendevent $TouchDev 3 54 $y; sendevent $TouchDev 0 0 0; sleep 0.03"
        }
        $seq += "; sendevent $TouchDev 3 57 -1; sendevent $TouchDev 1 330 0; sendevent $TouchDev 0 0 0"
        Invoke-Adb shell $seq | Out-Null
        "kswipe ($x1,$y1) -> ($x2,$y2)"
    }

    'ktwo' {
        # 两根手指：先按 (x1,y1)，隔一会儿再按 (x2,y2)，然后先抬第二指再抬第一指。
        # 用来验"多指分开按、先按下的先触发"—— 我们的键盘是按下即出字，
        # 所以出字顺序就等于按下的先后顺序。
        #
        # 【实测：在 Genymotion 上这个命令验不出多点触控】event5 的设备能力里只有
        # ABS_MT_POSITION_X/Y 与 ABS_MT_PRESSURE，**没有 ABS_MT_SLOT 也没有
        # ABS_MT_TRACKING_ID**（getevent -pl 可查），也就是个单点设备。发过去的
        # 第二个坐标不会成为第二个触点，而是被当成"按下后移动"：先按 1 再按 2，
        # 结果只出 1（不是 2），正好符合这个解释。判断"系统认了几个触点"的独立办法：
        # 打开 settings put system pointer_location 1，然后一边按住一边截图，
        # 双指注入时屏幕上只有一个十字线。
        if (-not ($A1 -and $A2 -and $A3 -and $A4)) { throw '用法：device.ps1 ktwo x1 y1 x2 y2 [第二指延迟毫秒]' }
        $x1 = [int]$A1; $y1 = [int]$A2; $x2 = [int]$A3; $y2 = [int]$A4
        $sec = if ($A5) { [double]$A5 / 1000.0 } else { 0.12 }
        $seq = "sendevent $TouchDev 3 47 0; sendevent $TouchDev 3 57 1; " +
               "sendevent $TouchDev 3 53 $x1; sendevent $TouchDev 3 54 $y1; " +
               "sendevent $TouchDev 1 330 1; sendevent $TouchDev 0 0 0; sleep $sec; " +
               "sendevent $TouchDev 3 47 1; sendevent $TouchDev 3 57 2; " +
               "sendevent $TouchDev 3 53 $x2; sendevent $TouchDev 3 54 $y2; " +
               "sendevent $TouchDev 0 0 0; sleep 0.15; " +
               "sendevent $TouchDev 3 47 1; sendevent $TouchDev 3 57 -1; sendevent $TouchDev 0 0 0; sleep 0.05; " +
               "sendevent $TouchDev 3 47 0; sendevent $TouchDev 3 57 -1; sendevent $TouchDev 1 330 0; sendevent $TouchDev 0 0 0"
        Invoke-Adb shell $seq | Out-Null
        "ktwo 先($x1,$y1) 后($x2,$y2)，间隔 ${sec}s"
    }

    'key' {
        if (-not $A1) { throw '用法：device.ps1 key back|home|enter|delete|...' }
        Invoke-Adb shell input keyevent $A1
        "按键 $A1"
    }

    # ---- 验输入法时反复要用的三件套：回到输入靶子 / 读输入框 / 数候选栏 ----

    # 每次都强制重来，不判断当前状态 —— 半途漂到别的界面上是这套验证里
    # 最容易骗到自己的坑。默认坐标是竖屏的；横屏用 search 285 312 覆盖不了，
    # 得传两个参数（横屏 570x1230 旋转后搜索栏在 (285,312) 附近，实测再调）。
    'search' {
        $x = if ($A1) { $A1 } else { 285 }
        $y = if ($A2) { $A2 } else { 312 }
        Invoke-Adb shell am start -n com.android.settings/.Settings | Out-Null
        Start-Sleep -Seconds 2
        Invoke-Adb shell input tap $x $y | Out-Null
        Start-Sleep -Seconds 3
        "焦点: " + ((Invoke-Adb shell 'dumpsys window | grep mCurrentFocus') -join '')
        "键盘: " + ((Invoke-Adb shell "dumpsys input_method | grep -o 'mInputShown=[a-z]*'") -join '')
    }

    # 读当前界面上所有输入框的文字 —— 输入法往输入框里放了什么，这是最可靠的判据
    'boxtxt' {
        $tmp = Join-Path $env:TEMP 'ime-box.xml'
        Invoke-Adb shell uiautomator dump /sdcard/_dev_ui.xml | Out-Null
        Invoke-Adb pull /sdcard/_dev_ui.xml $tmp | Out-Null
        [xml]$x = Get-Content $tmp -Encoding UTF8
        $found = $false
        $x.SelectNodes('//node') | Where-Object {
            $_.GetAttribute('class') -match 'EditText' -or $_.GetAttribute('resource-id') -match 'src_text'
        } | ForEach-Object {
            $found = $true
            "  输入框 id='{0}'  text='{1}'" -f $_.GetAttribute('resource-id'), $_.GetAttribute('text')
        }
        if (-not $found) { '  （界面上没有输入框节点）' }
    }

    # 候选栏那一条里有多少深色像素（有候选时明显变大），用来判断"这一下点出候选没有"
    'ink' {
        Invoke-Adb shell screencap -p /sdcard/_dev_ink.png | Out-Null
        $p = Join-Path $env:TEMP 'ime-ink.png'
        Invoke-Adb pull /sdcard/_dev_ink.png $p | Out-Null
        Add-Type -AssemblyName System.Drawing
        $b = [System.Drawing.Bitmap]::new($p)
        $n = 0
        for ($y = 736; $y -lt 768; $y++) {
            for ($x = 0; $x -lt $b.Width; $x++) {
                $c = $b.GetPixel($x, $y)
                if ((0.299 * $c.R + 0.587 * $c.G + 0.114 * $c.B) -lt 150) { $n++ }
            }
        }
        $b.Dispose()
        "候选栏墨量 = $n"
    }

    'text' {
        if (-not $A1) { throw '用法：device.ps1 text <ASCII>' }
        # input text 用 %s 表示空格
        Invoke-Adb shell input text ($A1 -replace ' ', '%s')
        "输入 $A1"
    }

    'ui' {
        $tmp = Join-Path $env:TEMP 'ime-ui.xml'
        Invoke-Adb shell uiautomator dump /sdcard/_dev_ui.xml | Out-Null
        Invoke-Adb pull /sdcard/_dev_ui.xml $tmp | Out-Null
        [xml]$x = Get-Content $tmp -Encoding UTF8
        $filter = $A1
        Write-Output "== 输入框内容 =="
        $x.SelectNodes('//node') | Where-Object { $_.GetAttribute('class') -match 'EditText' } | ForEach-Object {
            "  [输入框] text='{0}'  bounds={1}" -f $_.GetAttribute('text'), $_.GetAttribute('bounds')
        }
        Write-Output "== 可点控件 =="
        $x.SelectNodes('//node') | Where-Object { $_.GetAttribute('clickable') -eq 'true' } | ForEach-Object {
            $line = "  text='{0}' id='{1}' desc='{2}' bounds={3}" -f `
                $_.GetAttribute('text'), $_.GetAttribute('resource-id'), `
                $_.GetAttribute('content-desc'), $_.GetAttribute('bounds')
            if (-not $filter -or $line -match [regex]::Escape($filter)) { $line }
        }
    }

    'rot' {
        if (-not $A1) { throw '用法：device.ps1 rot 0|1' }
        Invoke-Adb shell settings put system accelerometer_rotation 0
        Invoke-Adb shell settings put system user_rotation $A1
        Start-Sleep -Milliseconds 1500
        "旋转到 $A1（0 竖屏 / 1 横屏）"
        Invoke-Adb shell wm size | ForEach-Object { "  $_" }
    }

    'ime' {
        if ($A1 -eq 'on') { Invoke-Adb shell ime set $Ime; '已切到本输入法' }
        elseif ($A1 -eq 'off') { Invoke-Adb shell ime set $SystemIme; '已切回系统键盘' }
        else { throw '用法：device.ps1 ime on|off' }
    }

    default { throw "不认识的动作：$Action（看脚本头部注释里的用法）" }
}
