package com.sentient.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

/**
 * Self-test for the STRETCH §12 flashcard service. Covers:
 * <ol>
 *   <li>SM-2 algorithm: failures reset interval; successes ramp it up.</li>
 *   <li>CRUD + persistence round-trip.</li>
 *   <li>Due filtering: cards with past-or-equal dueDate land in dueToday();
 *       future cards do not.</li>
 *   <li>Deck enumeration.</li>
 * </ol>
 */
public final class FlashcardSelfTest {
    public static void main(String[] args) throws Exception {
        try {
            testSm2Algorithm();
            testCrudRoundTrip();
            testDueFiltering();
            testDeckEnumeration();
            System.out.println("[FlashcardSelfTest] all checks PASSED");
        } catch (AssertionError ae) {
            System.err.println("[FlashcardSelfTest] FAILED: " + ae.getMessage());
            ae.printStackTrace(System.err);
            System.exit(1);
        }
    }

    private static void testSm2Algorithm() {
        FlashcardService.Card c = new FlashcardService.Card();
        c.front = "Q"; c.back = "A";
        // First success (quality=5) → repetitions=1, interval=1.
        FlashcardService.apply(c, 5);
        require(c.repetitions == 1, "rep=1 after first success, got " + c.repetitions);
        require(c.interval == 1, "interval=1 after first success, got " + c.interval);
        require(c.ease > 2.5, "ease ramps up on quality=5, got " + c.ease);
        // Second success → repetitions=2, interval=6.
        FlashcardService.apply(c, 5);
        require(c.repetitions == 2, "rep=2 after second success");
        require(c.interval == 6, "interval=6 after second success, got " + c.interval);
        // Third success → repetitions=3, interval = round(6 * ease).
        FlashcardService.apply(c, 5);
        require(c.repetitions == 3, "rep=3");
        require(c.interval > 6, "interval grows past 6; got " + c.interval);
        // Failure resets repetitions.
        FlashcardService.apply(c, 0);
        require(c.repetitions == 0, "rep resets to 0 on failure");
        require(c.interval == 1, "interval drops to 1 on failure");
        // Ease never below 1.3.
        for (int i = 0; i < 20; i++) FlashcardService.apply(c, 0);
        require(c.ease >= 1.3, "ease floor 1.3 enforced, got " + c.ease);
    }

    private static void testCrudRoundTrip() throws IOException {
        Path tmp = Files.createTempFile("cards-", ".json");
        Files.deleteIfExists(tmp);
        FlashcardService s = new FlashcardService(tmp);
        FlashcardService.Card c = s.add("What is 2+2?", "4", "math", "self-test");
        require(c.id != null && !c.id.isEmpty(), "card has id");
        require(s.all().size() == 1, "1 card after add");
        FlashcardService s2 = new FlashcardService(tmp);
        require(s2.all().size() == 1, "card persists across reload");
        require(s2.get(c.id) != null, "card retrievable by id");
        require(s2.remove(c.id), "remove returns true");
        require(s2.all().isEmpty(), "card gone after remove");
        Files.deleteIfExists(tmp);
    }

    private static void testDueFiltering() throws IOException {
        Path tmp = Files.createTempFile("cards-", ".json");
        Files.deleteIfExists(tmp);
        FlashcardService s = new FlashcardService(tmp);
        FlashcardService.Card c1 = s.add("front-1", "back-1", "d1", "");
        FlashcardService.Card c2 = s.add("front-2", "back-2", "d1", "");
        // Both due today initially.
        require(s.dueToday().size() == 2, "both new cards due today");
        // Push c1 to 5 days out.
        c1.dueDate = LocalDate.now().plusDays(5).toString();
        List<FlashcardService.Card> due = s.dueToday();
        require(due.size() == 1, "after pushing c1 out, only 1 due");
        require(due.get(0).id.equals(c2.id), "c2 is the due one");
        Files.deleteIfExists(tmp);
    }

    private static void testDeckEnumeration() throws IOException {
        Path tmp = Files.createTempFile("cards-", ".json");
        Files.deleteIfExists(tmp);
        FlashcardService s = new FlashcardService(tmp);
        s.add("a", "b", "deck-A", "");
        s.add("c", "d", "deck-B", "");
        s.add("e", "f", "deck-A", "");
        require(s.deckNames().size() == 2, "two decks, got " + s.deckNames());
        require(s.deckNames().contains("deck-A"), "deck-A present");
        require(s.deckNames().contains("deck-B"), "deck-B present");
        Files.deleteIfExists(tmp);
    }

    private static void require(boolean c, String msg) {
        if (!c) throw new AssertionError(msg);
    }
}
