package com.sentient;

import java.io.File;

/**
 * Runs every {@code *SelfTest} / {@code *Scenario} as a separate JVM and fails
 * (exit 1) if any of them does. Wired into {@code mvn package} via the
 * exec-maven-plugin so the hand-rolled self-tests are actually enforced by the
 * build — previously they were only ever run by hand. Skip with {@code -DskipTests}.
 *
 * <p>Each test is spawned in its own process so its {@code System.exit(1)} on
 * failure can't tear down this runner (or Maven); we just collect the exit code.
 */
public final class SelfTestRunner {

    private static final String[] TESTS = {
            "com.sentient.agent.AgentSelfTest",
            "com.sentient.service.MemorySelfTest",
            "com.sentient.service.ListenerSelfTest",
            "com.sentient.service.KnowledgeGraphSelfTest",
            "com.sentient.service.BriefingSelfTest",
            "com.sentient.service.PresenceSelfTest",
            "com.sentient.service.FlashcardSelfTest",
            "com.sentient.service.ChatGraphSelfTest",
            "com.sentient.service.HomeAssistantSelfTest",
            "com.sentient.service.InsightSelfTest",
            "com.sentient.service.AlarmSelfTest",
            "com.sentient.mesh.MeshSelfTest",
            "com.sentient.mesh.MeshSyncScenario",
            "com.sentient.mesh.MeshGossipScenario",
            "com.sentient.mesh.MeshExclusionScenario",
            "com.sentient.mesh.MeshDiscoveryScenario",
            "com.sentient.mesh.ProfileManagerScenario",
    };

    public static void main(String[] args) throws Exception {
        String javaBin = System.getProperty("java.home") + File.separator + "bin" + File.separator + "java";
        String classpath = System.getProperty("java.class.path");

        System.out.println("[SelfTestRunner] running " + TESTS.length + " self-tests…");
        int failures = 0;
        for (String test : TESTS) {
            ProcessBuilder pb = new ProcessBuilder(javaBin, "-cp", classpath, test);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            byte[] out = p.getInputStream().readAllBytes();
            int code = p.waitFor();
            if (code == 0) {
                System.out.println("  PASS  " + test);
            } else {
                failures++;
                System.out.println("  FAIL  " + test + " (exit " + code + ")");
                for (String line : new String(out).split("\n")) {
                    System.out.println("      | " + line);
                }
            }
        }

        if (failures > 0) {
            System.err.println("[SelfTestRunner] " + failures + " of " + TESTS.length + " self-test(s) FAILED");
            System.exit(1);
        }
        System.out.println("[SelfTestRunner] all " + TESTS.length + " self-tests passed");
    }
}
