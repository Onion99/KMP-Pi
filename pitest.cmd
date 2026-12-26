@echo off
setlocal
set "ROOT=%~dp0"
if "%ROOT:~-1%"=="\" set "ROOT=%ROOT:~0,-1%"
set "GRADLEW=%ROOT%\gradlew.bat"

if defined JAVA_HOME if not exist "%JAVA_HOME%\bin\java.exe" (
  set "JAVA_HOME="
  for %%D in ("%USERPROFILE%\.jdks\ms-21*" "%USERPROFILE%\.jdks\jbr-21*" "%USERPROFILE%\.jdks\corretto-17*" "%USERPROFILE%\.jdks\*") do (
    if not defined JAVA_HOME if exist "%%~fD\bin\java.exe" set "JAVA_HOME=%%~fD"
  )
)

if "%~1"=="" goto :fast_jvm
if /i "%~1"=="help" goto :help
if /i "%~1"=="-h" goto :help
if /i "%~1"=="--help" goto :help
if /i "%~1"=="tui" goto :tui
if /i "%~1"=="mcp" goto :mcp
if /i "%~1"=="cli" goto :cli
if /i "%~1"=="jvm" goto :fast_jvm
if /i "%~1"=="android" goto :android
if /i "%~1"=="js" goto :js
if /i "%~1"=="native" goto :native
if /i "%~1"=="all" goto :all
if /i "%~1"=="watch" goto :watch
if /i "%~1"=="-t" goto :watch
if /i "%~1"=="install" goto :install
if /i "%~1"=="demo" goto :demo
if /i "%~1"=="-k" goto :filter

echo Running JVM tests for module :%~1 ...
call "%GRADLEW%" -p "%ROOT%" :%~1:jvmTest %2 %3 %4 %5 %6 %7 %8 %9
exit /b %ERRORLEVEL%

:fast_jvm
call "%GRADLEW%" -p "%ROOT%" testJvm
exit /b %ERRORLEVEL%

:tui
call "%GRADLEW%" -p "%ROOT%" :pi-tui:jvmTest :pi-coding-agent:jvmTest --tests "*Tui*"
exit /b %ERRORLEVEL%

:mcp
call "%GRADLEW%" -p "%ROOT%" :pi-mcp:jvmTest :pi-coding-agent:jvmTest --tests "*Mcp*"
exit /b %ERRORLEVEL%

:cli
call "%GRADLEW%" -p "%ROOT%" :pi-cli-backend:jvmTest :pi-coding-agent:jvmTest --tests "*Cli*"
exit /b %ERRORLEVEL%

:android
call "%GRADLEW%" -p "%ROOT%" testAndroid
exit /b %ERRORLEVEL%

:js
call "%GRADLEW%" -p "%ROOT%" testJs
exit /b %ERRORLEVEL%

:native
call "%GRADLEW%" -p "%ROOT%" testNative
exit /b %ERRORLEVEL%

:all
call "%GRADLEW%" -p "%ROOT%" check
exit /b %ERRORLEVEL%

:watch
if /i "%~2"=="tui" (
  call "%GRADLEW%" -p "%ROOT%" :pi-tui:jvmTest -t
  exit /b %ERRORLEVEL%
)
if /i "%~2"=="mcp" (
  call "%GRADLEW%" -p "%ROOT%" :pi-mcp:jvmTest -t
  exit /b %ERRORLEVEL%
)
if /i "%~2"=="cli" (
  call "%GRADLEW%" -p "%ROOT%" :pi-cli-backend:jvmTest -t
  exit /b %ERRORLEVEL%
)
call "%GRADLEW%" -p "%ROOT%" testJvm -t
exit /b %ERRORLEVEL%

:install
call "%GRADLEW%" -p "%ROOT%" installPi
exit /b %ERRORLEVEL%

:demo
call "%GRADLEW%" -p "%ROOT%" installPi -q
if errorlevel 1 exit /b %ERRORLEVEL%
call "%USERPROFILE%\.pi\bin\pi.cmd" --demo --mode tui --no-mcp
exit /b %ERRORLEVEL%

:filter
if "%~2"=="" (
  echo Usage: pitest -k ^<ClassOrMethodPattern^>
  exit /b 1
)
call "%GRADLEW%" -p "%ROOT%" :pi-schema:jvmTest --tests "*%~2*" :pi-ai:jvmTest --tests "*%~2*" :pi-agent-core:jvmTest --tests "*%~2*" :pi-cli-backend:jvmTest --tests "*%~2*" :pi-mcp:jvmTest --tests "*%~2*" :pi-tui:jvmTest --tests "*%~2*" :pi-coding-agent:jvmTest --tests "*%~2*"
exit /b %ERRORLEVEL%

:help
echo pitest - Fast test and dev shortcut for KMP Pi Agent
echo.
echo Usage:
echo   pitest                  Fast JVM tests across all 6 modules
echo   pitest tui              Run TUI unit + interactive integration tests
echo   pitest mcp              Run MCP unit + coding-agent integration tests
echo   pitest cli              Run CLI backend unit + coding-agent integration tests
echo   pitest watch [tui^|mcp^|cli]  Continuous watch mode (auto-reruns on file save)
echo   pitest -k ^<pattern^>     Filter JVM tests by class/method pattern
echo   pitest ^<module^>         Run jvmTest for one module (e.g. pitest pi-ai)
echo   pitest android^|js^|native Run one target platform across all 6 modules
echo   pitest all              Full cross-platform check (JVM + Android + Native + JS)
echo   pitest install          Rebuild and update global 'pi' CLI (~/.pi/bin)
echo   pitest demo             Rebuild and launch offline interactive TUI demo
exit /b 0
