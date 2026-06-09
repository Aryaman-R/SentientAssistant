package com.sentient.service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

// You will need to add the Gson dependency to your Maven pom.xml for these to work
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sentient.util.ProfileManager;
import com.sentient.util.EnvLoader;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;

public class GroqService {

    // 1. The Groq Endpoint and Key
    private static final String GROQ_API_URL = "https://api.groq.com/openai/v1/chat/completions";
    private static final String GROQ_API_KEY = EnvLoader.get("GROQ_API_KEY", "");

    // 2. The Updated Model Roster
    private static final String ROUTER_MODEL = "llama-3.1-8b-instant";
    private static final String CHAT_MODEL = "llama-3.3-70b-versatile";
    private static final String THINK_MODEL = "qwen/qwen3-32b"; // The new reasoning alternative

    private final HttpClient client;
    private final Gson gson;

    // Conversation history for the CHAT model (user + assistant turns)
    private final List<JsonObject> conversationHistory = new ArrayList<>();
    private static final int MAX_HISTORY_TURNS = 10; // keep last 10 pairs (20 messages)
    private static final int MAX_RETRIES = 2; // retry transient errors once

    public GroqService() {
        // 30s timeout — AI generation can take several seconds
        this.client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(30))
                .build();
        this.gson = new Gson();
    }

    /** Clear conversation history (e.g. on session end). */
    public void clearHistory() {
        conversationHistory.clear();
    }

    /**
     * True when a Groq API key is configured. Used by the engine router to
     * decide whether "auto" can plausibly route here.
     */
    public boolean hasApiKey() {
        return GROQ_API_KEY != null && !GROQ_API_KEY.isBlank();
    }

    public CompletableFuture<String> processCommand(String userPrompt) {
        return processCommand(userPrompt, "AUTO", null, null, null);
    }

    public CompletableFuture<String> processCommand(String userPrompt, String modelOverride, String imageBase64, String fileName, String fileType) {
        return processCommand(userPrompt, modelOverride, imageBase64, fileName, fileType, null);
    }

    /**
     * Variant accepting a memory block (typically from
     * {@code MemoryService.buildPromptBlock}). It's appended to whichever system
     * prompt this turn ends up using — CHAT, THINK, or VISION. Null/blank means
     * the prompt is unchanged.
     */
    public CompletableFuture<String> processCommand(String userPrompt, String modelOverride, String imageBase64, String fileName, String fileType, String memoryBlock) {
        return CompletableFuture.supplyAsync(() -> {

            String finalPrompt = userPrompt;
            String finalImageBase64 = imageBase64;
            
            if (fileType != null && fileType.contains("pdf") && finalImageBase64 != null) {
                try {
                    String cleanBase64 = finalImageBase64.contains(",") ? finalImageBase64.split(",")[1] : finalImageBase64;
                    byte[] pdfBytes = java.util.Base64.getDecoder().decode(cleanBase64);
                    try (PDDocument document = org.apache.pdfbox.Loader.loadPDF(pdfBytes)) {
                        PDFTextStripper stripper = new PDFTextStripper();
                        String pdfText = stripper.getText(document);
                        finalPrompt += "\n\n[Attached PDF Document: " + fileName + "]\n" + pdfText;
                    }
                    finalImageBase64 = null; // Parsed strictly as text, no Vision model needed
                } catch (Exception e) {
                    System.err.println("Failed to parse PDF: " + e.getMessage());
                }
            } else if (fileType != null && fileType.contains("text") && finalImageBase64 != null) {
                try {
                    String cleanBase64 = finalImageBase64.contains(",") ? finalImageBase64.split(",")[1] : finalImageBase64;
                    byte[] textBytes = java.util.Base64.getDecoder().decode(cleanBase64);
                    String textContent = new String(textBytes, java.nio.charset.StandardCharsets.UTF_8);
                    finalPrompt += "\n\n[Attached Text Document: " + fileName + "]\n" + textContent;
                    finalImageBase64 = null; // Parsed strictly as text, no Vision model needed
                } catch (Exception e) {
                    System.err.println("Failed to parse text: " + e.getMessage());
                }
            }
            
            System.out.println("User asked: " + finalPrompt);
            String routeDecision;
            
            if (finalImageBase64 != null) {
                routeDecision = "VISION";
            } else if ("THINK".equalsIgnoreCase(modelOverride)) {
                routeDecision = "THINK";
            } else if ("CHAT".equalsIgnoreCase(modelOverride)) {
                routeDecision = "CHAT";
            } else {
                routeDecision = getRoute(finalPrompt);
            }

            if (routeDecision.equals("VISION")) {
                System.out.println("--> Router selected: VISION MODEL (meta-llama/llama-4-scout-17b-16e-instruct)");
                String systemPrompt = "You are a helpful AI assistant analyzing an image provided by the user. State clearly what you see and answer their question concisely.";
                systemPrompt = appendMemory(systemPrompt, memoryBlock);
                return callGroqApi("meta-llama/llama-4-scout-17b-16e-instruct", finalPrompt, finalImageBase64, null, systemPrompt);
            } else if (routeDecision.contains("THINK")) {
                System.out.println("--> Router selected: THE THINKER (Qwen 3 32B)");
                // THINK model is stateless — no history needed
                String systemPrompt = "You are a knowledgeable, thoughtful assistant for " +
                        ProfileManager.getInstance().getUserProfile().username + ". " +
                        "You handle complex questions — code, math, deep research, and multi-step explanations. " +
                        "Break down your reasoning step by step. When writing code, include clear comments. " +
                        "When explaining concepts, use analogies and examples to make them click. " +
                        "Be thorough but organized — use structure (numbered steps, bullet points) when it helps. " +
                        "Speak naturally since your response will be read aloud by TTS.";

                systemPrompt = appendMemory(systemPrompt, memoryBlock);
                return callGroqApi(THINK_MODEL, finalPrompt, null, null, systemPrompt);
            } else {
                System.out.println("--> Router selected: THE CONVERSATIONALIST (Llama 3.3 70B)");
                String systemPrompt = Prompts.chatSystemPrompt();

                systemPrompt = appendMemory(systemPrompt, memoryBlock);
                String response = callGroqApi(CHAT_MODEL, finalPrompt, null, conversationHistory, systemPrompt);

                // Only store history when the response is a genuine AI reply (not a service
                // error)
                boolean isApiError = response.startsWith("Sorry, the AI service returned an error") ||
                        response.startsWith("Error: Could not reach the AI service") ||
                        response.startsWith("Error: Request interrupted");
                if (!isApiError) {
                    JsonObject userMsg = new JsonObject();
                    userMsg.addProperty("role", "user");
                    userMsg.addProperty("content", finalPrompt);
                    conversationHistory.add(userMsg);

                    JsonObject assistantMsg = new JsonObject();
                    assistantMsg.addProperty("role", "assistant");
                    assistantMsg.addProperty("content", response);
                    conversationHistory.add(assistantMsg);

                    // Trim history if it gets too long (keep last N pairs)
                    while (conversationHistory.size() > MAX_HISTORY_TURNS * 2) {
                        conversationHistory.remove(0);
                        conversationHistory.remove(0);
                    }
                }

                return response;
            }
        });
    }

    private static String appendMemory(String systemPrompt, String memoryBlock) {
        if (memoryBlock == null || memoryBlock.isBlank()) return systemPrompt;
        return systemPrompt + "\n\n" + memoryBlock;
    }

    private String getRoute(String userPrompt) {
        String systemPrompt = "You are the routing brain of a voice assistant. " +
                "Your ONLY job is to analyze the user's prompt and output a single word: 'CHAT' or 'THINK'. " +
                "Output NO other text, punctuation, or explanation.\n\n" +
                "Rules:\n" +
                "Output 'CHAT' if the user is asking for home automation (lights, timers, music), " +
                "making small talk, asking for quick facts, or giving basic commands.\n" +
                "Output 'THINK' if the user is asking you to write code, solve math problems, " +
                "brainstorm complex logic, or explain deep, multi-step concepts.\n\n" +
                "Examples:\n" +
                "User: 'Turn off the lights and set a timer for 10 minutes.' -> CHAT\n" +
                "User: 'How are you doing today?' -> CHAT\n" +
                "User: 'Write a Java method to parse JSON.' -> THINK\n" +
                "User: 'Explain quantum entanglement.' -> THINK";
        String response = callGroqApi(ROUTER_MODEL, userPrompt, null, null, systemPrompt);
        return response.toUpperCase();
    }

    /**
     * Specialized Groq call for AI DJ — generates search queries from a mood
     * prompt.
     * Used by SpotifyService for the AI DJ feature.
     */
    public String callGroqForDJ(String prompt) {
        String systemPrompt = "You are a music recommendation AI. " +
                "When given a mood, activity, or music request, output exactly 5 Spotify search queries " +
                "that would find great matching songs. Output ONLY the queries, one per line, " +
                "no numbering, no explanations, no extra text.";
        return callGroqApi(CHAT_MODEL, prompt, null, null, systemPrompt);
    }

    /**
     * Stateless single-shot completion for the agent runtime (STRETCH §5). No
     * conversation history and no command-tag chat prompt — the caller supplies
     * its own system prompt. Throws on a transport/provider failure so the agent
     * loop aborts cleanly instead of mistaking an error banner for real output.
     */
    public String complete(String systemPrompt, String userPrompt) throws Exception {
        if (!hasApiKey()) throw new IllegalStateException("Groq has no API key configured.");
        String out = callGroqApi(CHAT_MODEL, userPrompt, null, null, systemPrompt);
        if (isErrorReply(out)) throw new RuntimeException(out);
        return out;
    }

    /** True when {@link #callGroqApi} returned one of its user-facing error banners. */
    private static boolean isErrorReply(String s) {
        return s == null || s.startsWith("Error:") || s.startsWith("Sorry,");
    }

    /**
     * Specialized AI call for calendar and task suggestions.
     * Expects a JSON object matching the requested schema.
     */
    public CompletableFuture<String> callGroqForCalendar(String prompt) {
        return CompletableFuture.supplyAsync(() -> {
            String systemPrompt = "You are a calendar assistant helping to schedule events and manage tasks." +
                    "Follow the user's instructions regarding formatting carefully.";
            return callGroqApi(THINK_MODEL, prompt, null, null, systemPrompt);
        });
    }

    private String callGroqApi(String modelName, String prompt, String imageBase64, List<JsonObject> history, String systemPrompt) {

        // 1. Safely build the JSON Request using Gson
        JsonObject payload = new JsonObject();
        payload.addProperty("model", modelName);
        payload.addProperty("temperature", 0.5);
        payload.addProperty("max_tokens", 2048);

        // Tell Groq to hide the raw <think> tags so Piper TTS doesn't read them
        if (modelName.equals(THINK_MODEL)) {
            payload.addProperty("reasoning_format", "hidden");
        }

        JsonArray messages = new JsonArray();

        JsonObject systemMsg = new JsonObject();
        systemMsg.addProperty("role", "system");
        systemMsg.addProperty("content", systemPrompt);
        messages.add(systemMsg);

        // Include conversation history if provided
        if (history != null && !history.isEmpty()) {
            for (JsonObject msg : history) {
                messages.add(msg);
            }
        }

        JsonObject userMsg = new JsonObject();
        userMsg.addProperty("role", "user");
        if (imageBase64 == null) {
            userMsg.addProperty("content", prompt);
        } else {
            JsonArray contentArr = new JsonArray();
            JsonObject textObj = new JsonObject();
            textObj.addProperty("type", "text");
            textObj.addProperty("text", prompt);
            contentArr.add(textObj);
            
            JsonObject imgObj = new JsonObject();
            imgObj.addProperty("type", "image_url");
            JsonObject urlObj = new JsonObject();
            urlObj.addProperty("url", imageBase64);
            imgObj.add("image_url", urlObj);
            contentArr.add(imgObj);
            
            userMsg.add("content", contentArr);
        }
        messages.add(userMsg);

        payload.add("messages", messages);

        // Convert the Java Object into a clean JSON String
        String jsonPayload = gson.toJson(payload);

        // 2. Send the HTTP Request with retry on transient failures
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(GROQ_API_URL))
                .header("Authorization", "Bearer " + GROQ_API_KEY)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonPayload))
                .timeout(Duration.ofSeconds(30))
                .build();

        Exception lastException = null;
        for (int attempt = 0; attempt <= MAX_RETRIES; attempt++) {
            try {
                if (attempt > 0) {
                    System.out
                            .println("[Groq] Retry attempt " + attempt + "/" + MAX_RETRIES + " for model " + modelName);
                    Thread.sleep(1000L * attempt); // back-off: 1s, 2s
                }

                HttpResponse<String> response = EgressClient.global().send(
                        client, request, HttpResponse.BodyHandlers.ofString(),
                        "groq", "chat-completion",
                        EgressClient.classes(EgressClient.DataClass.CHAT_TEXT,
                                imageBase64 != null ? EgressClient.DataClass.IMAGE : null));
                String body = response.body();
                int statusCode = response.statusCode();

                // Debug: log status and truncated response
                System.out.println("[Groq] HTTP " + statusCode + " | Response length: " + body.length());

                if (statusCode == 429) {
                    // Rate-limited — always retry with back-off
                    System.err.println("[Groq] Rate limited (429). Waiting before retry...");
                    lastException = new RuntimeException("Rate limited");
                    Thread.sleep(2000L * (attempt + 1));
                    continue;
                }

                if (statusCode != 200) {
                    System.err.println("[Groq] Error response: " + body.substring(0, Math.min(500, body.length())));
                    return "Sorry, the AI service returned an error. Please try again.";
                }

                // Safely extract the AI's response text using Gson
                JsonObject responseJson = JsonParser.parseString(body).getAsJsonObject();

                String content = responseJson
                        .getAsJsonArray("choices")
                        .get(0).getAsJsonObject()
                        .getAsJsonObject("message")
                        .get("content").getAsString();

                // Check for truncation
                String finishReason = responseJson
                        .getAsJsonArray("choices")
                        .get(0).getAsJsonObject()
                        .get("finish_reason").getAsString();
                if (!"stop".equals(finishReason)) {
                    System.out
                            .println("[Groq] Warning: finish_reason=" + finishReason + " (response may be truncated)");
                }

                System.out.println("[Groq] AI said (" + content.length() + " chars): "
                        + content.substring(0, Math.min(100, content.length())) + "...");
                return content;

            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return "Error: Request interrupted.";
            } catch (EgressClient.EgressDeniedException denied) {
                // Don't retry — policy is the same on the next attempt. Surface
                // the deny reason directly so the user knows where to look.
                return "Error: Groq is blocked by the privacy firewall ("
                        + denied.reason + "). Re-enable it under Settings → PRIVACY.";
            } catch (Exception e) {
                lastException = e;
                System.err.println("[Groq] API Error (attempt " + (attempt + 1) + "): " + e.getMessage());
            }
        }

        // All retries exhausted
        System.err.println("[Groq] All retries failed. Last error: " +
                (lastException != null ? lastException.getMessage() : "unknown"));
        return "Error: Could not reach the AI service after " + (MAX_RETRIES + 1) + " attempts. " +
                "Check your internet connection and GROQ_API_KEY.";
    }

    public void extractSessionProfile() {
        if (conversationHistory.isEmpty()) return;
        
        System.out.println("--> Extracting session profile from history...");
        List<JsonObject> historySnapshot = new ArrayList<>(conversationHistory);
        
        CompletableFuture.runAsync(() -> {
            StringBuilder sb = new StringBuilder();
            for (JsonObject msg : historySnapshot) {
                sb.append(msg.get("role").getAsString()).append(": ").append(msg.get("content").getAsString()).append("\n");
            }
            
            String prompt = "Review this conversation history between a USER and an ASSISTANT. " +
                            "Identify any NEW personal facts, user preferences, habits, goals, dislikes, or nicknames that the assistant should remember for the future. " +
                            "Output them strictly as commands (e.g. [CMD:ADD_PREFERENCE:likes coffee], [CMD:ADD_NOTE:plays guitar]). " +
                            "Only extract solid, explicit facts. If nothing new is found, output nothing.\n\n" + 
                            "Conversation Window:\n" + sb.toString();
            
            try {
                String result = callGroqApi(CHAT_MODEL, prompt, null, null, "You are a background profiling agent. Output strictly the ADD commands based on the history provided. Do not include introductory or concluding text.");
                
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\[CMD:([^\\]]+)\\]").matcher(result);
                boolean updated = false;
                while (m.find()) {
                    String cmdStr = m.group(1);
                    String[] parts = cmdStr.split(":", 2);
                    if (parts.length == 2) {
                        String type = parts[0];
                        String arg = parts[1];
                        switch (type) {
                            case "ADD_PREFERENCE": ProfileManager.getInstance().getUserProfile().preferences.add(arg); updated = true; break;
                            case "ADD_DISLIKE": ProfileManager.getInstance().getUserProfile().dislikes.add(arg); updated = true; break;
                            case "ADD_GOAL": ProfileManager.getInstance().getUserProfile().goals.add(arg); updated = true; break;
                            case "ADD_HABIT": ProfileManager.getInstance().getUserProfile().habits.add(arg); updated = true; break;
                            case "ADD_NICKNAME": ProfileManager.getInstance().getUserProfile().nicknames.add(arg); updated = true; break;
                            case "ADD_NOTE": ProfileManager.getInstance().getUserProfile().notes.add(arg); updated = true; break;
                        }
                    }
                }
                if (updated) {
                    System.out.println("--> Background profiled successfully, saved " + historySnapshot.size() + " turns of context.");
                    ProfileManager.getInstance().saveProfile();
                }
            } catch (Exception e) {
                System.err.println("Session profile extraction failed: " + e.getMessage());
            }
        });
    }
}