@echo off
cd /d "%~dp0"
java -Djava.awt.headless=true -cp "ArmStudio.jar;lib\*" arm.Checks
pause
