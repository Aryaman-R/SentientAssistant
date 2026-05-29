package com.sentient.service;

/**
 * Self-test for STRETCH §1 PresenceService. Covers connect/disconnect,
 * voice-ack room override, manual override, room lookup, and the prompt
 * summary line.
 */
public final class PresenceSelfTest {
    public static void main(String[] args) {
        try {
            testConnectDisconnect();
            testVoiceOverridesBrowserConfidence();
            testWhoIsInRoom();
            testSystemPromptLine();
            testManualEntry();
            System.out.println("[PresenceSelfTest] all checks PASSED");
        } catch (AssertionError ae) {
            System.err.println("[PresenceSelfTest] FAILED: " + ae.getMessage());
            ae.printStackTrace(System.err);
            System.exit(1);
        }
    }

    private static void testConnectDisconnect() {
        PresenceService p = new PresenceService();
        p.onDeviceConnected("dev-1", "Aryaman", "office");
        require(p.snapshot().size() == 1, "1 record after connect");
        PresenceService.PresenceRecord r = p.snapshot().iterator().next();
        require("Aryaman".equals(r.person), "person captured");
        require("office".equals(r.room), "room captured");
        require(r.confidence == PresenceService.CONFIDENCE_BROWSER_HINT,
                "browser-hint confidence");
        p.onDeviceDisconnected("dev-1");
        require(p.snapshot().isEmpty(), "snapshot empty after disconnect");
    }

    private static void testVoiceOverridesBrowserConfidence() {
        PresenceService p = new PresenceService();
        p.onDeviceConnected("dev-2", "Aryaman", "office");
        p.setRoomForDevice("dev-2", "kitchen");
        PresenceService.PresenceRecord r = p.snapshot().iterator().next();
        require("kitchen".equals(r.room), "room updated to kitchen");
        require(r.confidence == PresenceService.CONFIDENCE_VOICE_ACK,
                "voice confidence dominates browser hint");
        require("voice".equals(r.source), "source = voice");
    }

    private static void testWhoIsInRoom() {
        PresenceService p = new PresenceService();
        p.onDeviceConnected("dev-A", "Aryaman", "kitchen");
        p.onDeviceConnected("dev-B", "Maya", "kitchen");
        p.onDeviceConnected("dev-C", "Sam", "office");
        require(p.whoIsInRoom("kitchen").size() == 2, "2 in kitchen");
        require(p.whoIsInRoom("Kitchen").size() == 2, "case-insensitive match");
        require(p.whoIsInRoom("nowhere").isEmpty(), "no false positives");
    }

    private static void testSystemPromptLine() {
        PresenceService p = new PresenceService();
        require(p.systemPromptLine().isEmpty(), "empty when nothing tracked");
        p.onDeviceConnected("dev-A", "Aryaman", "office");
        String line = p.systemPromptLine();
        require(line.startsWith("Currently home:"), "starts with summary preamble");
        require(line.contains("Aryaman"), "contains person");
        require(line.contains("office"), "contains room");
    }

    private static void testManualEntry() {
        PresenceService p = new PresenceService();
        p.setManual("dev-Q", "Maya", "kitchen");
        require(p.snapshot().size() == 1, "manual entry recorded");
        PresenceService.PresenceRecord r = p.snapshot().iterator().next();
        require("manual".equals(r.source), "source = manual");
    }

    private static void require(boolean c, String msg) {
        if (!c) throw new AssertionError(msg);
    }
}
