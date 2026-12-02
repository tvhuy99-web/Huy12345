/* SPDX-License-Identifier: MIT
 * Separate process per DLL: verify normal PE loader and required named exports.
 * Do not unload a DLL that may have installed process-local IAT hooks.
 */
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <stdio.h>

int main(int argc, char **argv) {
    if (argc < 2) return 2;
    char path[MAX_PATH];
    DWORD n = GetFullPathNameA(argv[1], MAX_PATH, path, NULL);
    if (!n || n >= MAX_PATH) return 3;
    HMODULE dll = LoadLibraryA(path);
    if (!dll) {
        fprintf(stderr, "LoadLibrary failed: %s error=%lu\n", argv[1], (unsigned long)GetLastError());
        return 4;
    }
    for (int i = 2; i < argc; ++i) {
        if (!GetProcAddress(dll, argv[i])) {
            fprintf(stderr, "Missing export: %s!%s\n", argv[1], argv[i]);
            return 5;
        }
    }
    printf("Loaded %s; verified %d named exports\n", argv[1], argc - 2);
    return 0;
}
