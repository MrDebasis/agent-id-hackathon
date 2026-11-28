package ai.agentid.voice;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** What the page calls: start a conversation, read what was said, end it. */
@RestController
@RequestMapping("/api")
public class VoiceApi {

    private final VoiceAgent agent;
    private final Sessions sessions;
    private final AgntidGateway gateway;

    public VoiceApi(VoiceAgent agent, Sessions sessions, AgntidGateway gateway) {
        this.agent = agent;
        this.sessions = sessions;
        this.gateway = gateway;
    }

    /** Whether the voice can start, and if not, which settings are missing (names only). */
    @GetMapping("/status")
    public Map<String, Object> status() {
        List<String> missing = agent.missing();
        return Map.of("ready", missing.isEmpty(), "missing", missing, "tools", agent.toolsConnected(), "guard", gateway.enabled() ? "AgntID" : "");
    }

    @PostMapping("/sessions")
    public VoiceAgent.Joined start() {
        return agent.start();
    }

    @GetMapping("/sessions/{key}/transcript")
    public ResponseEntity<Map<String, Object>> transcript(@PathVariable String key) {
        List<VoiceAgent.Line> lines = agent.transcript(key);
        if (lines == null) return ResponseEntity.notFound().build();
        return ResponseEntity.ok(Map.of("lines", lines));
    }

    /** The tool calls made since card number `after`, as cards for the screen. 404 once the conversation is over. */
    @GetMapping("/sessions/{key}/cards")
    public ResponseEntity<Map<String, Object>> cards(@PathVariable String key, @RequestParam(defaultValue = "0") int after) {
        List<Sessions.Card> cards = sessions.cardsAfter(key, after);
        if (cards == null) return ResponseEntity.notFound().build();
        return ResponseEntity.ok(Map.of("cards", cards, "last", cards.isEmpty() ? after : cards.get(cards.size() - 1).seq()));
    }

    /**
     * What the customer asks, typed instead of spoken: the words AgntID is given as the task for the tool calls
     * that follow. For trying a request without a microphone; a spoken conversation never needs it.
     */
    @PostMapping("/sessions/{key}/request")
    public ResponseEntity<Void> typed(@PathVariable String key, @org.springframework.web.bind.annotation.RequestBody Map<String, String> body) {
        Sessions.Session s = sessions.find(key);
        if (s == null) return ResponseEntity.notFound().build();
        s.typedRequest = body.getOrDefault("text", "").strip();
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/sessions/{key}/end")
    public ResponseEntity<Void> end(@PathVariable String key) {
        agent.stop(key);
        return ResponseEntity.noContent().build();
    }

    @ExceptionHandler(VoiceAgent.Refusal.class)
    public ResponseEntity<Map<String, String>> refused(VoiceAgent.Refusal e) {
        return ResponseEntity.status(409).body(Map.of("message", e.getMessage()));
    }
}
