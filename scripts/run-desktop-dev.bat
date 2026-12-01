@echo off
setlocal
set ROOT=%~dp0..\
java --add-exports=java.desktop/sun.awt=ALL-UNNAMED -jar "%ROOT%dist\pupu-watch-desktop-dev.jar" %*
