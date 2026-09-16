# Android Stage-1 shell

- compile/target SDK: 37 (Android 17);
- min SDK: 26;
- использует те же `core` и `client-common`, что Windows;
- direct LAN access запрашивается только при LAN-действии;
- multicast использует `WifiManager.MulticastLock`;
- backend endpoint задаётся Gradle property `PUPU_BACKEND_URL`; debug emulator default — `ws://10.0.2.2:8080/ws`;
- main/release manifest запрещает cleartext traffic, debug manifest разрешает его только для локальной разработки;
- Android backup отключён для текущей guest-only версии, чтобы installation identity не восстанавливалась после переустановки.

В исходниках Stage-1 shell есть создание/вход, LAN list, privacy/admission, профиль, шаблон новых комнат, настройки комнаты и пароля, права, invite, ban/unban и transfer ownership.

Текущая среда контрольного снимка не содержит Android SDK/Gradle executable, поэтому Android source присутствует, но **не считается build/device-verified**, пока APK не собран и сценарии не пройдены на emulator/physical devices.
