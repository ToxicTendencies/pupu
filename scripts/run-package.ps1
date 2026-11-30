$env:JAVA_HOME = "C:\Program Files\Java\jdk-17"
$env:PATH = "I:\pr\opencode\pupu-watch\pupu-watch\build\shims;C:\Program Files\Java\jdk-17\bin;C:\Program Files\nodejs;C:\Program Files\Git\cmd;C:\Users\User\AppData\Local\Programs\Inno Setup 6;" + $env:PATH
powershell -ExecutionPolicy Bypass -File "I:\pr\opencode\pupu-watch\pupu-watch\scripts\package-windows.ps1" -BackendUrl "ws://localhost:8080/ws" -Version "0.1.0" -Development *>&1 | Tee-Object -FilePath "I:\pr\opencode\pupu-watch\pupu-watch\build\pkg-run.log"
