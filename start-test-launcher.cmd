@echo off
setlocal

set "launcher=%~dp0.tools\prism-12.0.0\prismlauncher.exe"
set "profiles=%~dp0run\.launcher"

if not exist "%launcher%" (
    echo FarAway test launcher is missing.
    echo Run: pwsh -File "%~dp0scripts\setup-test-profiles.ps1" -MinecraftVersion 26.3 -InstallLauncher
    pause
    exit /b 1
)

start "" "%launcher%" --dir "%profiles%"
exit /b %ERRORLEVEL%
