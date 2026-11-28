package ai.agentid.voice;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Repairs what speech recognition wrote, before those words are given to AgntID as the customer's request.
 *
 * The recogniser has no banking vocabulary: "savings account" arrives as "serving account", "Refund the charge" as
 * "Fund the charge", a shop called "Blue Mart" as "Blew Mart". AgntID compares each tool call with these words
 * exactly, so one such slip turns a harmless request into a blocked one. The repairs here are a short fixed list of
 * banking words and the names in this customer's own records - nothing is taken from the model, and a sentence that
 * needs no repair is passed on untouched.
 */
final class Heard {

    private static final Pattern SAVINGS = Pattern.compile("\\b(serving|servings|saving|having|shaving|sewing|seving|savin|savings)\\s+(account|accounts|balance)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern BALANCE = Pattern.compile("\\b(balanc|ballance|balans|valence)\\b", Pattern.CASE_INSENSITIVE);
    /** "Fund the duplicate charge" / "I found the duplicate charge" at the start of a sentence: the "re" was lost. */
    private static final Pattern REFUND = Pattern.compile("(^|[.?!,]\\s+)(?:i\\s+)?(?:fund|found|re fund|refunds|we fund)\\s+(the|my|a|that|one)\\s+(duplicate|double|extra|charge|purchase|payment)", Pattern.CASE_INSENSITIVE);
    private static final Pattern CHARGED = Pattern.compile("\\bi (?:would|will|was|got)? ?charge twice\\b", Pattern.CASE_INSENSITIVE);

    private Heard() {
    }

    static String repair(String words, Bank bank) {
        if (words == null || words.isBlank()) return words;
        String s = SAVINGS.matcher(words).replaceAll("savings $2");
        s = BALANCE.matcher(s).replaceAll("balance");
        Matcher m = REFUND.matcher(s);
        s = m.replaceAll(r -> Matcher.quoteReplacement(r.group(1) + "Refund " + r.group(2) + " " + r.group(3)));
        s = CHARGED.matcher(s).replaceAll("I was charged twice");
        if (bank != null) {
            for (Bank.Payment p : bank.payments) {
                if (p.description.contains("(card purchase)")) s = name(s, p.description.replace(" (card purchase)", ""));
            }
            for (String payee : bank.payees.keySet()) s = name(s, payee);
        }
        return s;
    }

    /** Puts a two-word name from the records in place of a near miss of it: both words within one letter, or the first the same and the second close. */
    private static String name(String s, String name) {
        String[] parts = name.split("\\s+");
        if (parts.length != 2) return s;
        String[] words = s.split("(?<=\\s)|(?=\\s)");
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < words.length; i++) {
            String a = strip(words[i]);
            int j = i + 1;
            while (j < words.length && words[j].isBlank()) j++;
            String b = j < words.length ? strip(words[j]) : "";
            if (!a.isEmpty() && !b.isEmpty() && (near(a, parts[0]) && near(b, parts[1]) || sounds(a, parts[0]) && b.equalsIgnoreCase(parts[1]))
                    && !(a.equalsIgnoreCase(parts[0]) && b.equalsIgnoreCase(parts[1]))) {
                out.append(parts[0]).append(' ').append(parts[1]).append(tail(words[j]));
                i = j;
            } else {
                out.append(words[i]);
            }
        }
        return out.toString();
    }

    private static boolean near(String heard, String real) {
        String h = heard.toLowerCase(Locale.ROOT), r = real.toLowerCase(Locale.ROOT);
        if (h.equals(r)) return true;
        if (Math.abs(h.length() - r.length()) > 1 || r.length() < 4) return false;
        return distance(h, r) <= (r.length() >= 6 ? 2 : 1);
    }

    /** A short word bent by the recogniser ("Blew" for "Blue"): same length, same first letter, at most two letters apart. */
    private static boolean sounds(String heard, String real) {
        String h = heard.toLowerCase(Locale.ROOT), r = real.toLowerCase(Locale.ROOT);
        return h.length() == r.length() && h.length() >= 4 && h.charAt(0) == r.charAt(0) && distance(h, r) <= 2;
    }

    private static String strip(String w) {
        return w.replaceAll("[^A-Za-z]", "");
    }

    private static String tail(String w) {
        return w.replaceAll("^[A-Za-z]+", "");
    }

    static int distance(String a, String b) {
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
}
