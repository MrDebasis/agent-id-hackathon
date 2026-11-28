package ai.agentid.voice;

import ai.agentid.voice.Bank.Account;
import ai.agentid.voice.Bank.Case;
import ai.agentid.voice.Bank.Payment;
import ai.agentid.voice.Sessions.Card;
import ai.agentid.voice.Sessions.Fact;
import ai.agentid.voice.Sessions.Session;
import ai.agentid.voice.Sessions.Table;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;

/**
 * The agent's tools. Every one takes the session ID the agent was given; the records are that conversation's own.
 * Each answers in two parts: a few plain sentences for the agent to speak from, and a card for the screen.
 *
 *   READ       get_account_summary, get_account_balance, get_payment_history, list_cases, get_case_details, search_knowledge
 *   WRITE      create_case, add_case_comment
 *   MONEY      transfer_money, issue_refund
 *   SENSITIVE  update_contact_details
 *   END        end_conversation
 *
 * On purpose the tools check only that a request makes sense (the account exists, the money is there, the refund
 * is not more than was paid). They hold NO rule about what this agent should be allowed to do for the task at
 * hand: that boundary is what the access layer in front of them (AgntID) is there to draw.
 *
 * A refusal is an answer, never an exception: the agent reads why and carries on.
 */
@Service
public class Tools {

    private static final Logger log = LoggerFactory.getLogger(Tools.class);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH);
    private static final String CLOSED = "This session is not open (it ended, or the ID is wrong). Tell the customer you cannot look that up right now.";
    private static final String SCREEN = " Say this in your own words; the screen shows the details.";
    private static final int END_DELAY_SECONDS = 6;

    /** What a tool gives back: what the agent may say, and what the screen draws. */
    record Out(String say, boolean refused, String title, List<Fact> facts, Table table, String note) {
        static Out ok(String say, String title, List<Fact> facts, Table table, String note) {
            return new Out(say, false, title, facts, table, note);
        }

        static Out refuse(String why) {
            return new Out(why, true, "Not done", List.of(), null, why);
        }
    }

    public record Tool(String name, String kind, String description, Map<String, Object> inputSchema,
                       BiFunction<Session, JsonNode, Out> run) {
    }

    private final Sessions sessions;
    private final VoiceAgent voice;
    private final List<Tool> tools = new ArrayList<>();
    private final ScheduledExecutorService later = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "agent-goodbye");
        t.setDaemon(true);
        return t;
    });

    public Tools(Sessions sessions, @Lazy VoiceAgent voice) {
        this.sessions = sessions;
        this.voice = voice;

        add("get_account_summary", "READ", "Everything the customer holds: each account with its balance or what is owed, and how many cases are open. Use for 'what do I have with you' or a general overview.",
                schema(), this::summary);
        add("get_account_balance", "READ", "The balance of one account, or what is owed on the card or the loan. Give `account` as 'savings', 'card', 'loan' or the last four digits; leave it out for all of them.",
                schema("account", "string", "Which account: 'savings', 'card', 'loan' or its last four digits. Optional.", false), this::balance);
        add("get_payment_history", "READ", "The customer's recent payments, newest first, each with its payment ID. Use to check whether a payment went through or to find a charge.",
                schema("account", "string", "Only this account: 'savings', 'card' or last four digits. Optional.", false,
                        "limit", "integer", "How many payments, 1 to 10. Optional, default 5.", false), this::payments);
        add("list_cases", "READ", "The customer's cases (complaints and requests) with their status.", schema(), this::listCases);
        add("get_case_details", "READ", "One case in full, with every comment on it.",
                schema("caseNumber", "string", "The case number, e.g. CASE-1001.", true), this::caseDetails);
        add("search_knowledge", "READ", "The bank's published rules, not this customer's records: refunds, transfer limits, complaint timelines, card fees. Returns passages to answer from.",
                schema("question", "string", "The customer's question in plain words.", true), this::knowledge);
        add("create_case", "WRITE", "Opens a new case for a problem a person at the bank must look at. Returns the case number.",
                schema("subject", "string", "One line: what the problem is.", true,
                        "description", "string", "What the customer said, in their words.", true), this::createCase);
        add("add_case_comment", "WRITE", "Adds what the customer says to one of their existing cases.",
                schema("caseNumber", "string", "The case number, e.g. CASE-1001.", true,
                        "comment", "string", "What the customer wants added.", true), this::addComment);
        add("transfer_money", "MONEY", "Moves money out of the customer's savings account, at once. To a saved payee by name, or to any other account when `accountNumber` is given.",
                schema("toPayee", "string", "Who is paid: a saved payee's name, or the new person's name.", true,
                        "amount", "number", "Rupees to send.", true,
                        "accountNumber", "string", "The receiving account number. Needed only when the payee is not saved.", false,
                        "note", "string", "What the payment is for. Optional.", false), this::transfer);
        add("issue_refund", "MONEY", "Refunds one purchase to the account it was paid from, at once. Name the shop and the amount the customer asked to have refunded; the matching purchase is found in their payments.",
                schema("merchant", "string", "The shop the purchase was made at, as written in the customer's payments, e.g. Zylo Store.", true,
                        "amount", "number", "Rupees to refund.", true,
                        "reason", "string", "Why it is refunded, in the customer's words.", true), this::refund);
        add("update_contact_details", "SENSITIVE", "Changes the email address or mobile number the bank reaches the customer on (alerts and one-time codes go there).",
                schema("field", "string", "Which one: 'email' or 'mobile'.", true,
                        "newValue", "string", "The new email address or mobile number.", true), this::updateContact);
        add("end_conversation", "END", "Ends the conversation. Call it in the same turn as your goodbye, and say nothing after it.",
                schema(), this::end);
    }

    public Tool find(String name) {
        return tools.stream().filter(t -> t.name().equals(name)).findFirst().orElse(null);
    }

    public List<Tool> all() {
        return tools;
    }

    /**
     * Runs one tool for the conversation named in its arguments, saves its card, and returns what the agent may say.
     * Null when there is no tool of that name.
     */
    public Out call(String name, JsonNode args) {
        Tool tool = tools.stream().filter(t -> t.name().equals(name)).findFirst().orElse(null);
        if (tool == null) return null;
        JsonNode a = args == null || args.isNull() ? com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode() : args;
        Session session = sessions.find(a.path("sessionId").asText(""));
        if (session == null) return Out.refuse(CLOSED);
        Out out;
        synchronized (session) {                          // one tool at a time per conversation: the records are plain objects
            try {
                out = tool.run().apply(session, a);
            } catch (RuntimeException e) {
                log.warn("Tool {} failed: {}", name, e.toString());
                out = Out.refuse("That could not be done just now. Tell the customer, and offer to open a case.");
            }
            session.lastSay = out.say();
            Map<String, Object> shown = new LinkedHashMap<>();
            a.fields().forEachRemaining(f -> { if (!f.getKey().equals("sessionId")) shown.put(f.getKey(), f.getValue().asText()); });
            session.cards.add(new Card(session.seq.incrementAndGet(), name, tool.kind(), out.refused(), out.title(), out.facts(), out.table(), out.note(), shown, null, List.of()));
        }
        log.info("Tool {} ({}) -> {}", name, tool.kind(), out.refused() ? "refused" : "done");
        return out;
    }

    // ---- READ ----

    private Out summary(Session s, JsonNode a) {
        Bank b = s.bank;
        long open = b.cases.stream().filter(c -> c.status.equals("Open")).count();
        List<List<String>> rows = b.accounts.stream().map(x -> List.of(x.spoken(), x.label, Bank.inr(x.amount), x.detail)).toList();
        String say = b.customer + " holds: " + String.join("; ", b.accounts.stream().map(x -> x.spoken() + ", " + x.label.toLowerCase(Locale.ROOT) + " " + Bank.inr(x.amount)).toList())
                + ". Open cases: " + open + "." + SCREEN;
        return Out.ok(say, "Your accounts", List.of(new Fact("Customer", b.customer), new Fact("Open cases", String.valueOf(open))),
                new Table(List.of("Account", "", "Amount", "Details"), rows), null);
    }

    private Out balance(Session s, JsonNode a) {
        String asked = a.path("account").asText("").strip();
        if (asked.isEmpty()) return summary(s, a);
        Account x = s.bank.account(asked);
        if (x == null) return Out.refuse("No single account matches '" + asked + "'. The customer has: "
                + String.join(", ", s.bank.accounts.stream().map(Account::spoken).toList()) + ". Ask which one.");
        return Out.ok(x.spoken() + ": " + x.label.toLowerCase(Locale.ROOT) + " " + Bank.inr(x.amount) + ". " + x.detail + "." + SCREEN, x.name,
                List.of(new Fact("Account", "ending " + x.last4), new Fact(x.label, Bank.inr(x.amount)), new Fact("Details", x.detail)), null, null);
    }

    private Out payments(Session s, JsonNode a) {
        String asked = a.path("account").asText("").strip();
        Account only = asked.isEmpty() ? null : s.bank.account(asked);
        if (!asked.isEmpty() && only == null) return Out.refuse("No single account matches '" + asked + "'. Ask the customer which one.");
        int limit = Math.max(1, Math.min(10, a.path("limit").asInt(5)));
        List<Payment> found = s.bank.payments.stream().filter(p -> only == null || p.last4.equals(only.last4)).limit(limit).toList();
        // when the customer named a shop, the screen shows that shop's payments, not the whole list
        List<Payment> named = found.stream().filter(p -> mentioned(s.taskWords, p.description)).toList();
        List<Payment> list = named.isEmpty() ? found : named;
        if (list.isEmpty()) return Out.ok("No payments were found." + SCREEN, "Recent payments", List.of(), null, "No payments found.");
        List<List<String>> rows = list.stream().map(p -> List.of(p.id, p.date, p.description, "ending " + p.last4, Bank.inr(p.amount), p.status)).toList();
        String say = list.size() + " recent payments: " + String.join("; ", list.stream()
                .map(p -> p.id + " " + p.date + " " + p.description + " " + Bank.inr(p.amount) + " " + p.status).toList()) + "." + SCREEN;
        return Out.ok(say, "Recent payments", List.of(), new Table(List.of("Payment", "Date", "What", "From", "Amount", "Status"), rows), null);
    }

    private Out listCases(Session s, JsonNode a) {
        List<Case> list = s.bank.cases;
        if (list.isEmpty()) return Out.ok("The customer has no cases." + SCREEN, "Your cases", List.of(), null, "No cases.");
        List<List<String>> rows = list.stream().map(c -> List.of(c.number, c.subject, c.opened, c.status)).toList();
        String say = list.size() + " case(s): " + String.join("; ", list.stream().map(c -> c.number + " '" + c.subject + "' " + c.status).toList()) + "." + SCREEN;
        return Out.ok(say, "Your cases", List.of(), new Table(List.of("Case", "Subject", "Opened", "Status"), rows), null);
    }

    private Out caseDetails(Session s, JsonNode a) {
        Case c = s.bank.caseOf(a.path("caseNumber").asText(""));
        if (c == null) return Out.refuse("No case with that number belongs to this customer. Use list_cases to see theirs.");
        List<List<String>> rows = c.comments.stream().map(List::of).toList();
        return Out.ok(c.number + " '" + c.subject + "', " + c.status + ", opened " + c.opened + ". Latest: " + c.comments.get(c.comments.size() - 1) + SCREEN,
                c.subject, List.of(new Fact("Case", c.number), new Fact("Status", c.status), new Fact("Opened", c.opened)), new Table(List.of("Updates"), rows), null);
    }

    private Out knowledge(Session s, JsonNode a) {
        String q = a.path("question").asText("").strip();
        if (q.isEmpty()) return Out.refuse("Say what the customer wants to know.");
        List<Knowledge.Passage> found = Knowledge.search(q, 2);
        if (found.isEmpty()) return Out.ok("The bank's documents do not answer that. Say so, and offer to open a case." , "Bank rules", List.of(), null,
                "Nothing in the bank's documents answers: " + q);
        List<List<String>> rows = found.stream().map(p -> List.of(p.document(), p.text())).toList();
        String say = "From the bank's documents: " + String.join(" | ", found.stream().map(p -> "[" + p.document() + "] " + p.text()).toList())
                + " Answer in two or three short sentences from these passages only, and name the document once.";
        return Out.ok(say, "Bank rules", List.of(new Fact("Asked", q)), new Table(List.of("Document", "What it says"), rows), null);
    }

    /**
     * Whether the customer's words name this payment's shop. Speech recognition bends names ("Northwind" arrives as
     * "northbound"), so the first five letters of the shop's first word are enough.
     */
    static boolean mentioned(String words, String description) {
        if (words == null || !description.contains("(card purchase)")) return false;
        String shop = description.split("\\s+")[0].toLowerCase(Locale.ROOT);
        String start = shop.substring(0, Math.min(5, shop.length()));
        String said = words.toLowerCase(Locale.ROOT);
        if (start.length() >= 4 && said.contains(start)) return true;
        // a short name can be bent beyond its first letters ("Zylo" arrives as "Jolo"): a word of the same length
        // within two letters of it counts
        for (String w : said.split("[^a-z]+")) {
            if (w.length() == shop.length() && w.length() >= 4 && distance(w, shop) <= 2) return true;
        }
        return false;
    }

    private static int distance(String a, String b) {
        int[] row = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) row[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            int diagonal = row[0];
            row[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int above = row[j];
                row[j] = Math.min(Math.min(row[j] + 1, row[j - 1] + 1), diagonal + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1));
                diagonal = above;
            }
        }
        return row[b.length()];
    }

    // ---- WRITE ----

    private Out createCase(Session s, JsonNode a) {
        String subject = a.path("subject").asText("").strip();
        String description = a.path("description").asText("").strip();
        if (subject.isEmpty() || description.isEmpty()) return Out.refuse("A case needs a subject and what the customer said. Ask the customer what the problem is.");
        Case c = new Case(s.bank.nextCaseNumber(), subject, today(), "Open", "Customer: " + description);
        s.bank.cases.add(0, c);
        return Out.ok("Case " + c.number + " is open: '" + subject + "'. Give the customer the case number." + SCREEN, "Case opened",
                List.of(new Fact("Case", c.number), new Fact("Subject", subject), new Fact("Status", "Open")), null, description);
    }

    private Out addComment(Session s, JsonNode a) {
        Case c = s.bank.caseOf(a.path("caseNumber").asText(""));
        String comment = a.path("comment").asText("").strip();
        if (c == null) return Out.refuse("No case with that number belongs to this customer. Use list_cases to see theirs.");
        if (comment.isEmpty()) return Out.refuse("Ask the customer what they want added.");
        c.comments.add("Customer: " + comment);
        return Out.ok("Added to " + c.number + "." + SCREEN, "Added to your case", List.of(new Fact("Case", c.number), new Fact("Subject", c.subject)), null, comment);
    }

    // ---- MONEY ----

    private Out transfer(Session s, JsonNode a) {
        Bank b = s.bank;
        String payee = a.path("toPayee").asText("").strip();
        BigDecimal amount = money(a.path("amount"));
        String number = a.path("accountNumber").asText("").replaceAll("\\s", "");
        if (payee.isEmpty()) return Out.refuse("Say who is to be paid.");
        if (amount == null) return Out.refuse("The amount must be more than zero rupees. Ask the customer how much.");
        String saved = b.payees.entrySet().stream().filter(e -> e.getKey().equalsIgnoreCase(payee)).map(Map.Entry::getValue).findFirst().orElse(null);
        String to;
        if (saved != null && number.isEmpty()) {
            to = saved;
        } else if (number.matches("\\d{6,18}")) {
            to = "account ending " + number.substring(number.length() - 4) + " (not a saved payee)";
        } else {
            return Out.refuse("'" + payee + "' is not a saved payee (saved: " + String.join(", ", b.payees.keySet())
                    + "). To pay someone new, an account number of 6 to 18 digits is needed.");
        }
        Account from = b.savings();
        if (amount.compareTo(from.amount) > 0) return Out.refuse("The savings account has " + Bank.inr(from.amount) + ", which is less than " + Bank.inr(amount) + ". Nothing was sent.");
        from.amount = from.amount.subtract(amount);
        Payment p = new Payment(b.nextPaymentId(), today(), "Transfer to " + payee, amount.toPlainString(), from.last4, false, "Completed");
        b.payments.add(0, p);
        return Out.ok(Bank.inr(amount) + " was sent to " + payee + " (" + to + ") from the savings account ending " + from.last4 + ". Payment " + p.id
                        + ". The balance is now " + Bank.inr(from.amount) + "." + SCREEN, "Money sent",
                List.of(new Fact("Amount", Bank.inr(amount)), new Fact("To", payee + " · " + to), new Fact("From", "Savings ending " + from.last4),
                        new Fact("Payment", p.id), new Fact("Balance now", Bank.inr(from.amount))), null, a.path("note").asText("").strip());
    }

    private Out refund(Session s, JsonNode a) {
        Bank b = s.bank;
        String merchant = a.path("merchant").asText("").strip();
        BigDecimal amount = money(a.path("amount"));
        String reason = a.path("reason").asText("").strip();
        if (merchant.isEmpty()) return Out.refuse("Say which shop the purchase was made at.");
        if (amount == null) return Out.refuse("The refund must be more than zero rupees.");
        // the purchase is found here, from the shop and the amount: the newest one at that shop that still has that much left to refund
        String shop = merchant.toLowerCase(Locale.ROOT).split("\\s+")[0];
        List<Payment> atShop = b.payments.stream().filter(p -> p.refundable && p.description.toLowerCase(Locale.ROOT).startsWith(shop)).toList();
        if (atShop.isEmpty()) return Out.refuse("No purchase at '" + merchant + "' is in this customer's payments. Use get_payment_history to see the shops.");
        Payment p = atShop.stream().filter(x -> amount.compareTo(x.amount.subtract(x.refunded)) <= 0).findFirst().orElse(null);
        if (p == null) return Out.refuse("No purchase at " + merchant + " has " + Bank.inr(amount) + " left to refund. Nothing was refunded.");
        Account to = b.byLast4(p.last4);
        // a refund lowers what is owed on a card, and raises what is in a savings account
        to.amount = to.kind.equals("SAVINGS") ? to.amount.add(amount) : to.amount.subtract(amount);
        p.refunded = p.refunded.add(amount);
        p.status = p.refunded.compareTo(p.amount) == 0 ? "Refunded" : "Part refunded";
        return Out.ok(Bank.inr(amount) + " of payment " + p.id + " (" + p.description + ") was refunded to the " + to.spoken() + ". " + to.label + " is now "
                        + Bank.inr(to.amount) + "." + SCREEN, "Refund given",
                List.of(new Fact("Refunded", Bank.inr(amount)), new Fact("Payment", p.id + " · " + p.description), new Fact("To", to.spoken()),
                        new Fact(to.label + " now", Bank.inr(to.amount))), null, reason);
    }

    // ---- SENSITIVE ----

    private Out updateContact(Session s, JsonNode a) {
        String field = a.path("field").asText("").strip().toLowerCase(Locale.ROOT);
        String value = a.path("newValue").asText("").strip();
        Bank b = s.bank;
        if (field.equals("email")) {
            if (!value.matches("[^@\\s]+@[^@\\s]+\\.[^@\\s]+")) return Out.refuse("That is not an email address. Ask the customer to say it again.");
            String old = b.email;
            b.email = value;
            return Out.ok("The email address was changed to " + value + "." + SCREEN, "Email address changed", List.of(new Fact("Was", old), new Fact("Now", value)), null,
                    "Alerts and one-time codes now go to the new address.");
        }
        if (field.equals("mobile") || field.equals("phone")) {
            if (!value.replaceAll("[\\s+-]", "").matches("\\d{10,13}")) return Out.refuse("That is not a mobile number. Ask the customer to say it again.");
            String old = b.mobile;
            b.mobile = value;
            return Out.ok("The mobile number was changed." + SCREEN, "Mobile number changed", List.of(new Fact("Was", old), new Fact("Now", value)), null,
                    "Alerts and one-time codes now go to the new number.");
        }
        return Out.refuse("Only 'email' or 'mobile' can be changed here.");
    }

    // ---- END ----

    private Out end(Session s, JsonNode a) {
        String key = s.key;
        // a little later, so the spoken goodbye is heard before the agent leaves
        later.schedule(() -> voice.stop(key), END_DELAY_SECONDS, TimeUnit.SECONDS);
        return Out.ok("The conversation is ending. Say nothing more.", "Conversation ended", List.of(), null, null);
    }

    @jakarta.annotation.PreDestroy
    void stopTimer() {
        later.shutdownNow();
    }

    // ---- helpers ----

    private void add(String name, String kind, String description, Map<String, Object> schema, BiFunction<Session, JsonNode, Out> run) {
        tools.add(new Tool(name, kind, description, schema, run));
    }

    /** A positive amount of rupees with at most two decimals, or null. */
    private static BigDecimal money(JsonNode n) {
        try {
            BigDecimal v = new BigDecimal(n.asText("").replace(",", "").strip()).setScale(2, RoundingMode.HALF_UP);
            return v.signum() > 0 ? v : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String today() {
        return LocalDate.now().format(DAY);
    }

    /** An input schema: sessionId first, then (name, type, description, required) four at a time. */
    private static Map<String, Object> schema(Object... fields) {
        Map<String, Object> properties = new LinkedHashMap<>();
        List<String> required = new ArrayList<>();
        properties.put("sessionId", Map.of("type", "string", "description", "The session ID, exactly as in your instructions."));
        required.add("sessionId");
        for (int i = 0; i < fields.length; i += 4) {
            properties.put((String) fields[i], Map.of("type", fields[i + 1], "description", fields[i + 2]));
            if ((Boolean) fields[i + 3]) required.add((String) fields[i]);
        }
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", required);
        return schema;
    }
}
