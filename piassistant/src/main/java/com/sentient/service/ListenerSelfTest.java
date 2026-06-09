package com.sentient.service;

/**
 * Offline self-test for {@link Listener#isWakeWord(String)} — the pure, static
 * wake-word matcher (no mic / Vosk model needed). Guards the accepted-spelling
 * set against accidental regression. Run:
 * {@code java -cp ... com.sentient.service.ListenerSelfTest}
 */
public final class ListenerSelfTest {

    public static void main(String[] args) {
        try {
            // The five spellings Vosk's small-EN model commonly produces for "jarvis".
            for (String w : new String[]{"jarvis", "jervis", "jarvi", "harvis", "charvis"}) {
                require(Listener.isWakeWord(w), "accepts '" + w + "'");
                require(Listener.isWakeWord("hey " + w + " what's the time"), "accepts embedded '" + w + "'");
                require(Listener.isWakeWord(w.toUpperCase()), "case-insensitive for '" + w + "'");
            }
            // Non-wake input must not trigger.
            require(!Listener.isWakeWord(null), "null is not a wake word");
            require(!Listener.isWakeWord(""), "empty is not a wake word");
            require(!Listener.isWakeWord("what is the weather today"), "unrelated text is not a wake word");
            require(!Listener.isWakeWord("java is a programming language"), "'java' is not the wake word");
            System.out.println("[ListenerSelfTest] all checks PASSED");
        } catch (AssertionError ae) {
            System.err.println("[ListenerSelfTest] FAILED: " + ae.getMessage());
            System.exit(1);
        }
    }

    private static void require(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }
}
