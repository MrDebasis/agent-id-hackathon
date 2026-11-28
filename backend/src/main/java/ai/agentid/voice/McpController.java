package ai.agentid.voice;

import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The agent's tools over MCP (Streamable HTTP) at {@code POST /agent/mcp}: initialize, tools/list, tools/call and
 * ping, stateless, one JSON answer per request - the shape Agora's agent uses, and any MCP proxy in front of it.
 *
 * Every request needs {@code Authorization: Bearer <AGENT_MCP_TOKEN>}, compared in constant time. With no token
 * set the address does not exist (404). A tool call must also name an open conversation.
 */
@RestController
public class McpController {

    public static final String PATH = "/agent/mcp";
    private static final Logger log = LoggerFactory.getLogger(McpController.class);
    private static final List<String> VERSIONS = List.of("2025-06-18", "2025-03-26", "2024-11-05");
    private static final String INSTRUCTIONS = "Tools for serving one bank customer. Send the session ID from your instructions with "
            + "every call. Speak from what a tool returns; never invent a balance, a date or a payment.";

    /** The real tools, for the AgntID runtime on this machine to call. Not behind the public address. */
    public static final String INTERNAL = "/internal/mcp";

    private final Tools tools;
    private final byte[] token;
    private final AgntidGateway gateway;
    private final Sessions sessions;
    private final VoiceAgent voice;

    public McpController(Tools tools, AgntidGateway gateway, Sessions sessions, @org.springframework.context.annotation.Lazy VoiceAgent voice,
                         @Value("${app.agent.mcp-token:}") String token) {
        this.tools = tools;
        this.gateway = gateway;
        this.sessions = sessions;
        this.voice = voice;
        if (gateway.enabled()) {
            java.util.concurrent.ScheduledExecutorService early = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "agntid-task-ahead");
                t.setDaemon(true);
                return t;
            });
            early.scheduleWithFixedDelay(this::openTasksAhead, 3, 1, java.util.concurrent.TimeUnit.SECONDS);
        }
        this.token = token == null ? new byte[0] : token.strip().getBytes(StandardCharsets.UTF_8);
    }

    @PostMapping(path = PATH, consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> rpc(@RequestBody JsonNode message, @RequestHeader(value = "Authorization", required = false) String authorization) {
        ResponseEntity<Void> refused = gate(authorization);
        if (refused != null) return refused;
        return handle(message, gateway.enabled());
    }

    /**
     * The same tools with nothing in front of them: what AgntID's runtime calls once it has allowed a call. It takes
     * no token, so it answers only callers on this machine or its private network (the runtime's container), and it
     * is not under /agent, so the public address never leads here.
     */
    @PostMapping(path = INTERNAL, consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> internal(@RequestBody JsonNode message, jakarta.servlet.http.HttpServletRequest request) {
        if (!local(request)) return ResponseEntity.notFound().build();
        return handle(message, false);
    }

    @RequestMapping(path = INTERNAL, method = {RequestMethod.GET, RequestMethod.DELETE})
    public ResponseEntity<Void> internalNoStream(jakarta.servlet.http.HttpServletRequest request) {
        return local(request) ? ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).header("Allow", "POST").build() : ResponseEntity.notFound().build();
    }

    static boolean local(jakarta.servlet.http.HttpServletRequest request) {
        // a request that came through the tunnel or a proxy carries this header; the runtime's own call does not
        if (request.getHeader("X-Forwarded-For") != null) return false;
        try {
            java.net.InetAddress from = java.net.InetAddress.getByName(request.getRemoteAddr());
            return from.isLoopbackAddress() || from.isSiteLocalAddress();
        } catch (java.net.UnknownHostException e) {
            return false;
        }
    }

    private ResponseEntity<?> handle(JsonNode message, boolean guarded) {
        if (!message.isObject()) return ResponseEntity.ok(error(null, -32600, "Send one JSON-RPC request per POST."));
        String method = message.path("method").asText("");
        JsonNode id = message.get("id");
        if (id == null || id.isNull()) return ResponseEntity.accepted().build();          // a notification: nothing to answer
        try {
            return ResponseEntity.ok(switch (method) {
                case "initialize" -> result(id, Map.of(
                        "protocolVersion", version(message.at("/params/protocolVersion").asText("")),
                        "capabilities", Map.of("tools", Map.of("listChanged", false)),
                        "serverInfo", Map.of("name", "horizon-bank-service-agent", "version", "1.0.0"),
                        "instructions", INSTRUCTIONS));
                case "ping" -> result(id, Map.of());
                case "tools/list" -> result(id, Map.of("tools", tools.all().stream().map(McpController::describe).toList()));
                case "tools/call" -> guarded ? guardedCall(id, message.get("params")) : call(id, message.get("params"));
                default -> error(id, -32601, "Method not found: " + method);
            });
        } catch (RuntimeException e) {
            log.warn("MCP {} failed", method, e);
            return ResponseEntity.ok(error(id, -32603, "The server could not handle " + method + "."));
        }
    }

    /** No server-to-client stream and no sessions of the protocol's own: GET and DELETE are not offered. */
    @RequestMapping(path = PATH, method = {RequestMethod.GET, RequestMethod.DELETE})
    public ResponseEntity<Void> noStream(@RequestHeader(value = "Authorization", required = false) String authorization) {
        ResponseEntity<Void> refused = gate(authorization);
        return refused != null ? refused : ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).header("Allow", "POST").build();
    }

    private ResponseEntity<Void> gate(String header) {
        if (token.length == 0) return ResponseEntity.notFound().build();
        String sent = header != null && header.startsWith("Bearer ") ? header.substring(7).strip() : "";
        return MessageDigest.isEqual(sent.getBytes(StandardCharsets.UTF_8), token) ? null
                : ResponseEntity.status(HttpStatus.UNAUTHORIZED).header("WWW-Authenticate", "Bearer").build();
    }

    private static Map<String, Object> describe(Tools.Tool t) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("name", t.name());
        d.put("description", t.description());
        d.put("inputSchema", t.inputSchema());
        // MCP's own hints, so a proxy can tell a tool that only reads from one that changes something
        d.put("annotations", Map.of("readOnlyHint", t.kind().equals("READ"), "destructiveHint", t.kind().equals("MONEY") || t.kind().equals("SENSITIVE")));
        return d;
    }

    private Map<String, Object> call(JsonNode id, JsonNode params) {
        String name = params == null ? "" : params.path("name").asText("");
        Tools.Out out = tools.call(name, params == null ? null : params.get("arguments"));
        if (out == null) return error(id, -32602, "Unknown tool: " + name);
        // a refusal is an answer the agent reads and passes on, not a protocol error
        return result(id, Map.of("content", List.of(Map.of("type", "text", "text", out.say())), "isError", false));
    }

    /**
     * A call from the voice agent with AgntID in front: AgntID decides, and runs the real tool itself when it allows.
     * Whether the tool ran is read from the conversation's own cards, not from the wording of AgntID's answer.
     */
    private Map<String, Object> guardedCall(JsonNode id, JsonNode params) {
        String name = params == null ? "" : params.path("name").asText("");
        Tools.Tool tool = tools.find(name);
        if (tool == null) return error(id, -32602, "Unknown tool: " + name);
        JsonNode args = params.get("arguments");
        Sessions.Session session = sessions.find(args == null ? "" : args.path("sessionId").asText(""));
        if (session == null) return call(id, params);                     // no such conversation: the tool says so itself
        if (tool.kind().equals("END")) return call(id, params);           // leaving is not an access question
        int before = session.cards.size();
        session.showUpTo = session.seq.get();
        AgntidGateway.Verdict verdict;
        try {
            verdict = gateway.call(session, name, args, customerWords(session));
        } catch (RuntimeException e) {
            session.showUpTo = Integer.MAX_VALUE;
            throw e;
        }
        String say;
        if (session.cards.size() > before) {
            int last = session.cards.size() - 1;
            session.cards.set(last, session.cards.get(last).guarded("ALLOWED", verdict.checks()));
            // AgntID's output shield hands back a summary and the facts it approved, without record numbers. A lookup's
            // own answer comes from the bank's own system and carries the payment and case numbers the next step needs,
            // so for a tool that only reads, the agent is given that answer once AgntID has allowed the call.
            say = tool.kind().equals("READ") && session.lastSay != null
                    ? "Allowed by AgntID. " + session.lastSay
                    : verdict.text();
        } else {
            Map<String, Object> shown = new LinkedHashMap<>();
            if (args != null) args.fields().forEachRemaining(f -> { if (!f.getKey().equals("sessionId")) shown.put(f.getKey(), f.getValue().asText()); });
            String why = verdict.text().isBlank() ? "AgntID did not allow this call." : verdict.text();
            if (why.startsWith("Unknown tool")) why = "This tool is not approved for the agent in AgntID, so the runtime does not offer it at all.";
            session.cards.add(new Sessions.Card(session.seq.incrementAndGet(), name, tool.kind(), true, "Blocked by AgntID", List.of(
                    new Sessions.Fact("The customer asked", session.taskWords == null ? "" : session.taskWords)), null, why, shown, "BLOCKED", verdict.checks()));
            // An intent denial means the call did not match the customer's words AS HEARD. On a voice line that is
            // often a misheard word, so the agent asks the customer to say it again: their new words become the task,
            // and the same call is then judged against them. Any other denial is final.
            boolean intent = why.contains("[TOOL_NOT_RELEVANT]") || why.contains("[DECISION_CALL_deny]") || why.contains("[DECISION_CALL_review]");
            say = "BLOCKED by the bank's access control (AgntID): " + why + " Nothing was done. " + (intent
                    ? "Say exactly this, in the customer's language, and nothing else: \"I'm not able to do that. The bank's access control "
                    + "blocked it, because it does not match what I heard you ask. If I misheard you, please say it once more.\" "
                    + "Try again only if the customer then repeats the request; if it is blocked a second time, say you cannot do this here "
                    + "and offer to open a case."
                    : "Tell the customer plainly that you are not allowed to do this here, and offer to open a case. Do not try again or another way.");
            log.info("AgntID blocked {}: {}", name, why.replaceAll("\\s+", " "));
        }
        session.showUpTo = Integer.MAX_VALUE;
        return result(id, Map.of("content", List.of(Map.of("type", "text", "text", say)), "isError", false));
    }

    /** Once a second: for each open conversation, the AgntID task for the customer's newest words is opened if it is not already. */
    private void openTasksAhead() {
        for (Sessions.Session session : sessions.all()) {
            try {
                String words = customerWords(session);
                if (!words.startsWith("(the customer has not") && !words.equals(session.taskWords)) gateway.prepare(session, words);
            } catch (RuntimeException e) {
                log.debug("Task ahead of time skipped: {}", e.toString());
            }
        }
    }

    /** What the customer asked for, in their own words: typed for a test, else their last two spoken turns. */
    private String customerWords(Sessions.Session session) {
        return Heard.repair(heardWords(session), session.bank);
    }

    /** The words as speech recognition wrote them, before any repair. */
    private String heardWords(Sessions.Session session) {
        if (session.typedRequest != null && !session.typedRequest.isEmpty()) return session.typedRequest;
        List<VoiceAgent.Line> lines = voice.transcript(session.key);
        if (lines == null) lines = List.of();
        int last = -1, before = -1;
        for (int i = lines.size() - 1; i >= 0; i--) {
            if (!lines.get(i).speaker().equals("YOU")) continue;
            if (last < 0) last = i;
            else { before = i; break; }
        }
        if (last < 0) return "(the customer has not asked for anything)";
        if (before < 0) return lines.get(last).text();
        // The request, the question the assistant put to the customer about it, and the customer's answer. A "yes" means
        // nothing without the question it answers, so the question travels with it, marked as the assistant's.
        StringBuilder asked = new StringBuilder();
        for (int i = before + 1; i < last; i++) asked.append(asked.length() == 0 ? "" : " ").append(lines.get(i).text());
        return lines.get(before).text() + (asked.length() == 0 ? " " : " (The assistant then said to the customer: " + asked + ") ") + lines.get(last).text();
    }

    private static String version(String asked) {
        return VERSIONS.contains(asked) ? asked : VERSIONS.get(1);
    }

    private static Map<String, Object> result(JsonNode id, Object result) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("jsonrpc", "2.0");
        r.put("id", id);
        r.put("result", result);
        return r;
    }

    private static Map<String, Object> error(JsonNode id, int code, String message) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("jsonrpc", "2.0");
        r.put("id", id);
        r.put("error", Map.of("code", code, "message", message));
        return r;
    }
}
