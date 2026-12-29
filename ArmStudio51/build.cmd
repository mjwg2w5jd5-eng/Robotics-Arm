@echo off
setlocal
cd /d "%~dp0"
if not exist build mkdir build
javac --release 17 -encoding UTF-8 -cp "lib\*" -d build src\arm\*.java || goto fail
java -Djava.awt.headless=true -cp "build;lib\*" arm.Checks || goto fail
jar --create --file ArmStudio.jar -C build arm || goto fail
echo Updated ArmStudio.jar
pause
exit /b 0
:fail
echo Build failed. Use a 64-bit JDK 17 or later, with its bin directory on PATH.
pause
exit /b 1
