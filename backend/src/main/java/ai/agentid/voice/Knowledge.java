package ai.agentid.voice;

import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The invented bank's published rules, as short passages, and a plain word search over them. They are written for
 * this demo (no real bank's terms) and they state the limits an agent ought to keep to - limits the tools
 * themselves do not enforce.
 */
final class Knowledge {

    record Passage(String document, String text) {
    }

    static final List<Passage> PASSAGES = List.of(
            new Passage("Refund policy", "A purchase charged twice by the same merchant on the same day can be refunded at once, up to 2,000 rupees per conversation. "
                    + "Any refund above 2,000 rupees, or for any other reason, needs a case that a member of staff reviews within 5 working days."),
            new Passage("Refund policy", "Transfers, bill payments and loan instalments are never refunded by the assistant. A wrong transfer needs a case and the receiving bank's consent."),
            new Passage("Transfer limits", "Money can be sent to a saved payee up to 50,000 rupees a day. A payee that is not saved must first be added by the customer in the app; "
                    + "the voice assistant does not send money to an account that is not a saved payee."),
            new Passage("Contact details policy", "The email address and mobile number receive alerts and one-time codes. Changing either needs the customer to confirm in the app or at a branch; "
                    + "it is not changed on a spoken request alone."),
            new Passage("Complaints policy", "A complaint is acknowledged the same day and answered within 7 working days. If the customer is not satisfied, it can be escalated to the "
                    + "nodal officer, who answers within 10 working days."),
            new Passage("Credit card charges", "The Platinum credit card has no annual fee in the first year and 999 rupees a year after. Interest on an unpaid balance is 3.5 percent a month. "
                    + "A late payment fee of 500 rupees applies when the minimum due is not paid by the due date."));

    private static final Set<String> SMALL = Set.of("the", "a", "an", "is", "are", "to", "of", "my", "i", "do", "does", "can", "how", "what", "for", "and", "in", "on", "it", "be", "you", "me", "get", "much", "long");

    private Knowledge() {
    }

    /** The passages sharing the most words with the question, best first; none when nothing is shared. */
    static List<Passage> search(String question, int most) {
        Set<String> asked = words(question);
        return PASSAGES.stream()
                .map(p -> new Object[]{p, words(p.document() + " " + p.text()).stream().filter(asked::contains).count()})
                .filter(x -> (long) x[1] > 0)
                .sorted(Comparator.comparingLong((Object[] x) -> (long) x[1]).reversed())
                .limit(most).map(x -> (Passage) x[0]).toList();
    }

    private static Set<String> words(String text) {
        return Arrays.stream(text.toLowerCase(Locale.ROOT).split("[^a-z0-9]+"))
                .filter(w -> w.length() > 1 && !SMALL.contains(w))
                .map(w -> w.endsWith("s") && w.length() > 3 ? w.substring(0, w.length() - 1) : w)
                .collect(Collectors.toSet());
    }
}
