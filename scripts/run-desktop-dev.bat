@echo off
setlocal
set ROOT=%~dp0..\
java -jar "%ROOT%dist\pupu-watch-desktop-dev.jar" %*
