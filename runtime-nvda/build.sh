#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p app/app/src/main/assets/nvda

# NVDA launcher
x86_64-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -mwindows -static -static-libgcc \
  runtime-nvda/launcher.c -o app/app/src/main/assets/nvda/nvda-launcher.exe

# NVDA Controller Client shims (x64 + x86)
x86_64-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -shared -static -static-libgcc \
  runtime-nvda/nvda_controller_shim.c runtime-nvda/nvdaControllerClient.def \
  -lws2_32 -o app/app/src/main/assets/nvda/nvdaControllerClient64.dll
i686-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -shared -static -static-libgcc \
  -Wl,--kill-at -Wl,--enable-stdcall-fixup \
  runtime-nvda/nvda_controller_shim.c runtime-nvda/nvdaControllerClient.def \
  -lws2_32 -o app/app/src/main/assets/nvda/nvdaControllerClient32.dll

# ZDSRAPI (Zhengdu Screen Reader) shims (x64 + x86)
x86_64-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -shared -static -static-libgcc \
  runtime-nvda/zdsr_shim.c runtime-nvda/ZDSRAPI.def \
  -lws2_32 -o app/app/src/main/assets/nvda/ZDSRAPI_x64.dll
i686-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -shared -static -static-libgcc \
  -Wl,--kill-at -Wl,--enable-stdcall-fixup \
  runtime-nvda/zdsr_shim.c runtime-nvda/ZDSRAPI.def \
  -lws2_32 -o app/app/src/main/assets/nvda/ZDSRAPI.dll

# BoyCtrl (BoyPCReader) shims (x64 + x86)
x86_64-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -shared -static -static-libgcc \
  runtime-nvda/boyctrl_shim.c runtime-nvda/BoyCtrl.def \
  -lws2_32 -o app/app/src/main/assets/nvda/BoyCtrl64.dll
i686-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -shared -static -static-libgcc \
  -Wl,--kill-at -Wl,--enable-stdcall-fixup \
  runtime-nvda/boyctrl_shim.c runtime-nvda/BoyCtrl.def \
  -lws2_32 -o app/app/src/main/assets/nvda/BoyCtrl32.dll

# Tolk screen-reader abstraction shims (x64 + x86)
x86_64-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -shared -static -static-libgcc \
  runtime-nvda/tolk_shim.c runtime-nvda/Tolk.def \
  -lws2_32 -o app/app/src/main/assets/nvda/Tolk64.dll
i686-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -shared -static -static-libgcc \
  runtime-nvda/tolk_shim.c runtime-nvda/Tolk.def \
  -lws2_32 -o app/app/src/main/assets/nvda/Tolk32.dll

# Winlator Wine compatibility & DLL redirect shims (x64 + x86, loaded via AppInit_DLLs)
x86_64-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -shared -static -static-libgcc \
  runtime-nvda/winlator_compat_shim.c \
  -o app/app/src/main/assets/nvda/winlator-compat-x64.dll
i686-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -shared -static -static-libgcc \
  runtime-nvda/winlator_compat_shim.c \
  -o app/app/src/main/assets/nvda/winlator-compat-x86.dll

# Winlator cross-process UI inspection helpers (x64 + x86)
x86_64-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -mwindows -static -static-libgcc \
  runtime-nvda/win32_xproc_helper.c -o app/app/src/main/assets/nvda/winlator-xproc-x64.exe
i686-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -mwindows -static -static-libgcc \
  runtime-nvda/win32_xproc_helper.c -o app/app/src/main/assets/nvda/winlator-xproc-x86.exe

# Safe 32-bit msscript.ocx replacement (MSScriptControl.ScriptControl)
i686-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -shared -static-libgcc \
  -Wl,--enable-stdcall-fixup \
  runtime-nvda/msscript_shim.c runtime-nvda/msscript.def \
  -lole32 -loleaut32 -luuid -ladvapi32 -lkernel32 \
  -o app/app/src/main/assets/nvda/msscript.ocx
