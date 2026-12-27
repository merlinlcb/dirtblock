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
java -Xmx4G -jar paper.jar --nogui
pause
