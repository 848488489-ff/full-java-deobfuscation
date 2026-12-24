@echo off
setlocal enabledelayedexpansion
rem Launch the merged CLI+GUI jar with full-asm provided externally (NOT bundled).
rem Updating full-asm = drop a new full-asm-*.jar here; no rebuild needed.
set "DIR=%~dp0"

set "APP="
for %%f in ("%DIR%gui\build\libs\full-java-deobfuscation-*.jar") do set "APP=%%f"
if "%APP%"=="" for %%f in ("%DIR%full-java-deobfuscation-*.jar") do set "APP=%%f"
if "%APP%"=="" (
    echo No full-java-deobfuscation jar found (looked in gui\build\libs and %DIR%)
    exit /b 1
)

set "FULLASM="
for %%f in ("%DIR%full-asm-*.jar") do set "FULLASM=%%f"
if "%FULLASM%"=="" if exist "%DIR%..\full-asm\build\libs" (
    for %%f in ("%DIR%..\full-asm\build\libs\full-asm-*.jar") do set "FULLASM=%%f"
)
if "%FULLASM%"=="" if not "%FULL_ASM_LIB%"=="" set "FULLASM=%FULL_ASM_LIB%"
if "%FULLASM%"=="" (
    echo full-asm not found. Place full-asm-*.jar next to this script,
    echo or point FULL_ASM_LIB at it.
    exit /b 1
)

java -cp "%FULLASM%;%APP%" com.fulljdeobf.EntryKt %*
