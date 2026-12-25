@echo off
setlocal
pushd "%~dp0" || exit /b 1
call :main %*
set "rc=%errorlevel%"
popd
exit /b %rc%

:main
set "L2=evaluation\l2"
if "%~1"=="" goto help
if /i "%~1"=="help" goto help
if /i "%~1"=="export" goto export
if /i "%~1"=="features" goto export
if /i "%~1"=="search" goto export
set "PYTHONUTF8=1"
set "VENV=%L2%\.venv"
set "ML=%VENV%\Scripts\python.exe"
if /i "%~1"=="train" goto ml
if /i "%~1"=="check" goto ml
if /i "%~1"=="tensorboard" goto board
if /i "%~1"=="experiments" goto experiments
if /i "%~1"=="evaluate" goto evaluate
if /i "%~1"=="test-evaluate" goto evaluate
if /i "%~1"=="extra-prepare" goto extra_prepare
if /i "%~1"=="extra" goto extra
if /i "%~1"=="extra-status" goto extra
if /i "%~1"=="test-prepare" goto extra_prepare
if /i "%~1"=="test-label" goto test_label
if /i "%~1"=="test-status" goto test_label
set "PY=python"
if exist "%USERPROFILE%\AppData\Local\Programs\Python\Python314\python.exe" set "PY=%USERPROFILE%\AppData\Local\Programs\Python\Python314\python.exe"
"%PY%" -B -c "import sys; sys.exit(sys.version_info < (3,10))" >nul 2>&1
if errorlevel 1 (
    echo Python 3.10+ required. Check python --version.
    exit /b 1
)
if /i "%~1"=="setup" goto setup
if /i "%~1"=="test" goto test
if /i "%~1"=="prepare" goto prepare
if /i "%~1"=="status" goto status
if /i "%~1"=="start" goto label
echo Unknown command. Run l2.cmd help
exit /b 2

:setup
if not exist "%ML%" "%PY%" -m venv "%VENV%"
if errorlevel 1 exit /b 1
"%ML%" -m pip install --only-binary=:all: -r "%L2%\requirements.txt"
if errorlevel 1 exit /b 1
"%ML%" -B "%L2%\train.py" check
exit /b %errorlevel%

:ml
if not exist "%ML%" goto missing
"%ML%" -B -u "%L2%\train.py" %*
exit /b %errorlevel%

:extra_prepare
if not exist "%ML%" goto missing
set "SPLIT=validation"
if /i "%~1"=="test-prepare" set "SPLIT=test"
"%ML%" -B "%L2%\extra.py" --split %SPLIT%
exit /b %errorlevel%

:test_label
if not exist "%ML%" goto missing
if not exist "%L2%\work\extra_test\pool.jsonl" (echo Run l2.cmd test-prepare first. & exit /b 1)
if /i "%~1"=="test-status" goto test_status
where ollama.exe >nul 2>&1 || (echo Ollama not found. & exit /b 1)
"%ML%" -B -u "%L2%\label.py" label --test-extra --serve %2 %3 %4 %5 %6 %7 %8 %9
exit /b %errorlevel%

:test_status
"%ML%" -B "%L2%\label.py" status --test-extra
exit /b %errorlevel%

:extra
if not exist "%ML%" goto missing
if not exist "%L2%\work\extra\pool.jsonl" (echo Run l2.cmd extra-prepare first. & exit /b 1)
if /i "%~1"=="extra-status" goto extra_status
where ollama.exe >nul 2>&1 || (echo Ollama not found. & exit /b 1)
"%ML%" -B -u "%L2%\label.py" label --extra --serve %2 %3 %4 %5 %6 %7 %8 %9
exit /b %errorlevel%

:extra_status
"%ML%" -B "%L2%\label.py" status --extra
exit /b %errorlevel%

:evaluate
if not exist "%ML%" goto missing
set "SPLIT=validation"
if /i "%~1"=="test-evaluate" set "SPLIT=test"
"%ML%" -B "%L2%\evaluate_validation.py" --split %SPLIT%
exit /b %errorlevel%

:experiments
if not exist "%ML%" goto missing
"%ML%" -B -u "%L2%\experiments.py"
exit /b %errorlevel%

:board
if not exist "%ML%" goto missing
if not exist "%L2%\runs" mkdir "%L2%\runs"
"%ML%" -m tensorboard.main --logdir "%L2%\runs" --host 127.0.0.1 --port 6008 --reload_interval 3
exit /b %errorlevel%

:missing
echo Run l2.cmd setup first.
exit /b 1

:label
where ollama.exe >nul 2>&1 || (echo Ollama not found. & exit /b 1)
if not exist "%L2%\work\pool.jsonl" call :prepare
if errorlevel 1 exit /b 1
"%PY%" -B "%L2%\label.py" label --serve %2 %3 %4 %5 %6 %7 %8 %9
exit /b %errorlevel%

:status
if not exist "%L2%\work\pool.jsonl" (echo Run l2.cmd prepare first. & exit /b 1)
"%PY%" -B "%L2%\label.py" status
exit /b %errorlevel%

:test
"%PY%" -B "%L2%\test_label.py"
exit /b %errorlevel%

:prepare
if not exist "%L2%\work\top\*.tsv" (echo Run l2.cmd export first. & exit /b 1)
"%PY%" -B "%L2%\label.py" prepare
exit /b %errorlevel%

:export
if not defined JAVA_HOME for /d %%J in ("%USERPROFILE%\.jdks\*") do if exist "%%J\bin\java.exe" set "JAVA_HOME=%%J"
if /i "%~1"=="features" goto features
if /i "%~1"=="search" goto search
set "JAVA=java"
if defined JAVA_HOME set "JAVA=%JAVA_HOME%\bin\java.exe"
if not exist "build\classes\kotlin\main\search\indexlogic\SegmentedIndex.class" call gradlew.bat classes
if errorlevel 1 exit /b 1
if not defined GRADLE_USER_HOME set "GRADLE_USER_HOME=%USERPROFILE%\.gradle"
set "LIB="
for /r "%GRADLE_USER_HOME%\caches\modules-2\files-2.1\org.jetbrains.kotlin\kotlin-stdlib\2.4.20" %%J in (kotlin-stdlib-2.4.20.jar) do if exist "%%J" set "LIB=%%J"
if not defined LIB (echo Kotlin runtime missing. Run gradlew.bat classes. & exit /b 1)
"%JAVA%" -Xmx9g -cp "build\classes\kotlin\main;%LIB%" "%L2%\Export.java"
exit /b %errorlevel%

:search
if exist "index\.building" (echo Incomplete index. Check index before starting. & exit /b 1)
if not exist "index\seg_0\meta.bin" (echo No existing index. Build it with gradlew.bat run first. & exit /b 1)
if not exist "index\documents.bin" (echo Missing documents.bin & exit /b 1)
if not exist "index\documents.bin.idx" (echo Missing documents.bin.idx & exit /b 1)
call gradlew.bat --console=plain run
exit /b %errorlevel%

:features
if not "%~2"=="" (echo Usage: l2.cmd features & exit /b 2)
if not exist "%L2%\work\qrels.tsv" (echo Missing qrels.tsv. Run l2.cmd status. & exit /b 1)
call gradlew.bat --console=plain exportFeatures
exit /b %errorlevel%

:help
echo l2.cmd search               Open desktop search with L1 and YetiRank
echo l2.cmd test-evaluate        Evaluate frozen YetiRank on the test split
echo l2.cmd test-prepare         Prepare missing test judgments
echo l2.cmd test-label           Start or resume test judgments
echo l2.cmd test-status          Show test labeling progress
echo l2.cmd evaluate             Compare L1 and YetiRank on validation top 100
echo l2.cmd extra-prepare        Build validation top-10 supplement
echo l2.cmd extra                Label or resume the validation supplement
echo l2.cmd extra-status         Show supplemental labels
echo l2.cmd setup                Install training packages and run checks
echo l2.cmd check                Verify data and logging without training
echo l2.cmd tensorboard          Open local TensorBoard server on port 6008
echo l2.cmd train                Train PairLogit and YetiRank
echo l2.cmd train --resume       Continue the most recent run
echo l2.cmd experiments          Run or resume validation experiments
echo l2.cmd start                Run or resume local Qwen labeling
echo l2.cmd start --limit 10     Label up to 10 new pairs
echo l2.cmd start --train-only   Process training queries only
echo l2.cmd status               Show saved labels
echo l2.cmd test                 Run offline tests
echo l2.cmd export               Export top 100 from existing L1 index
echo l2.cmd prepare              Prepare the pool from exported results
echo l2.cmd features             Extract 16 features for all top-100 candidates
exit /b 0
