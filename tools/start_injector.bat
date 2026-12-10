@echo off
rem 双击运行：用 adb 在手机上拉起「虚拟麦克风注入器」守护进程（不需要 Shizuku / root）
set VSC_NO_PAUSE=1
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0start_injector.ps1" %*
pause
