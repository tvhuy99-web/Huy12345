#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p app/app/src/main/assets/nvda
mkdir -p runtime-nvda/probe-results

x86_64-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -mwindows -static -static-libgcc \
  runtime-nvda/launcher.c -o app/app/src/main/assets/nvda/nvda-launcher.exe

i686-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -mwindows -municode -static -static-libgcc \
  runtime-nvda/winlator_launcher.c -lshell32 -lgdi32 -luser32 \
  -o app/app/src/main/assets/nvda/winlator-launcher.exe

x86_64-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -shared -static -static-libgcc \
  runtime-nvda/nvda_controller_shim.c runtime-nvda/nvdaControllerClient.def \
  -lws2_32 -o app/app/src/main/assets/nvda/nvdaControllerClient64.dll
i686-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -shared -static -static-libgcc \
  -Wl,--kill-at -Wl,--enable-stdcall-fixup \
  runtime-nvda/nvda_controller_shim.c runtime-nvda/nvdaControllerClient.def \
  -lws2_32 -o app/app/src/main/assets/nvda/nvdaControllerClient32.dll

x86_64-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -shared -static -static-libgcc \
  runtime-nvda/zdsr_shim.c runtime-nvda/ZDSRAPI.def \
  -lws2_32 -o app/app/src/main/assets/nvda/ZDSRAPI_x64.dll
i686-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -shared -static -static-libgcc \
  -Wl,--kill-at -Wl,--enable-stdcall-fixup \
  runtime-nvda/zdsr_shim.c runtime-nvda/ZDSRAPI.def \
  -lws2_32 -o app/app/src/main/assets/nvda/ZDSRAPI.dll

x86_64-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -shared -static -static-libgcc \
  runtime-nvda/boyctrl_shim.c runtime-nvda/BoyCtrl.def \
  -lws2_32 -o app/app/src/main/assets/nvda/BoyCtrl64.dll
i686-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -shared -static -static-libgcc \
  -Wl,--kill-at -Wl,--enable-stdcall-fixup \
  runtime-nvda/boyctrl_shim.c runtime-nvda/BoyCtrl.def \
  -lws2_32 -o app/app/src/main/assets/nvda/BoyCtrl32.dll

x86_64-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -shared -static -static-libgcc \
  runtime-nvda/tolk_shim.c runtime-nvda/Tolk.def \
  -lws2_32 -o app/app/src/main/assets/nvda/Tolk64.dll
i686-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -shared -static -static-libgcc \
  runtime-nvda/tolk_shim.c runtime-nvda/Tolk.def \
  -lws2_32 -o app/app/src/main/assets/nvda/Tolk32.dll

x86_64-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -shared -static -static-libgcc \
  runtime-nvda/sapi_bridge.c runtime-nvda/sapi_bridge.def \
  -lws2_32 -lole32 -loleaut32 -luuid -ladvapi32 \
  -o app/app/src/main/assets/nvda/winlator-sapi-x64.dll
i686-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -shared -static -static-libgcc \
  -Wl,--kill-at -Wl,--enable-stdcall-fixup \
  runtime-nvda/sapi_bridge.c runtime-nvda/sapi_bridge.def \
  -lws2_32 -lole32 -loleaut32 -luuid -ladvapi32 \
  -o app/app/src/main/assets/nvda/winlator-sapi-x86.dll

x86_64-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -shared -static -static-libgcc \
  runtime-nvda/winlator_compat_shim.c \
  -o app/app/src/main/assets/nvda/winlator-compat-x64.dll
i686-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -shared -static -static-libgcc \
  runtime-nvda/winlator_compat_shim.c \
  -o app/app/src/main/assets/nvda/winlator-compat-x86.dll

x86_64-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -shared -static -static-libgcc \
  runtime-nvda/native_uia_notification.c runtime-nvda/native_uia_notification.def \
  -lws2_32 -loleaut32 -o app/app/src/main/assets/nvda/winlator-uia-notif-x64.dll
i686-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -shared -static -static-libgcc \
  -Wl,--kill-at -Wl,--enable-stdcall-fixup \
  runtime-nvda/native_uia_notification.c runtime-nvda/native_uia_notification.def \
  -lws2_32 -loleaut32 -o app/app/src/main/assets/nvda/winlator-uia-notif-x86.dll

x86_64-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -mwindows -static -static-libgcc \
  runtime-nvda/win32_xproc_helper.c -o app/app/src/main/assets/nvda/winlator-xproc-x64.exe
i686-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -mwindows -static -static-libgcc \
  runtime-nvda/win32_xproc_helper.c -o app/app/src/main/assets/nvda/winlator-xproc-x86.exe

x86_64-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -static -static-libgcc \
  runtime-nvda/win_api_probe.c -lole32 -o runtime-nvda/probe-results/winlator-api-probe-x64.exe
i686-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -static -static-libgcc \
  runtime-nvda/win_api_probe.c -lole32 -o runtime-nvda/probe-results/winlator-api-probe-x86.exe

x86_64-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -shared -static -static-libgcc \
  runtime-nvda/winlator_native_hooks.c runtime-nvda/native_menu_hook.c \
  runtime-nvda/native_edit_hook.c runtime-nvda/native_scintilla_hook.c \
  -o app/app/src/main/assets/nvda/winlator-native-hooks-x64.dll
i686-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -shared -static -static-libgcc \
  -Wl,--kill-at \
  runtime-nvda/winlator_native_hooks.c runtime-nvda/native_menu_hook.c \
  runtime-nvda/native_edit_hook.c runtime-nvda/native_scintilla_hook.c \
  -o app/app/src/main/assets/nvda/winlator-native-hooks-x86.dll

x86_64-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -static -static-libgcc \
  runtime-nvda/native_hook_host.c -o app/app/src/main/assets/nvda/winlator-hook-host-x64.exe
i686-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -static -static-libgcc \
  runtime-nvda/native_hook_host.c -o app/app/src/main/assets/nvda/winlator-hook-host-x86.exe

x86_64-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -shared -static -static-libgcc \
  runtime-nvda/saapi_shim.c runtime-nvda/SAAPI.def \
  -lws2_32 -o app/app/src/main/assets/nvda/SAAPI64.dll
i686-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -shared -static -static-libgcc \
  -Wl,--kill-at -Wl,--enable-stdcall-fixup \
  runtime-nvda/saapi_shim.c runtime-nvda/SAAPI.def \
  -lws2_32 -o app/app/src/main/assets/nvda/SAAPI32.dll

x86_64-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -shared -static -static-libgcc \
  runtime-nvda/dolphin_shim.c runtime-nvda/dolapi.def \
  -lws2_32 -o app/app/src/main/assets/nvda/dolapi64.dll
i686-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -shared -static -static-libgcc \
  -Wl,--kill-at -Wl,--enable-stdcall-fixup \
  runtime-nvda/dolphin_shim.c runtime-nvda/dolapi.def \
  -lws2_32 -o app/app/src/main/assets/nvda/dolapi32.dll

x86_64-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -shared -static -static-libgcc \
  runtime-nvda/universal_speech_shim.c runtime-nvda/UniversalSpeech.def \
  -lws2_32 -o app/app/src/main/assets/nvda/UniversalSpeech64.dll
i686-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -shared -static -static-libgcc \
  -Wl,--kill-at -Wl,--enable-stdcall-fixup \
  runtime-nvda/universal_speech_shim.c runtime-nvda/UniversalSpeech.def \
  -lws2_32 -o app/app/src/main/assets/nvda/UniversalSpeech32.dll

x86_64-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -shared -static -static-libgcc \
  runtime-nvda/sral_shim.c runtime-nvda/SRAL.def \
  -lws2_32 -o app/app/src/main/assets/nvda/SRAL64.dll
i686-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -shared -static -static-libgcc \
  -Wl,--kill-at -Wl,--enable-stdcall-fixup \
  runtime-nvda/sral_shim.c runtime-nvda/SRAL.def \
  -lws2_32 -o app/app/src/main/assets/nvda/SRAL32.dll

x86_64-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -shared -static -static-libgcc \
  runtime-nvda/pctalker_shim.c runtime-nvda/pctkusr.def \
  -lws2_32 -o app/app/src/main/assets/nvda/pctkusr64.dll
i686-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -shared -static -static-libgcc \
  -Wl,--kill-at -Wl,--enable-stdcall-fixup \
  runtime-nvda/pctalker_shim.c runtime-nvda/pctkusr.def \
  -lws2_32 -o app/app/src/main/assets/nvda/pctkusr.dll

x86_64-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -shared -static -static-libgcc \
  runtime-nvda/jaws_bridge.c runtime-nvda/jaws_bridge.def \
  -lws2_32 -lole32 -loleaut32 -luuid -ladvapi32 \
  -o app/app/src/main/assets/nvda/winlator-jaws-x64.dll
i686-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -shared -static -static-libgcc \
  -Wl,--kill-at -Wl,--enable-stdcall-fixup \
  runtime-nvda/jaws_bridge.c runtime-nvda/jaws_bridge.def \
  -lws2_32 -lole32 -loleaut32 -luuid -ladvapi32 \
  -o app/app/src/main/assets/nvda/winlator-jaws-x86.dll

x86_64-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -shared -static -static-libgcc \
  runtime-nvda/windoweyes_bridge.c runtime-nvda/windoweyes_bridge.def \
  -lws2_32 -lole32 -loleaut32 -luuid -ladvapi32 \
  -o app/app/src/main/assets/nvda/winlator-windoweyes-x64.dll
i686-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -shared -static -static-libgcc \
  -Wl,--kill-at -Wl,--enable-stdcall-fixup \
  runtime-nvda/windoweyes_bridge.c runtime-nvda/windoweyes_bridge.def \
  -lws2_32 -lole32 -loleaut32 -luuid -ladvapi32 \
  -o app/app/src/main/assets/nvda/winlator-windoweyes-x86.dll
