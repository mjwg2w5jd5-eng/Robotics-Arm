@echo off
setlocal
cd /d "%~dp0"
title ArmStudio 5.1
if not exist "assembly.mesh" goto missing
if not exist "ArmStudio.jar" goto missing
if not exist "lib\jna.jar" goto missing
if not exist "lib\serial.jar" goto missing
java --enable-native-access=ALL-UNNAMED -cp "ArmStudio.jar;lib\*" arm.Studio
if not errorlevel 1 exit /b 0
echo.
echo Launch failed. Install 64-bit Java 21, enable Add to PATH, and reopen this file.
echo Java 17 or later is required. See README.txt for setup.
pause
exit /b 1
:missing
echo Extract the complete ArmStudio5 folder before starting.
pause
exit /b 1
