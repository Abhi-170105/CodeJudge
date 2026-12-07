@echo off
setlocal
pushd "%~dp0"

if not exist out mkdir out

set "SRC_LIST=%TEMP%\codejudge_sources_%RANDOM%.txt"
if exist "%SRC_LIST%" del "%SRC_LIST%" >nul 2>&1

for /r src %%f in (*.java) do (
    set "FILE_PATH=%%f"
    call set "FILE_PATH=%%FILE_PATH:\=/%%"
    call echo "%%FILE_PATH%%">> "%SRC_LIST%"
)

echo Compiling CodeJudge sources...
javac -encoding UTF-8 -d out "@%SRC_LIST%"
set "RC=%ERRORLEVEL%"
del "%SRC_LIST%" >nul 2>&1

if %RC% neq 0 (
    echo [ERROR] Compilation failed with exit code %RC%.
    popd
    exit /b %RC%
)

echo Build succeeded. Output directory: out\
popd
exit /b 0
