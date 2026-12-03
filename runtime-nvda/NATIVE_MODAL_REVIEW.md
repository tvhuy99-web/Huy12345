# Native modal regression, run 47038367946

229 Python tests passed. Both architecture menu events reached NVDA. The real diagnostic switch test passed on both full attempts, including guest acknowledgement, no journal writes during OFF and a fresh epoch on ON. The required editor/Cancel test still failed with glibc free(): invalid next size (fast). Root cause not established.

The previous WH_CALLWNDPROCRET text inspection is now removed. Menu callbacks are restricted to menu messages; Edit and Scintilla are sampled from WH_GETMESSAGE after a queue removal, on focus transition or key/mouse release. This avoids synchronous queries during window focus/destruction callbacks. Native foreground checks fail closed with no foreground. This changes fallback sampling timing (natural NVDA speech remains independent). Actual menu and Edit caret events must both be received in NVDA for x86 and x64.

If the full modal test still crashes, repeat the editor/Cancel/OK test with native hooks disabled solely as a diagnostic comparison. The original failure is always re-raised; the no-hook run never satisfies the required gate. No Wine or Box64 original logging changes. Actual device testing remains outstanding.
