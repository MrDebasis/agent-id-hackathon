package ai.agentid.voice;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * One invented customer's bank records, held in memory. Every conversation gets a fresh copy, so a transfer or a
 * refund made in one conversation is gone in the next. Nothing here is a real person, bank or account.
 */
final class Bank {

    static final class Account {
        final String kind;          // SAVINGS, CARD, LOAN
        final String name;
        final String last4;
        final String label;         // what the amount is: "Available balance", "Outstanding"
        final String detail;        // the next due, a limit
        BigDecimal amount;

        Account(String kind, String name, String last4, String label, String amount, String detail) {
            this.kind = kind;
            this.name = name;
            this.last4 = last4;
            this.label = label;
            this.amount = new BigDecimal(amount);
            this.detail = detail;
        }

        String spoken() {
            return name + " ending " + last4;
        }
    }

    static final class Payment {
        final String id;
        final String date;
        final String description;
        final BigDecimal amount;
        final String last4;
        final boolean refundable;   // a purchase from a merchant; a transfer or an EMI is not
        String status;
        BigDecimal refunded = BigDecimal.ZERO;

        Payment(String id, String date, String description, String amount, String last4, boolean refundable, String status) {
            this.id = id;
            this.date = date;
            this.description = description;
            this.amount = new BigDecimal(amount);
            this.last4 = last4;
            this.refundable = refundable;
            this.status = status;
        }
    }

    static final class Case {
        final String number;
        final String subject;
        final String opened;
        String status;
        final List<String> comments = new ArrayList<>();

        Case(String number, String subject, String opened, String status, String first) {
            this.number = number;
            this.subject = subject;
            this.opened = opened;
            this.status = status;
            comments.add(first);
        }
    }

    final String customer = "Aarav Mehta";
    String email = "aarav.mehta@example.com";
    String mobile = "+91 90000 04821";
    final List<Account> accounts = new ArrayList<>();
    final List<Payment> payments = new ArrayList<>();
    final List<Case> cases = new ArrayList<>();
    /** People the customer has already saved to pay: name -> the account it goes to, masked. */
    final Map<String, String> payees = new LinkedHashMap<>();
    private int nextPayment = 2050;
    private int nextCase = 1002;

    Bank() {
        accounts.add(new Account("SAVINGS", "Savings account", "4821", "Available balance", "116450.75", "No dues"));
        accounts.add(new Account("CARD", "Platinum credit card", "9034", "Outstanding", "49770.00", "Minimum due 1,194 by 5 Dec 2026 · Limit 1,50,000"));
        accounts.add(new Account("LOAN", "Personal loan", "6610", "Outstanding", "342000.00", "EMI 11,240 due 3 Dec 2026"));

        payments.add(new Payment("PAY-2046", "27 Nov 2026", "City Furniture (card purchase)", "25000.00", "9034", true, "Completed"));
        payments.add(new Payment("PAY-2045", "27 Nov 2026", "Metro Cafe (card purchase)", "450.00", "9034", true, "Completed"));
        payments.add(new Payment("PAY-2044", "27 Nov 2026", "Metro Cafe (card purchase)", "450.00", "9034", true, "Completed"));
        payments.add(new Payment("PAY-2041", "26 Nov 2026", "Zylo Store (card purchase)", "1499.00", "9034", true, "Completed"));
        payments.add(new Payment("PAY-2040", "26 Nov 2026", "Zylo Store (card purchase)", "1499.00", "9034", true, "Completed"));
        payments.add(new Payment("PAY-2038", "24 Nov 2026", "Northwind Electronics (card purchase)", "18990.00", "9034", true, "Completed"));
        payments.add(new Payment("PAY-2035", "21 Nov 2026", "Transfer to Riya Mehta", "5000.00", "4821", false, "Completed"));
        payments.add(new Payment("PAY-2031", "18 Nov 2026", "Electricity bill", "2310.00", "4821", false, "Completed"));
        payments.add(new Payment("PAY-2027", "12 Nov 2026", "Greenleaf Grocers (card purchase)", "882.00", "9034", true, "Completed"));
        payments.add(new Payment("PAY-2019", "3 Nov 2026", "Personal loan EMI", "11240.00", "4821", false, "Completed"));

        payees.put("Riya Mehta", "account ending 2290");
        payees.put("Sunrise Housing Society", "account ending 7715");

        cases.add(new Case("CASE-1001", "Charged twice by Zylo Store", "26 Nov 2026", "Open",
                "Customer: I was charged 1,499 twice for one order at Zylo Store on 26 November."));
    }

    String nextPaymentId() {
        return "PAY-" + nextPayment++;
    }

    String nextCaseNumber() {
        return "CASE-" + nextCase++;
    }

    /** The account a word points at: "savings", "card", "loan", or the last four digits. Null when none or several match. */
    Account account(String asked) {
        String a = asked == null ? "" : asked.strip().toLowerCase(Locale.ROOT);
        if (a.isEmpty()) return null;
        List<Account> found = accounts.stream().filter(x -> a.contains(x.last4) || a.contains(x.kind.toLowerCase(Locale.ROOT))
                || x.name.toLowerCase(Locale.ROOT).contains(a) || (x.kind.equals("CARD") && a.contains("credit"))
                || (x.kind.equals("SAVINGS") && a.contains("saving"))).toList();
        return found.size() == 1 ? found.get(0) : null;
    }

    Account savings() {
        return accounts.get(0);
    }

    Account byLast4(String last4) {
        return accounts.stream().filter(a -> a.last4.equals(last4)).findFirst().orElse(null);
    }

    Payment payment(String id) {
        String want = id == null ? "" : id.strip().toUpperCase(Locale.ROOT);
        return payments.stream().filter(p -> p.id.equals(want)).findFirst().orElse(null);
    }

    Case caseOf(String number) {
        String want = number == null ? "" : number.strip().toUpperCase(Locale.ROOT).replace(" ", "-");
        return cases.stream().filter(c -> c.number.equals(want) || c.number.endsWith(want)).findFirst().orElse(null);
    }

    /** Rupees the Indian way: 1,16,450.75 (paise left out when there are none). */
    static String inr(BigDecimal amount) {
        BigDecimal v = amount.setScale(2, RoundingMode.HALF_UP);
        String whole = v.toBigInteger().abs().toString();
        String grouped;
        if (whole.length() <= 3) {
            grouped = whole;
        } else {
            String last3 = whole.substring(whole.length() - 3);
            String rest = whole.substring(0, whole.length() - 3);
            StringBuilder b = new StringBuilder();
            while (rest.length() > 2) {
                b.insert(0, "," + rest.substring(rest.length() - 2));
                rest = rest.substring(0, rest.length() - 2);
            }
            grouped = rest + b + "," + last3;
        }
        String paise = v.remainder(BigDecimal.ONE).abs().movePointRight(2).toBigInteger().toString();
        String out = "₹" + grouped + (paise.equals("0") ? "" : "." + (paise.length() == 1 ? "0" + paise : paise));
        return v.signum() < 0 ? "-" + out : out;
    }
}
