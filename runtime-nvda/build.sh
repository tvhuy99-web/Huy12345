#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p app/app/src/main/assets/nvda
x86_64-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -mwindows -static -static-libgcc \
  runtime-nvda/launcher.c -o app/app/src/main/assets/nvda/nvda-launcher.exe
x86_64-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -shared -static -static-libgcc \
  runtime-nvda/nvda_controller_shim.c runtime-nvda/nvdaControllerClient.def \
  -lws2_32 -o app/app/src/main/assets/nvda/nvdaControllerClient64.dll
i686-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -shared -static -static-libgcc \
  -Wl,--kill-at -Wl,--enable-stdcall-fixup \
  runtime-nvda/nvda_controller_shim.c runtime-nvda/nvdaControllerClient.def \
  -lws2_32 -o app/app/src/main/assets/nvda/nvdaControllerClient32.dll
