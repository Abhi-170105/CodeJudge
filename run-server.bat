@echo off
setlocal
pushd "%~dp0"

if not exist "out\codejudge\server\CodeJudgeServer.class" (
    call "%~dp0build.bat"
    if errorlevel 1 (
        popd
        exit /b 1
    )
)

java -cp out codejudge.server.CodeJudgeServer %*
set "RC=%ERRORLEVEL%"

popd
exit /b %RC%
