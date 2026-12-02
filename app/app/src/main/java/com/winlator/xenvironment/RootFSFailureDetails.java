package com.winlator.xenvironment;

/** Diagnostics for trusted bundled assets only, not typed text or guest documents. */
final class RootFSFailureDetails {
    static String describe(String stage, Throwable error, long availableBytes) {
        StringBuilder result = new StringBuilder("stage=").append(stage)
            .append("; availableBytes=").append(availableBytes);
        Throwable current = error;
        for (int i = 0; current != null && i < 4; i++, current = current.getCause()) {
            result.append("\n").append(current.getClass().getSimpleName());
            String message = current.getMessage();
            if (message != null && !message.isEmpty()) {
                message = message.replace('\r', ' ').replace('\n', ' ');
                result.append(": ").append(message, 0, Math.min(500, message.length()));
            }
        }
        return result.toString();
    }
}
