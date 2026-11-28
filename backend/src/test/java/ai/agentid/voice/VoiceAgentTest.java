package ai.agentid.voice;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class VoiceAgentTest {

    private static VoiceAgent agent(String llmUrl, String publicBase) throws Exception {
        return new VoiceAgent(new Sessions(), new AgntidGateway(new ObjectMapper(), "", "a", "p_"), new ClassPathResource("agent/prompt.md"), "Horizon Bank", "https://agora.invalid",
                "0123456789abcdef0123456789abcdef", "fedcba9876543210fedcba9876543210", "customer", "secret",
                "model-key", llmUrl, "https://api.anthropic.com/v1/messages", "claude-sonnet-5-5", 600,
                "murf-key", "hi-IN-poonam", "en-IN", "ares", "en-IN", publicBase, 120, "", "tools-token");
    }

    @Test
    void withNoPublicAddressTheAgentIsStartedWithoutTools() throws Exception {
        Map<String, Object> body = agent("", "").body("aid-test", new Sessions().open("ss-test"));
        JsonNode properties = new ObjectMapper().valueToTree(body).path("properties");

        assertThat(properties.path("llm").has("mcp_servers")).isFalse();
        assertThat(properties.has("advanced_features")).isFalse();
        assertThat(properties.path("llm").path("style").asText()).isEqualTo("anthropic");
        assertThat(properties.path("tts").path("vendor").asText()).isEqualTo("murf");
        assertThat(properties.path("remote_rtc_uids").get(0).asText()).isEqualTo("100");
    }

    @Test
    void thePromptAndGreetingNameTheBankAndLeaveNoPlaceholder() throws Exception {
        JsonNode llm = new ObjectMapper().valueToTree(agent("", "").body("aid-test", new Sessions().open("ss-test"))).path("properties").path("llm");
        String prompt = llm.path("system_messages").get(0).path("content").asText();

        assertThat(prompt).contains("Horizon Bank").doesNotContain("{{");
        assertThat(llm.path("greeting_message").asText()).contains("Horizon Bank");
    }

    @Test
    void withAPublicAddressTheAgentGetsTheToolsItsTokenAndTheSessionId() throws Exception {
        JsonNode properties = new ObjectMapper().valueToTree(agent("", "https://pub.example").body("aid-test", new Sessions().open("ss-test"))).path("properties");
        JsonNode server = properties.path("llm").path("mcp_servers").get(0);

        assertThat(server.path("endpoint").asText()).isEqualTo("https://pub.example/agent/mcp");
        assertThat(server.path("headers").path("Authorization").asText()).isEqualTo("Bearer tools-token");
        assertThat(properties.path("advanced_features").path("enable_tools").asBoolean()).isTrue();
        assertThat(properties.path("llm").path("system_messages").get(0).path("content").asText()).contains("ss-test").doesNotContain("NOT CONNECTED");
    }

    @Test
    void aProxyAddressGivenForTheToolsWinsOverOurOwn() {
        assertThat(VoiceAgent.toolsAddress("https://proxy.example/mcp", "https://pub.example")).isEqualTo("https://proxy.example/mcp");
        assertThat(VoiceAgent.toolsAddress("", "https://pub.example/")).isEqualTo("https://pub.example/agent/mcp");
        assertThat(VoiceAgent.toolsAddress("", "")).isEmpty();
    }

    @Test
    void theModelAddressIsTheGivenOneThenOurRelayThenClaude() {
        String claude = "https://api.anthropic.com/v1/messages";
        assertThat(VoiceAgent.modelAddress("https://x.example/llm", "https://pub.example", claude)).isEqualTo("https://x.example/llm");
        assertThat(VoiceAgent.modelAddress("", "https://pub.example/", claude)).isEqualTo("https://pub.example/agent/llm");
        assertThat(VoiceAgent.modelAddress("", "", claude)).isEqualTo(claude);
        assertThat(VoiceAgent.modelAddress(" ", "http://not-https.example", claude)).isEqualTo(claude);
    }

    @Test
    void nothingIsMissingWithAllKeysAndEachMissingKeyIsNamed() throws Exception {
        assertThat(agent("", "").missing()).isEmpty();
        VoiceAgent bare = new VoiceAgent(new Sessions(), new AgntidGateway(new ObjectMapper(), "", "a", "p_"), new ClassPathResource("agent/prompt.md"), "Horizon Bank", "https://agora.invalid",
                "", "", "", "", "", "", "https://api.anthropic.com/v1/messages", "m", 600, "", "v", "en-IN", "ares", "en-IN", "", 120, "", "");
        assertThat(String.join(" ", bare.missing())).contains("AGORA_APP_ID", "LLM_API_KEY", "MURF_API_KEY");
    }

    @Test
    void anUnknownConversationHasNoTranscriptAndStoppingItIsHarmless() throws Exception {
        VoiceAgent a = agent("", "");
        assertThat(a.transcript("nobody")).isNull();
        a.stop("nobody");
    }

    @Test
    void anEmptyTurnIsFilledBeforeClaudeSeesIt() throws Exception {
        JsonNode body = new ObjectMapper().readTree("""
                {"messages":[{"role":"user","content":"hello"},{"role":"user","content":""},
                 {"role":"assistant","content":[{"type":"text","text":" "}]}]}""");

        assertThat(LlmRelay.mend(body)).isEqualTo(2);
        assertThat(body.path("messages").get(0).path("content").asText()).isEqualTo("hello");
        assertThat(body.path("messages").get(1).path("content").asText()).isEqualTo(LlmRelay.UNHEARD);
        assertThat(body.path("messages").get(2).path("content").asText()).isEqualTo(LlmRelay.SILENT);
    }
}
