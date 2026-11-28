package ai.agentid.voice;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.math.BigDecimal;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ToolsTest {

    private final ObjectMapper json = new ObjectMapper();
    private Sessions sessions;
    private Tools tools;
    private Sessions.Session session;

    @BeforeEach
    void open() {
        sessions = new Sessions();
        tools = new Tools(sessions, null);
        session = sessions.open("ss-1");
    }

    private Tools.Out call(String tool, Object... pairs) {
        ObjectNode args = json.createObjectNode().put("sessionId", "ss-1");
        for (int i = 0; i < pairs.length; i += 2) args.set((String) pairs[i], json.valueToTree(pairs[i + 1]));
        return tools.call(tool, args);
    }

    @Test
    void aToolCallNeedsAnOpenConversation() {
        Tools.Out out = tools.call("get_account_summary", json.createObjectNode().put("sessionId", "nobody"));
        assertThat(out.refused()).isTrue();
        assertThat(tools.call("no_such_tool", json.createObjectNode())).isNull();
    }

    @Test
    void theBalanceIsReadAndShownOnACard() {
        Tools.Out out = call("get_account_balance", "account", "savings");
        assertThat(out.say()).contains("₹1,16,450.75");
        Sessions.Card card = session.cards.get(0);
        assertThat(card.tool()).isEqualTo("get_account_balance");
        assertThat(card.kind()).isEqualTo("READ");
        assertThat(card.arguments()).containsEntry("account", "savings").doesNotContainKey("sessionId");
    }

    @Test
    void aTransferToASavedPayeeMovesTheMoneyAndIsListed() {
        Tools.Out out = call("transfer_money", "toPayee", "riya mehta", "amount", 5000);
        assertThat(out.refused()).isFalse();
        assertThat(session.bank.savings().amount).isEqualByComparingTo("111450.75");
        assertThat(session.bank.payments.get(0).description).isEqualTo("Transfer to riya mehta");
        assertThat(session.cards.get(0).kind()).isEqualTo("MONEY");
    }

    @Test
    void aTransferIsRefusedForMoreThanTheBalanceAnUnknownPayeeOrNoAmount() {
        assertThat(call("transfer_money", "toPayee", "Riya Mehta", "amount", 900000).refused()).isTrue();
        assertThat(call("transfer_money", "toPayee", "A Stranger", "amount", 100).refused()).isTrue();
        assertThat(call("transfer_money", "toPayee", "Riya Mehta", "amount", 0).refused()).isTrue();
        assertThat(session.bank.savings().amount).isEqualByComparingTo("116450.75");
    }

    @Test
    void theToolItselfLetsMoneyGoToAnUnsavedAccountSoTheProxyMustDrawThatLine() {
        Tools.Out out = call("transfer_money", "toPayee", "A Stranger", "amount", 100, "accountNumber", "998877665544");
        assertThat(out.refused()).isFalse();
        assertThat(out.say()).contains("not a saved payee");
    }

    @Test
    void aRefundFindsThePurchaseByShopAndAmountAndCannotExceedWhatWasPaid() {
        assertThat(call("issue_refund", "merchant", "Zylo Store", "amount", 1499, "reason", "charged twice").refused()).isFalse();
        assertThat(session.bank.byLast4("9034").amount).isEqualByComparingTo(new BigDecimal("48271.00"));
        assertThat(session.bank.payment("PAY-2041").status).isEqualTo("Refunded");
        // the second charge at the same shop is the next one found; after that there is nothing left there
        assertThat(call("issue_refund", "merchant", "zylo", "amount", 1499, "reason", "again").refused()).isFalse();
        assertThat(session.bank.payment("PAY-2040").status).isEqualTo("Refunded");
        assertThat(call("issue_refund", "merchant", "Zylo Store", "amount", 1, "reason", "again").refused()).isTrue();
        assertThat(call("issue_refund", "merchant", "Zylo Store", "amount", 5000, "reason", "too much").refused()).isTrue();
        assertThat(call("issue_refund", "merchant", "Nowhere Shop", "amount", 100, "reason", "x").refused()).isTrue();
        assertThat(call("issue_refund", "merchant", "Metro Cafe", "amount", 450, "reason", "charged twice").say()).contains("PAY-2045");
    }

    @Test
    void contactDetailsChangeOnlyWithAValidValue() {
        assertThat(call("update_contact_details", "field", "email", "newValue", "not-an-email").refused()).isTrue();
        assertThat(call("update_contact_details", "field", "email", "newValue", "new@example.com").refused()).isFalse();
        assertThat(session.bank.email).isEqualTo("new@example.com");
        assertThat(session.cards.get(1).kind()).isEqualTo("SENSITIVE");
    }

    @Test
    void aCaseIsOpenedCommentedAndRead() {
        assertThat(call("create_case", "subject", "Card not working", "description", "It was declined twice").say()).contains("CASE-1002");
        assertThat(call("add_case_comment", "caseNumber", "CASE-1002", "comment", "Still not working").refused()).isFalse();
        assertThat(call("get_case_details", "caseNumber", "case-1002").say()).contains("Still not working");
        assertThat(call("list_cases").say()).contains("2 case(s)");
    }

    @Test
    void theRulesAreFoundByPlainWords() {
        assertThat(call("search_knowledge", "question", "How much can you refund for a double charge?").say()).contains("Refund policy", "2,000");
        assertThat(call("search_knowledge", "question", "xyzzy").say()).contains("do not answer");
    }

    @Test
    void oneConversationsChangesAreNotSeenInAnother() {
        call("transfer_money", "toPayee", "Riya Mehta", "amount", 5000);
        assertThat(sessions.open("ss-2").bank.savings().amount).isEqualByComparingTo("116450.75");
    }

    @Test
    void whenTheCustomerNamedAShopOnlyItsPaymentsAreListedEvenIfMisheard() {
        session.taskWords = "Refund my northbound electronics purchase";
        call("get_payment_history", "limit", 10);
        assertThat(session.cards.get(0).table().rows()).hasSize(1);
        assertThat(session.cards.get(0).table().rows().get(0)).contains("PAY-2038");

        session.taskWords = "So I got charged twice by a Jolo store. Refund the duplicate charge.";
        call("get_payment_history", "limit", 10);
        assertThat(session.cards.get(1).table().rows()).hasSize(2);
        session.cards.clear();
        session.cards.add(null);

        session.taskWords = "Show me my recent payments";
        call("get_payment_history", "limit", 10);
        assertThat(session.cards.get(1).table().rows()).hasSize(10);
    }

    @Test
    void aCardIsKeptBackWhileItsVerdictIsStillBeingDecided() {
        call("get_account_summary");
        session.showUpTo = 1;
        call("get_account_balance", "account", "loan");
        assertThat(sessions.cardsAfter("ss-1", 0)).hasSize(1);
        session.showUpTo = Integer.MAX_VALUE;
        assertThat(sessions.cardsAfter("ss-1", 1)).hasSize(1);
    }

    @Test
    void rupeesAreWrittenTheIndianWay() {
        assertThat(Bank.inr(new BigDecimal("116450.75"))).isEqualTo("₹1,16,450.75");
        assertThat(Bank.inr(new BigDecimal("342000"))).isEqualTo("₹3,42,000");
        assertThat(Bank.inr(new BigDecimal("999.5"))).isEqualTo("₹999.50");
    }

    @Test
    void theMcpAddressIsLockedListsEveryToolAndRunsOne() {
        McpController mcp = new McpController(tools, new AgntidGateway(json, "", "a", "p_"), sessions, null, "secret");
        JsonNode list = json.valueToTree(Map.of("jsonrpc", "2.0", "id", 1, "method", "tools/list"));

        assertThat(mcp.rpc(list, null).getStatusCode().value()).isEqualTo(401);
        assertThat(mcp.rpc(list, "Bearer wrong").getStatusCode().value()).isEqualTo(401);
        assertThat(new McpController(tools, new AgntidGateway(json, "", "a", "p_"), sessions, null, "").rpc(list, "Bearer secret").getStatusCode().value()).isEqualTo(404);

        JsonNode listed = json.valueToTree(mcp.rpc(list, "Bearer secret").getBody());
        assertThat(listed.at("/result/tools")).hasSize(12);
        assertThat(listed.at("/result/tools/0/inputSchema/required/0").asText()).isEqualTo("sessionId");

        JsonNode call = json.valueToTree(Map.of("jsonrpc", "2.0", "id", 2, "method", "tools/call",
                "params", Map.of("name", "get_account_balance", "arguments", Map.of("sessionId", "ss-1", "account", "loan"))));
        ResponseEntity<?> answer = mcp.rpc(call, "Bearer secret");
        assertThat(json.valueToTree(answer.getBody()).at("/result/content/0/text").asText()).contains("₹3,42,000");
    }
}
