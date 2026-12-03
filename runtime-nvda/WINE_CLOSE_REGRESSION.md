# Wine close regression investigation

The two attempts in run 47005814414 both completed Cancel and accepted explicit OK, then aborted in Wine with free(): invalid next size (fast). All 226 Python unit tests, runtime compilation, DLL ABI tests, and SAPI COM activation passed. Previous changes to Edit marshalling and pre-dispatch hooks did not resolve the heap failure.

The test-only fixture now uses one real multiline Edit control in editor mode and a standard Win32 MessageBoxW with OK/Cancel, launched from its message pump rather than a nested owner-window callback. This removes the reused custom owned popup and unrelated common-control/custom-class lifetime from the editor scenario. The same X keyboard input, caret-line verification, Cancel survival, explicit OK result, window disappearance and exit-code-zero checks remain mandatory. This is a targeted change to the failing fixture, not a proven fix for the underlying Wine heap allocator.

Native hook receipt is now tested independently before the touch suite; both are required for a passing probe. Foreground focus is established through X in the headless runner; the journal must contain an actual received menu event for each fixture PID and both native fixtures must exit normally. No failing process is accepted as passing. Real device tests remain deferred.
