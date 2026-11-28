package ai.agentid.voice;

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The open conversations, in memory: each has its own copy of the sample bank records and the cards its tool
 * calls put on the screen. A tool call must name an open conversation; that is what decides whose records it sees.
 */
@Component
public class Sessions {

    public record Fact(String label, String value) {
    }

    public record Table(List<String> head, List<List<String>> rows) {
    }

    /**
     * One tool call, as the screen shows it. kind: READ (looks something up), WRITE (changes a record),
     * MONEY (moves money), SENSITIVE (changes how the customer is reached), END. refused: the tool said no.
     * checks: the stages AgntID put the call through, each with its result.
     * guard: null when nothing stood in front of the tool; ALLOWED or BLOCKED when the access layer (AgntID) decided.
     */
    public record Card(int seq, String tool, String kind, boolean refused, String title, List<Fact> facts, Table table, String note,
                       Map<String, Object> arguments, String guard, List<Fact> checks) {
        Card guarded(String by, List<Fact> stages) {
            return new Card(seq, tool, kind, refused, title, facts, table, note, arguments, by, stages);
        }
    }

    static final class Session {
        final String key;
        final Bank bank = new Bank();
        final List<Card> cards = new CopyOnWriteArrayList<>();
        final AtomicInteger seq = new AtomicInteger();
        // the AgntID task open for the customer's current words (AgntidGateway)
        final AtomicInteger taskCount = new AtomicInteger();
        volatile String taskId;
        volatile String taskWords;
        /** What the customer asked, typed instead of spoken: for trying a request without a microphone. */
        volatile String typedRequest;
        /** What the last tool that ran said, in its own words (the bank's own system, not AgntID's summary of it). */
        volatile String lastSay;
        /** While AgntID is deciding a call, cards after this number are kept back, so the screen never shows one without its verdict. */
        volatile int showUpTo = Integer.MAX_VALUE;

        String userId() {
            return bank.customer.toLowerCase(java.util.Locale.ROOT).replace(' ', '.');
        }

        Session(String key) {
            this.key = key;
        }
    }

    private final Map<String, Session> open = new ConcurrentHashMap<>();

    Session open(String key) {
        Session s = new Session(key);
        open.put(key, s);
        return s;
    }

    java.util.Collection<Session> all() {
        return open.values();
    }

    Session find(String key) {
        return key == null ? null : open.get(key.strip());
    }

    void close(String key) {
        open.remove(key);
    }

    /** The cards after this one, oldest first. Null when there is no such conversation. */
    public List<Card> cardsAfter(String key, int after) {
        Session s = find(key);
        return s == null ? null : s.cards.stream().filter(c -> c.seq() > after && c.seq() <= s.showUpTo).toList();
    }
}
