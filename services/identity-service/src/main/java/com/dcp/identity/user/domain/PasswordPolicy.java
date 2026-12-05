package com.dcp.identity.user.domain;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Password rules (PROJECT_SPEC.md §4.2): 12–128 characters, not on the common-passwords list, and
 * not containing the account's email local part. Lengths count Unicode code points.
 */
public final class PasswordPolicy {

    public static final int MIN_LENGTH = 12;
    public static final int MAX_LENGTH = 128;
    private static final String COMMON_PASSWORDS = "/security/common-passwords.txt";

    private final Set<String> commonPasswords;

    public PasswordPolicy(Set<String> commonPasswords) {
        this.commonPasswords = Set.copyOf(commonPasswords);
    }

    public static PasswordPolicy withBundledList() {
        try (InputStream in = PasswordPolicy.class.getResourceAsStream(COMMON_PASSWORDS)) {
            if (in == null) {
                throw new IllegalStateException("Missing classpath resource " + COMMON_PASSWORDS);
            }
            Set<String> words = new HashSet<>();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                reader.lines().map(String::strip).filter(line -> !line.isEmpty() && !line.startsWith("#"))
                        .map(line -> line.toLowerCase(Locale.ROOT)).forEach(words::add);
            }
            return new PasswordPolicy(words);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Human-readable violations; empty when the password is acceptable. */
    public List<String> violations(String password, String normalisedEmail) {
        List<String> violations = new ArrayList<>();
        if (password == null) {
            violations.add("must not be empty");
            return violations;
        }
        int length = password.codePointCount(0, password.length());
        if (length < MIN_LENGTH || length > MAX_LENGTH) {
            violations.add("must be between " + MIN_LENGTH + " and " + MAX_LENGTH + " characters");
        }
        String lower = password.toLowerCase(Locale.ROOT);
        if (commonPasswords.contains(lower)) {
            violations.add("is too common");
        }
        if (normalisedEmail != null) {
            int at = normalisedEmail.indexOf('@');
            String localPart = at > 0 ? normalisedEmail.substring(0, at) : normalisedEmail;
            if (localPart.length() >= 4 && lower.contains(localPart)) {
                violations.add("must not contain the email address");
            }
        }
        return violations;
    }
}
