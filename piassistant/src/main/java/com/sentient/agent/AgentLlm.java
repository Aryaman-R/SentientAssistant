package com.sentient.agent;

/**
 * The single LLM capability the agent runtime needs: a stateless, single-shot
 * completion. No conversation history, no command-tag system prompt — the
 * runtime supplies its own planner / executor / summary prompts.
 *
 * <p>WebServer wires this to whichever chat engine is reachable (OpenClaw →
 * Groq → local), reusing the existing service clients. The self-test injects a
 * deterministic stub so the whole runtime is verifiable offline.
 *
 * <p>Contract: return the model's text on success; <b>throw</b> on a transport
 * or provider failure (engine down, blocked by the egress firewall, HTTP
 * error). The runtime treats a thrown exception as a hard abort with a clear
 * reason — it must never silently treat an error string as a step result.
 */
@FunctionalInterface
public interface AgentLlm {
    String complete(String systemPrompt, String userPrompt) throws Exception;
}
