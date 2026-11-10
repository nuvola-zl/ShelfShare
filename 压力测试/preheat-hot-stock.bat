@echo off
rem ============================================================
rem ShareShelf hot-stock preheat script
rem Calls admin API POST /api/admin/book/preheat/{isbn} for 20 hot ISBNs
rem Requires: project running (gateway 8080), prepare-data.sql executed
rem ============================================================
setlocal enabledelayedexpansion

rem ===== config: change if your gateway is not local =====
set HOST=127.0.0.1
set PORT=8080
rem =======================================================

echo [1/3] Admin login (PTADMIN) ...
curl -s -X POST "http://%HOST%:%PORT%/api/auth/login" -H "Content-Type: application/json" -d "{\"studentNo\":\"PTADMIN\",\"password\":\"123456\"}" -o "%TEMP%\shelf_pt_login.json"

set TOKEN=
for /f "usebackq delims=" %%i in (`powershell -NoProfile -Command "(Get-Content '%TEMP%\shelf_pt_login.json' | ConvertFrom-Json).data.token"`) do set TOKEN=%%i

if "!TOKEN!"=="" (
    echo [FAIL] Login failed. Response:
    type "%TEMP%\shelf_pt_login.json"
    echo.
    echo Check: is gateway running on %HOST%:%PORT% ? did you run prepare-data.sql ?
    pause
    exit /b 1
)
echo       token ok: !TOKEN:~0,8!...

echo [2/3] Preheating 20 hot ISBNs to Redis ...
set /a OKCNT=0
for /l %%n in (1,1,20) do (
    set NUM=0%%n
    set NUM=!NUM:~-2!
    set ISBN=978711100000!NUM!
    curl -s -X POST "http://%HOST%:%PORT%/api/admin/book/preheat/!ISBN!" -H "Authorization: !TOKEN!" -o "%TEMP%\shelf_pt_preheat.json"
    findstr /C:"A00000" "%TEMP%\shelf_pt_preheat.json" >nul 2>&1
    if !errorlevel! EQU 0 (
        set /a OKCNT+=1
        echo       [OK]   !ISBN!
    ) else (
        echo       [FAIL] !ISBN!  response:
        type "%TEMP%\shelf_pt_preheat.json"
        echo.
    )
)

echo [3/3] Done. Success: !OKCNT!/20
echo.
echo Note: preheat sets Redis stock = DB available_stock (5000 each).
echo       If it is not 20/20, check shelf-admin service logs.
pause
