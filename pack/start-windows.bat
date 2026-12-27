@echo off
rem Starts this home: the Dirtblock sync service (in its own window), then the Minecraft server.
cd /d "%~dp0"
if not exist paper.jar (
  echo paper.jar is missing from this folder. See HOW-TO-SET-UP.txt, step 2.
  pause
  exit /b
)
tasklist /fi "imagename eq dirtblock-sync.exe" | find /i "dirtblock-sync.exe" >nul
if errorlevel 1 start "Dirtblock sync - leave this window open" cmd /k dirtblock-sync.exe run dirtblock-sync.toml
:game
java -Xmx4G -jar paper.jar --nogui
rem A Dirtblock update stops the server, swaps the files, then asks for a restart.
set /a waited=0
:wait
if exist dirtblock-restart goto again
if not exist dirtblock-updating goto done
if %waited% geq 120 goto done
timeout /t 1 /nobreak >nul
set /a waited+=1
goto wait
:again
del dirtblock-restart
echo Restarting for a Dirtblock update.
goto game
:done
pause
