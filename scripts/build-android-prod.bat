@echo off
set JAVA_HOME=F:\Android\Android Studio\jbr
set PATH=%JAVA_HOME%\bin;C:\Program Files\Git\cmd;C:\Program Files\nodejs;%PATH%
set ANDROID_HOME=F:\Android\Sdk
cd /d I:\pr\opencode\pupu-watch\pupu-watch
call gradlew.bat :android-app:assembleDebug -PPUPU_BACKEND_URL=wss://pupu-watch.layero.app/ws --console=plain
