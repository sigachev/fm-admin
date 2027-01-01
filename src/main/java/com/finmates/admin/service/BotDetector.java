package com.finmates.admin.service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Heuristic "likely bot" score for a sign-up. Each signal adds points; {@link #LIKELY_BOT} or more is shown as a
 * likely bot in the admin UI. It is a hint for a human, never an automatic action.
 *
 * <p>Signals (seen in the Nov 2026 sign-up wave): random-letter names ("Znjtricc Xkopgbaw"), a name that has
 * nothing to do with the email ("lisa.kunzelmann@..." signed up as "Znjtricc Xkopgbaw"), Gmail addresses padded with dots
 * (Gmail ignores them, so one inbox makes many accounts), an email never verified, and no sign-in ever.</p>
 */
public final class BotDetector {

    public static final int LIKELY_BOT = 5;

    static final int RANDOM_USERNAME = 3;
    static final int GIBBERISH_NAME = 3;
    static final int NAME_NOT_IN_EMAIL = 1;
    static final int GMAIL_DOTS = 2;
    static final int UNVERIFIED = 2;
    static final int NEVER_SIGNED_IN = 1;

    /** 5+ consonants in a row ("Znjtr"); 4 would flag real names like "Schmidt". y counts as a vowel ("Glynn"). */
    private static final Pattern CONSONANT_RUN = Pattern.compile("[bcdfghjklmnpqrstvwxz]{5,}");
    /** Copy of finmates-main's SignUpChecks.UNLIKELY_LETTERS (sign-up refuses these since 2027-01-01). Change both. */
    private static final Pattern UNLIKELY_LETTERS = Pattern.compile(
            "(?=(q[^u]|[jvxz][bcdfgjklmnpqrstvwxz]|[bcdfghjklmpqrsvwxz][jqx]|[bcdfghjklmnpqrstvwxz]{5}))");
    private static final Pattern VOWEL = Pattern.compile("[aeiouy]");

    public record Result(int score, List<String> reasons) {
        public boolean likelyBot() {
            return score >= LIKELY_BOT;
        }
    }

    private BotDetector() {}

    public static Result evaluate(String username, String firstName, String lastName, String email, Boolean emailVerified,
                                  LocalDateTime lastLogin) {
        int score = 0;
        List<String> reasons = new ArrayList<>();

        if (isRandomUsername(letters(username))) {
            score += RANDOM_USERNAME;
            reasons.add("Random-looking username");
        }

        String first = letters(firstName);
        String last = letters(lastName);
        if (isGibberish(first) || isGibberish(last)) {
            score += GIBBERISH_NAME;
            reasons.add("Random-looking name");
        }

        String local = localPart(email);
        String domain = domain(email);
        String localLetters = letters(local);
        if (localLetters.length() >= 3 && hasRealName(first, last)
                && !contains(localLetters, first) && !contains(localLetters, last)) {
            score += NAME_NOT_IN_EMAIL;
            reasons.add("Name doesn't match the email");
        }

        if (isGmail(domain) && local != null && dotCount(local) >= 3) {
            score += GMAIL_DOTS;
            reasons.add("Gmail address padded with dots");
        }

        if (!Boolean.TRUE.equals(emailVerified)) {
            score += UNVERIFIED;
            reasons.add("Email not verified");
        }

        if (lastLogin == null) {
            score += NEVER_SIGNED_IN;
            reasons.add("Never signed in");
        }

        return new Result(score, List.copyOf(reasons));
    }

    static boolean isRandomUsername(String word) {
        return word.length() >= 12 && UNLIKELY_LETTERS.matcher(word).results().count() >= 4;
    }

    static boolean isGibberish(String word) {
        if (word.length() < 5) return false;
        if (CONSONANT_RUN.matcher(word).find()) return true;
        long vowels = VOWEL.matcher(word).results().count();
        return vowels * 8 < word.length(); // under 12.5% vowels ("Schmidt" has 14%, "Schwarzkopf" 18%)
    }

    private static boolean hasRealName(String first, String last) {
        // "User" is the placeholder finmates-main writes when sign-up had no name.
        return (first.length() >= 3 && !first.equals("user")) || last.length() >= 3;
    }

    private static boolean contains(String haystack, String needle) {
        return needle.length() >= 3 && haystack.contains(needle);
    }

    private static boolean isGmail(String domain) {
        return "gmail.com".equals(domain) || "googlemail.com".equals(domain);
    }

    private static int dotCount(String s) {
        return (int) s.chars().filter(c -> c == '.').count();
    }

    /** Lowercase a-z only: drops spaces, digits and accented letters (good enough for a hint). */
    private static String letters(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT).replaceAll("[^a-z]", "");
    }

    private static String localPart(String email) {
        if (email == null) return null;
        int at = email.indexOf('@');
        return at > 0 ? email.substring(0, at).toLowerCase(Locale.ROOT) : null;
    }

    private static String domain(String email) {
        if (email == null) return null;
        int at = email.indexOf('@');
        return at > 0 ? email.substring(at + 1).toLowerCase(Locale.ROOT) : null;
    }
}
