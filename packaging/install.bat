@echo off
setlocal
set "INSTALL_DIR=%~dp0"
if "%INSTALL_DIR:~-1%"=="\" set "INSTALL_DIR=%INSTALL_DIR:~0,-1%"

echo Adding "%INSTALL_DIR%" to your user PATH...
powershell -NoProfile -Command "$dir = '%INSTALL_DIR%'; $p = [Environment]::GetEnvironmentVariable('Path', 'User'); if (-not $p) { $p = '' }; if ($p.Split(';') -notcontains $dir) { [Environment]::SetEnvironmentVariable('Path', ($p.TrimEnd(';') + ';' + $dir).TrimStart(';'), 'User'); Write-Host 'Added to user PATH.' } else { Write-Host 'Already in user PATH.' }"

echo.
echo Done! Open a NEW terminal (PowerShell, CMD, or VS Code terminal) and run:
echo   codepilot config   ^(enter your OpenAI API key once^)
echo   codepilot login    ^(connect your GitHub account^)
echo   cd path\to\your-project
echo   codepilot
echo.
pause
