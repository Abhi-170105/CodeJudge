@echo off
setlocal
pushd "%~dp0"

if not exist "out\codejudge\client\CodeJudgeClient.class" (
    call "%~dp0build.bat"
    if errorlevel 1 (
        popd
        exit /b 1
    )
)

java -cp out codejudge.client.CodeJudgeClient %*
set "RC=%ERRORLEVEL%"

popd
exit /b %RC%
