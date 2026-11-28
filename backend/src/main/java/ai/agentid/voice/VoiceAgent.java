package ai.agentid.voice;

import com.fasterxml.jackson.databind.JsonNode;
import io.agora.media.RtcTokenBuilder2;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The voice agent: an Agora Conversational AI agent started in a channel of its own for each conversation, which
 * the person's browser joins with its microphone. The whole agent travels with the start request (nothing is kept
 * in the Agora console): Agora's speech recognition, Claude with our key as the model, and the Murf voice.
 *
 * With a public address set, the agent is also given the tools (McpController) and the conversation's ID.
 * Conversations are kept in memory: restarting the backend forgets them, and Agora's idle timeout clears the agents.
 */
@Service
public class VoiceAgent {

    private static final Logger log = LoggerFactory.getLogger(VoiceAgent.class);
    static final int AGENT_UID = 111;
    static final int PERSON_UID = 100;
    static final int TOKEN_SECONDS = 3600;

    /** What the browser needs to join the channel and talk. */
    public record Joined(String sessionKey, String appId, String channel, int uid, String token, int agentUid) {
    }

    public record Line(String speaker, String text) {
    }

    /** Refused in words the page can show. */
    public static class Refusal extends RuntimeException {
        public Refusal(String message) {
            super(message);
        }
    }

    private final Map<String, String> agents = new ConcurrentHashMap<>();   // session key -> Agora's agent id
    private final RestClient http;
    private final String prompt;
    private final String bankName;
    private final String appId;
    private final String appCertificate;
    private final String customerId;
    private final String llmKey;
    private final String llmUrl;
    private final String llmModel;
    private final int llmMaxTokens;
    private final String murfKey;
    private final String murfVoice;
    private final String murfLocale;
    private final String asrVendor;
    private final String asrLanguage;
    private final int idleSeconds;
    private final Sessions sessions;
    private final AgntidGateway gateway;
    private final String toolsUrl;
    private final String mcpToken;

    public VoiceAgent(Sessions sessions, AgntidGateway gateway,
                      @Value("classpath:agent/prompt.md") Resource prompt,
                      @Value("${app.agent.bank-name}") String bankName,
                      @Value("${app.agent.agora.base-url}") String baseUrl,
                      @Value("${app.agent.agora.app-id:}") String appId,
                      @Value("${app.agent.agora.app-certificate:}") String appCertificate,
                      @Value("${app.agent.agora.customer-id:}") String customerId,
                      @Value("${app.agent.agora.customer-secret:}") String customerSecret,
                      @Value("${app.agent.llm.api-key:}") String llmKey,
                      @Value("${app.agent.llm.url:}") String llmUrl,
                      @Value("${app.agent.llm.upstream}") String llmUpstream,
                      @Value("${app.agent.llm.model}") String llmModel,
                      @Value("${app.agent.llm.max-tokens}") int llmMaxTokens,
                      @Value("${app.agent.murf.api-key:}") String murfKey,
                      @Value("${app.agent.murf.voice}") String murfVoice,
                      @Value("${app.agent.murf.locale}") String murfLocale,
                      @Value("${app.agent.asr.vendor}") String asrVendor,
                      @Value("${app.agent.asr.language}") String asrLanguage,
                      @Value("${app.agent.public-base-url:}") String publicBaseUrl,
                      @Value("${app.agent.idle-seconds}") int idleSeconds,
                      @Value("${app.agent.tools-url:}") String toolsUrl,
                      @Value("${app.agent.mcp-token:}") String mcpToken) throws IOException {
        this.sessions = sessions;
        this.gateway = gateway;
        this.mcpToken = mcpToken == null ? "" : mcpToken.strip();
        this.toolsUrl = toolsAddress(toolsUrl, publicBaseUrl);
        this.prompt = prompt.getContentAsString(StandardCharsets.UTF_8);
        this.bankName = bankName.strip();
        this.appId = appId.strip();
        this.appCertificate = appCertificate.strip();
        this.customerId = customerId.strip();
        this.llmKey = llmKey.strip();
        this.llmUrl = modelAddress(llmUrl, publicBaseUrl, llmUpstream);
        this.llmModel = llmModel;
        this.llmMaxTokens = llmMaxTokens;
        this.murfKey = murfKey.strip();
        this.murfVoice = murfVoice;
        this.murfLocale = murfLocale;
        this.asrVendor = asrVendor;
        this.asrLanguage = asrLanguage;
        this.idleSeconds = idleSeconds;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(5000);
        factory.setReadTimeout(20000);
        this.http = RestClient.builder().requestFactory(factory).baseUrl(baseUrl + "/projects/" + this.appId)
                .defaultHeaders(h -> h.setBasicAuth(this.customerId, customerSecret.strip())).build();
    }

    /** Where Agora sends each turn: the address given; else our own relay behind the public address; else Claude itself. */
    static String modelAddress(String given, String publicBaseUrl, String upstream) {
        String set = given == null ? "" : given.strip();
        if (!set.isEmpty()) return set;
        String base = publicBaseUrl == null ? "" : publicBaseUrl.strip().replaceAll("/+$", "");
        return base.startsWith("https://") ? base + LlmRelay.PATH : upstream;
    }

    /** Where Agora reaches the tools: the address given (an access proxy in front of them); else our own, behind the public address; else none. */
    static String toolsAddress(String given, String publicBaseUrl) {
        String set = given == null ? "" : given.strip();
        if (set.startsWith("https://")) return set;
        String base = publicBaseUrl == null ? "" : publicBaseUrl.strip().replaceAll("/+$", "");
        return base.startsWith("https://") ? base + McpController.PATH : "";
    }

    /** Whether a conversation starts with the tools: they need a public address and their token. */
    public boolean toolsConnected() {
        return !toolsUrl.isEmpty() && !mcpToken.isEmpty();
    }

    /** What is not set up, in words for the screen; empty when the voice can start. Never a key's value. */
    public List<String> missing() {
        List<String> out = new ArrayList<>();
        if (appId.isEmpty() || appCertificate.isEmpty() || customerId.isEmpty()) out.add("the Agora keys (AGORA_APP_ID, AGORA_APP_CERTIFICATE, AGORA_CUSTOMER_ID, AGORA_CUSTOMER_SECRET)");
        if (llmKey.isEmpty()) out.add("the model key (LLM_API_KEY)");
        if (murfKey.isEmpty()) out.add("the Murf key (MURF_API_KEY)");
        return out;
    }

    /** Starts a conversation: a new agent in a new channel, and what the browser joins it with. */
    public Joined start() {
        List<String> missing = missing();
        if (!missing.isEmpty()) throw new Refusal("The voice is not set up yet. Missing: " + String.join("; ", missing) + ".");
        String key = UUID.randomUUID().toString().replace("-", "");
        String channel = "aid-" + key.substring(0, 16);
        JsonNode answer;
        try {
            answer = http.post().uri("/join").contentType(MediaType.APPLICATION_JSON).body(body(channel, sessions.open(key))).retrieve().body(JsonNode.class);
        } catch (RestClientResponseException e) {
            // Agora's own words say what it refused (a bad voice, a key); they hold none of our secrets
            log.warn("Agora refused to start the agent: {} {}", e.getStatusCode(), e.getResponseBodyAsString());
            sessions.close(key);
            throw new Refusal("Agora did not start the agent (" + e.getStatusCode().value() + "): " + reason(e.getResponseBodyAsString()));
        } catch (RuntimeException e) {
            log.warn("Agora could not be reached to start the agent", e);
            sessions.close(key);
            throw new Refusal("Agora could not be reached. Check the internet connection and try again.");
        }
        String agentId = answer == null ? "" : answer.path("agent_id").asText("");
        if (agentId.isEmpty()) {
            sessions.close(key);
            throw new Refusal("Agora answered without an agent. Try again.");
        }
        agents.put(key, agentId);
        log.info("Conversation started: channel {}, agent {}", channel, agentId);
        return new Joined(key, appId, channel, PERSON_UID, token(channel, PERSON_UID), AGENT_UID);
    }

    /** Takes the agent out of the channel. Safe to call twice, or for a conversation that never was. */
    public void stop(String sessionKey) {
        Sessions.Session open = sessions.find(sessionKey);
        if (open != null) gateway.close(open);
        sessions.close(sessionKey);
        String id = agents.remove(sessionKey);
        if (id == null) return;
        try {
            http.post().uri("/agents/{id}/leave", id).contentType(MediaType.APPLICATION_JSON).body(Map.of()).retrieve().toBodilessEntity();
        } catch (RuntimeException e) {
            // already gone (it leaves by itself when the person does): nothing to stop
            log.info("Agent {} was not stopped: {}", id, e.getMessage());
        }
    }

    /** What was said so far, from Agora, while the agent is in the channel. Null when there is no such conversation. */
    public List<Line> transcript(String sessionKey) {
        String id = agents.get(sessionKey);
        if (id == null) return null;
        List<Line> out = new ArrayList<>();
        JsonNode history;
        try {
            history = http.get().uri("/agents/{id}/history", id).retrieve().body(JsonNode.class);
        } catch (RuntimeException e) {
            return out;                                   // not started yet, or just ended: nothing to show
        }
        if (history == null) return out;
        for (JsonNode c : history.path("contents")) {
            String role = c.path("role").asText("");
            String text = c.path("content").asText("").strip();
            if (!"user".equals(role) && !"assistant".equals(role)) continue;
            if (text.isEmpty() || text.startsWith("[{") || text.startsWith("{\"")) continue;
            out.add(new Line("user".equals(role) ? "YOU" : "AGENT", text));
        }
        return out;
    }

    /** The start request: the whole agent. Package-private so a test can read it without reaching Agora. */
    Map<String, Object> body(String channel, Sessions.Session session) {
        boolean tools = toolsConnected();
        String first = session.bank.customer.split("\\s+")[0];
        String text = prompt.replace("{{bank_name}}", bankName).replace("{{customer_name}}", session.bank.customer).replace("{{session_id}}", session.key);
        if (!tools) text += "\n\nTOOLS ARE NOT CONNECTED\nRight now you have no tools at all. Say you cannot look anything up or change anything just now.";
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("model", llmModel);
        params.put("max_tokens", llmMaxTokens);           // required by Agora's Claude format

        Map<String, Object> llm = new LinkedHashMap<>();
        llm.put("url", llmUrl);
        llm.put("api_key", llmKey);
        llm.put("style", "anthropic");
        llm.put("headers", "{\"anthropic-version\":\"2023-06-01\"}");   // a JSON string, as Agora wants it
        llm.put("params", params);
        llm.put("system_messages", List.of(Map.of("role", "system", "content", text)));
        llm.put("greeting_message", "Hello " + first + ", welcome to " + bankName + ". I'm your voice assistant. How can I help you today?");
        llm.put("failure_message", "Sorry, one moment please.");
        llm.put("max_history", 32);
        if (tools) {
            Map<String, Object> server = new LinkedHashMap<>();
            server.put("name", "horizonbank");
            server.put("endpoint", toolsUrl);
            server.put("transport", "streamable_http");
            server.put("headers", Map.of("Authorization", "Bearer " + mcpToken));
            server.put("timeout_ms", 10000);     // 25000 was not honoured: Agora gave up on a 5.7 s call
            llm.put("mcp_servers", List.of(server));
        }

        Map<String, Object> murf = new LinkedHashMap<>();
        murf.put("api_key", murfKey);
        murf.put("base_url", "wss://global.api.murf.ai/v1/speech/stream-input");
        murf.put("voiceId", murfVoice);
        murf.put("locale", murfLocale);
        murf.put("model", "FALCON");
        murf.put("sample_rate", 24000);

        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("channel", channel);
        properties.put("token", token(channel, AGENT_UID));
        properties.put("agent_rtc_uid", String.valueOf(AGENT_UID));
        properties.put("remote_rtc_uids", List.of(String.valueOf(PERSON_UID)));
        properties.put("idle_timeout", idleSeconds);
        properties.put("asr", Map.of("vendor", asrVendor, "language", asrLanguage));
        properties.put("llm", llm);
        properties.put("tts", Map.of("vendor", "murf", "params", murf));
        if (tools) properties.put("advanced_features", Map.of("enable_tools", true));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", channel + "-" + System.currentTimeMillis() / 1000);
        body.put("properties", properties);
        return body;
    }

    private String token(String channel, int uid) {
        return new RtcTokenBuilder2().buildTokenWithUid(appId, appCertificate, channel, uid,
                RtcTokenBuilder2.Role.ROLE_PUBLISHER, TOKEN_SECONDS, TOKEN_SECONDS);
    }

    /** Agora's reason from its error body, cut short; the body is Agora's, so it carries nothing of ours. */
    private static String reason(String body) {
        String s = body == null ? "" : body.replaceAll("\\s+", " ").strip();
        return s.isEmpty() ? "no reason given." : s.length() > 240 ? s.substring(0, 240) + "…" : s;
    }
}
