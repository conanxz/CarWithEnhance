@echo off
chcp 65001 >nul
setlocal
cd /d "%~dp0"

echo === 编译 CarWithEnhance release ===
call gradlew.bat assembleRelease --console=plain
if errorlevel 1 (
    echo.
    echo [失败] 编译未通过，看上面的报错。
    pause
    exit /b 1
)

echo.
echo [成功] 产物：
dir /b app\build\outputs\apk\release\app-release.apk
echo.
echo 如已配置 adb 且连接设备，可手动安装：
echo adb install -r app\build\outputs\apk\release\app-release.apk
pause
