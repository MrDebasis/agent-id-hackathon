package ai.agentid.voice;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Collections;

/**
 * The agent's model address, {@code POST /agent/llm}: Agora sends each turn here instead of straight
 * to Claude, and this passes it on unchanged except for one repair.
 *
 * Why (21 Nov 2026): when the microphone picks up a sound with no words, Agora adds a customer turn with empty
 * text. Claude refuses any conversation holding an empty message ("user messages must have non-empty content"), so
 * the agent said "Sorry, one moment please" - and went on saying it for every later turn, because the empty turn
 * stays in the history Agora resends. Here an empty turn is given a short note in place of nothing, so the
 * conversation carries on.
 *
 * The caller must present the model key itself (the one Agora was given for this agent), compared in constant
 * time; with no key set the address does not exist. Claude's answer is streamed back as it arrives.
 */
@RestController
public class LlmRelay {

    public static final String PATH = "/agent/llm";
    /** What an empty customer turn becomes. It tells the model what happened, so it does not answer a question nobody asked. */
    static final String UNHEARD = "[The customer made a sound but no words were heard. If you have just answered them, "
            + "say nothing more than a brief \"Sorry, I didn't catch that\"; do not call a tool for this.]";
    /** An empty turn of the agent's own, which Claude refuses just the same. */
    static final String SILENT = "(nothing said)";
    private static final Logger log = LoggerFactory.getLogger(LlmRelay.class);

    private final ObjectMapper json;
    private final byte[] key;
    private final String keyText;
    private final URI upstream;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    public LlmRelay(ObjectMapper json,
                                @Value("${app.agent.llm.api-key:}") String key,
                                @Value("${app.agent.llm.upstream:https://api.anthropic.com/v1/messages}") String upstream) {
        this.json = json;
        this.keyText = key == null ? "" : key.strip();
        this.key = keyText.getBytes(StandardCharsets.UTF_8);
        this.upstream = URI.create(upstream);
    }

    @PostMapping(path = PATH)
    public void relay(@RequestBody JsonNode body, HttpServletRequest request, HttpServletResponse response) throws IOException {
        if (key.length == 0) { response.setStatus(404); return; }
        if (!MessageDigest.isEqual(sentKey(request).getBytes(StandardCharsets.UTF_8), key)) {
            // names only, never values: enough to see how the caller presents its key
            log.warn("Model address refused a caller; headers sent: {}", Collections.list(request.getHeaderNames()));
            response.setStatus(401);
            return;
        }
        int mended = mend(body);
        if (mended > 0) log.info("Model address: {} empty turn(s) repaired before Claude saw them", mended);

        HttpRequest.Builder out = HttpRequest.newBuilder(upstream).timeout(Duration.ofSeconds(60))
                .header("content-type", "application/json")
                .header("x-api-key", keyText)
                .header("anthropic-version", headerOr(request, "anthropic-version", "2023-06-01"))
                .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)));
        String beta = request.getHeader("anthropic-beta");
        if (beta != null && !beta.isBlank()) out.header("anthropic-beta", beta);

        HttpResponse<InputStream> answer;
        try {
            answer = client.send(out.build(), HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            response.setStatus(502);
            return;
        } catch (IOException e) {
            log.warn("Model address could not reach Claude: {}", e.toString());
            response.setStatus(502);
            return;
        }
        if (answer.statusCode() >= 400) log.warn("Claude answered the agent with HTTP {}", answer.statusCode());
        response.setStatus(answer.statusCode());
        response.setContentType(answer.headers().firstValue("content-type").orElse("application/json"));
        response.setHeader("Cache-Control", "no-cache");
        try (InputStream in = answer.body(); OutputStream to = response.getOutputStream()) {
            byte[] buffer = new byte[4096];
            for (int n; (n = in.read(buffer)) != -1; ) {
                to.write(buffer, 0, n);
                to.flush();                       // each piece of the stream goes on at once, so speech starts early
            }
        }
    }

    /**
     * Gives every empty message some text, in place, and says how many it changed. Empty means no content, blank
     * text, or a list holding nothing but blank text; blank text beside a tool call is simply dropped.
     */
    static int mend(JsonNode body) {
        int mended = 0;
        if (!(body.path("messages") instanceof ArrayNode messages)) return 0;
        for (JsonNode m : messages) {
            if (!(m instanceof ObjectNode message)) continue;
            JsonNode content = message.get("content");
            if (content instanceof ArrayNode blocks) {
                for (int i = blocks.size() - 1; i >= 0; i--) {
                    JsonNode b = blocks.get(i);
                    if ("text".equals(b.path("type").asText()) && b.path("text").asText("").isBlank()) blocks.remove(i);
                }
                if (!blocks.isEmpty()) continue;
            } else if (content != null && !content.isNull() && !(content.isTextual() && content.asText().isBlank())) {
                continue;
            }
            message.put("content", "assistant".equals(message.path("role").asText()) ? SILENT : UNHEARD);
            mended++;
        }
        return mended;
    }

    private static String sentKey(HttpServletRequest request) {
        String direct = request.getHeader("x-api-key");
        if (direct != null && !direct.isBlank()) return direct.strip();
        String bearer = request.getHeader("Authorization");
        return bearer != null && bearer.startsWith("Bearer ") ? bearer.substring(7).strip() : "";
    }

    private static String headerOr(HttpServletRequest request, String name, String otherwise) {
        String value = request.getHeader(name);
        return value == null || value.isBlank() ? otherwise : value;
    }
}
