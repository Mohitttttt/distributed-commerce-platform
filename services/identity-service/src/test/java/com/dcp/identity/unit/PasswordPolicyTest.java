package com.dcp.identity.unit;

import static org.assertj.core.api.Assertions.assertThat;

import com.dcp.identity.user.domain.PasswordPolicy;
import org.junit.jupiter.api.Test;

class PasswordPolicyTest {

    private final PasswordPolicy policy = PasswordPolicy.withBundledList();

    @Test
    void acceptsLongUncommonPasswords() {
        assertThat(policy.violations("Correct-Horse-Staple-91", "alice@dcp.test")).isEmpty();
    }

    @Test
    void enforcesLengthBoundsInCodePoints() {
        assertThat(policy.violations("Short-Pw-1", "a@dcp.test")).isNotEmpty();
        assertThat(policy.violations("x".repeat(129), "a@dcp.test")).isNotEmpty();
        assertThat(policy.violations("x7Q!".repeat(32), "a@dcp.test")).isEmpty();
        // 12 emoji are 24 UTF-16 chars but 12 code points: accepted as 12 characters.
        assertThat(policy.violations("🔒".repeat(12), "a@dcp.test")).isEmpty();
        assertThat(policy.violations("🔒".repeat(11), "a@dcp.test")).isNotEmpty();
    }

    @Test
    void rejectsCommonPasswordsCaseInsensitively() {
        assertThat(policy.violations("Password1234", "a@dcp.test")).contains("is too common");
        assertThat(policy.violations("QWERTY123456", "a@dcp.test")).contains("is too common");
    }

    @Test
    void rejectsPasswordsContainingTheEmailLocalPart() {
        assertThat(policy.violations("my-alice.smith-pass", "alice.smith@dcp.test"))
                .contains("must not contain the email address");
    }

    @Test
    void rejectsMissingPasswords() {
        assertThat(policy.violations(null, "a@dcp.test")).isNotEmpty();
    }
}
