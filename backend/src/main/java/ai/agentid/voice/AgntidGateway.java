package ai.agentid.voice;

import ai.agentid.voice.Sessions.Session;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The way to the tools through AgntID. With AGNTID_MCP_URL set (the customer-hosted AgntID runtime's MCP address),
 * a tool call the voice agent makes is not run here: it is handed to the AgntID runtime, which checks it against
 * policy and against what the customer actually asked for, and only then calls the real tool (McpController's
 * internal address). A denied call never reaches the tool.
 *
 * What AgntID is told the task is: the customer's own recent words, as the speech recogniser wrote them - never
 * the model's description of what it is doing. A task is opened for those words (agntid_task_open), every call
 * made while they are the newest carries its ID, and it is closed when the customer says something new.
 */
@Service
public class AgntidGateway {

    private static final Logger log = LoggerFactory.getLogger(AgntidGateway.class);
    private static final Pattern DATA = Pattern.compile("^data: (.*)$", Pattern.MULTILINE);

    /** What came back: the words for the agent, and whether AgntID let the call through to the tool. */
    public record Verdict(String text, boolean error, java.util.List<Sessions.Fact> checks) {
        Verdict(String text, boolean error) {
            this(text, error, java.util.List.of());
        }
    }

    /**
     * Reads AgntID's answer to a protected call. It is JSON with the stages the call went through
     * (__agntid_execution_flow: guardrails, intent, policy, credentials, output shield, execution) and, when the call
     * ran, what may be passed on (__agntid_result: an answer and the facts AgntID approved from the tool's output).
     * Anything else (a plain refusal, an unknown tool) is passed on as it is.
     */
    Verdict read(String text, boolean error) {
        // a denied call arrives as "Error executing tool <name>: {…}": the JSON is what matters
        int at = text.indexOf("{\"__agntid_execution_flow\"");
        if (at > 0) text = text.substring(at);
        JsonNode root;
        try {
            root = json.readTree(text);
        } catch (IOException notJson) {
            return new Verdict(text, error);
        }
        JsonNode flow = root.path("__agntid_execution_flow");
        if (flow.isMissingNode()) return new Verdict(text, error);
        java.util.List<Sessions.Fact> checks = new java.util.ArrayList<>();
        String failed = "";
        for (JsonNode step : flow.path("steps")) {
            String name = step.path("step").asText().replace('_', ' ');
            String status = step.path("status").asText();
            String extra = "";
            JsonNode d = step.path("details");
            if (d.has("verdict")) extra = " · " + d.path("verdict").asText() + (d.has("confidence") ? " " + d.path("confidence").asText() : "");
            if (d.has("policy_name")) extra = " · " + d.path("policy_name").asText();
            checks.add(new Sessions.Fact(name, status + extra));
            boolean bad = !(status.equals("passed") || status.equals("success") || status.equals("skipped"));
            if (bad && failed.isEmpty()) {
                String why = firstText(d, "reason", "message", "denial_reason", "explanation", "verdict_code", "error");
                failed = name + (why.isEmpty() ? "" : ": " + why);
            }
        }
        boolean ok = flow.path("final_outcome").asText().equals("success");
        if (ok) {
            JsonNode result = root.path("__agntid_result");
            StringBuilder say = new StringBuilder(result.path("answer").asText(""));
            for (JsonNode f : result.path("approved_facts")) say.append(say.length() == 0 ? "" : " ").append("Fact: ").append(f.asText());
            if (say.length() == 0) say.append(result.isMissingNode() ? "Done." : result.toString());
            return new Verdict(say.toString(), false, checks);
        }
        String reason = firstText(flow, "terminal_reason", "client_message");
        String code = flow.path("error_code").asText("");
        String meaning = switch (code) {
            case "TOOL_NOT_RELEVANT" -> "This action has nothing to do with what the customer asked for.";
            case "DECISION_CALL_deny" -> "This call, with these values, does not match what the customer asked for.";
            default -> "";
        };
        String why = (reason.isEmpty() ? "AgntID did not allow this call." : reason) + (meaning.isEmpty() ? "" : " " + meaning)
                + (code.isEmpty() ? "" : " [" + code + "]");
        return new Verdict(why, true, checks);
    }

    private static String firstText(JsonNode node, String... names) {
        for (String n : names) {
            String v = node.path(n).asText("");
            if (!v.isBlank()) return v;
        }
        return "";
    }

    private final ObjectMapper json;
    private final String url;
    private final String agentId;
    private final String prefix;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final AtomicInteger ids = new AtomicInteger();
    private volatile String mcpSession;

    public AgntidGateway(ObjectMapper json,
                         @Value("${app.agent.agntid.mcp-url:}") String url,
                         @Value("${app.agent.agntid.agent-id:horizon-voice-agent-v1}") String agentId,
                         @Value("${app.agent.agntid.tool-prefix:horizon_}") String prefix) {
        this.json = json;
        this.url = url == null ? "" : url.strip();
        this.agentId = agentId;
        this.prefix = prefix;
    }

    public boolean enabled() {
        return !url.isEmpty();
    }

    public String agentId() {
        return agentId;
    }

    /** Runs one tool through AgntID for this conversation, under a task opened for the customer's words. */
    public synchronized Verdict call(Session session, String tool, JsonNode args, String customerWords) {
        try {
            String task = taskFor(session, customerWords);
            ObjectNode a = args != null && args.isObject() ? ((ObjectNode) args).deepCopy() : json.createObjectNode();
            a.put("agntid_task_id", task);
            return toolCall(prefix + tool, a);
        } catch (IOException | RuntimeException e) {
            log.warn("AgntID could not be reached for {}: {}", tool, e.toString());
            // fail closed: with the access layer unreachable, nothing runs
            return new Verdict("The access control layer (AgntID) could not be reached, so nothing was done.", true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Verdict("The access control layer (AgntID) could not be reached, so nothing was done.", true);
        }
    }

    /**
     * Opens the task for the customer's newest words ahead of any tool call. Opening a task is the slow part (AgntID
     * analyses the request), so it is done while the model is still thinking, and the tool call that follows finds
     * the task ready. Nothing is decided here: every call is still checked when it is made.
     */
    public synchronized void prepare(Session session, String customerWords) {
        if (!enabled()) return;
        try {
            taskFor(session, customerWords);
        } catch (IOException | RuntimeException e) {
            log.info("AgntID task was not opened ahead of time: {}", e.toString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Closes the conversation's open task, if any. */
    public synchronized void close(Session session) {
        if (!enabled() || session.taskId == null) return;
        try {
            toolCall("agntid_task_close", json.createObjectNode().put("task_id", session.taskId));
        } catch (Exception e) {
            log.info("AgntID task {} was not closed: {}", session.taskId, e.toString());
        }
        session.taskId = null;
        session.taskWords = null;
    }

    private String taskFor(Session session, String words) throws IOException, InterruptedException {
        if (session.taskId != null && words.equals(session.taskWords)) return session.taskId;
        if (session.taskId != null) close(session);
        String id = "task-" + session.key.substring(0, Math.min(12, session.key.length())) + "-" + session.taskCount.incrementAndGet();
        ObjectNode open = json.createObjectNode().put("task_id", id).put("agent_id", agentId).put("user_id", session.userId()).put("prompt", words);
        Verdict opened = toolCall("agntid_task_open", open);
        log.info("AgntID task {} opened for: \"{}\" -> {}", id, words, opened.text().replaceAll("\\s+", " "));
        session.taskId = id;
        session.taskWords = words;
        return id;
    }

    private Verdict toolCall(String name, ObjectNode arguments) throws IOException, InterruptedException {
        ObjectNode params = json.createObjectNode().put("name", name);
        params.set("arguments", arguments);
        JsonNode answer = rpc("tools/call", params);
        if (answer.has("error")) return new Verdict(answer.path("error").path("message").asText("AgntID refused the call."), true);
        StringBuilder text = new StringBuilder();
        for (JsonNode c : answer.path("result").path("content")) if (c.path("type").asText().equals("text")) text.append(c.path("text").asText());
        return read(text.toString().strip(), answer.path("result").path("isError").asBoolean(false));
    }

    private JsonNode rpc(String method, JsonNode params) throws IOException, InterruptedException {
        if (mcpSession == null) connect();
        JsonNode answer = post(method, params, true);
        if (answer == null) {                             // the runtime forgot our MCP session (restart, re-sync): once more
            connect();
            answer = post(method, params, true);
        }
        if (answer == null) throw new IOException("AgntID gave no answer to " + method);
        return answer;
    }

    private void connect() throws IOException, InterruptedException {
        mcpSession = null;
        ObjectNode p = json.createObjectNode().put("protocolVersion", "2025-03-26");
        p.putObject("capabilities");
        p.putObject("clientInfo").put("name", agentId).put("version", "1.0.0");
        if (post("initialize", p, true) == null) throw new IOException("AgntID did not accept the connection");
        post("notifications/initialized", null, false);
    }

    /** One JSON-RPC message. Null when the runtime refuses the request itself (an unknown MCP session). */
    private JsonNode post(String method, JsonNode params, boolean wantsAnswer) throws IOException, InterruptedException {
        ObjectNode body = json.createObjectNode().put("jsonrpc", "2.0").put("method", method);
        if (params != null) body.set("params", params);
        if (wantsAnswer) body.put("id", ids.incrementAndGet());
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(45))
                .header("Content-Type", "application/json").header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        if (mcpSession != null) b.header("Mcp-Session-Id", mcpSession);
        HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        r.headers().firstValue("Mcp-Session-Id").ifPresent(s -> mcpSession = s);
        if (!wantsAnswer) return null;
        if (r.statusCode() >= 400) {
            log.info("AgntID answered {} with HTTP {}", method, r.statusCode());
            return null;
        }
        String text = r.body();
        if (r.headers().firstValue("Content-Type").orElse("").contains("event-stream")) {
            Matcher m = DATA.matcher(text);
            String last = null;
            while (m.find()) last = m.group(1);
            if (last == null) return null;
            text = last;
        }
        return json.readTree(text);
    }
}
