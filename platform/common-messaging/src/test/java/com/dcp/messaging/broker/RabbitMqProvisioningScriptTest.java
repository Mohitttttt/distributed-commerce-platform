package com.dcp.messaging.broker;

import static org.assertj.core.api.Assertions.assertThat;

import com.dcp.messaging.broker.BrokerDefinitions.AccessControl;
import com.dcp.messaging.broker.BrokerDefinitions.ApplicationUser;
import java.io.IOException;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Static guard for {@code infra/docker/rabbitmq/provision.sh}: its embedded permission matrix must
 * equal the approved {@code access-control.json}, and no password may ever be passed to
 * {@code rabbitmqctl} as a command-line argument.
 */
class RabbitMqProvisioningScriptTest {

    /** {@code <name>_matrix='} newline, rows, then a line holding only {@code '}. */
    private static final Pattern MATRIX = Pattern.compile("(?ms)^(\\w+)_matrix='\\n(.*?)^'$");

    @Test
    void permissionMatrixEqualsTheApprovedAccessControlMatrix() throws IOException {
        AccessControl approved = BrokerDefinitions.loadAccessControl();
        Map<String, List<String>> matrices = matrices();

        Set<String> expectedPermissions = new LinkedHashSet<>();
        Set<String> expectedTopics = new LinkedHashSet<>();
        for (ApplicationUser user : approved.applicationUsers()) {
            expectedPermissions.add(String.join("|", user.name(), user.passwordVariable(),
                    user.permissions().configure(), user.permissions().write(), user.permissions().read()));
            user.topicPermissions().forEach((exchange, topic) ->
                    expectedTopics.add(String.join("|", user.name(), exchange, topic.write(), topic.read())));
        }

        assertThat(matrices.get("permissions")).containsExactlyInAnyOrderElementsOf(expectedPermissions);
        assertThat(matrices.get("topic")).containsExactlyInAnyOrderElementsOf(expectedTopics);
    }

    @Test
    void everyApplicationUserHasTopicPermissionsOnEveryExchange() throws IOException {
        AccessControl approved = BrokerDefinitions.loadAccessControl();
        List<String> topics = matrices().get("topic");
        for (ApplicationUser user : approved.applicationUsers()) {
            // The user and exchange fields never contain '|'; the regexes after them may.
            assertThat(topics.stream()
                            .map(row -> row.split(Pattern.quote("|"), 3))
                            .filter(fields -> fields[0].equals(user.name()))
                            .map(fields -> fields[1]))
                    .as("topic permissions of " + user.name())
                    .containsExactlyInAnyOrderElementsOf(approved.exchanges());
        }
    }

    @Test
    void passwordsReachRabbitmqctlOnlyOnStandardInput() throws IOException {
        String script = Files.readString(RepositoryFiles.provisioningScript());
        assertThat(script)
                .contains("printf '%s\\n' \"$password\" | ctl -q change_password \"$user\" >/dev/null")
                .contains("printf '%s\\n' \"$password\" | ctl -q add_user \"$user\" >/dev/null")
                .contains("compose exec -T -u rabbitmq rabbitmq rabbitmqctl")
                .doesNotContain("set -x")
                .doesNotContain("source ")
                .doesNotContain(". \"$env_file\"");
        // No password-taking command has the password on its own command line.
        for (String line : script.lines().toList()) {
            if (line.matches(".*\\b(add_user|change_password|authenticate_user)\\b.*")) {
                assertThat(line.substring(line.indexOf('|') + 1)).as(line).doesNotContain("$password");
            }
        }
    }

    private static Map<String, List<String>> matrices() throws IOException {
        String script = Files.readString(RepositoryFiles.provisioningScript()).replace("\r\n", "\n");
        Matcher matcher = MATRIX.matcher(script);
        Map<String, List<String>> result = new HashMap<>();
        while (matcher.find()) {
            // Fields are whitespace-separated (regexes contain '|' but never whitespace); rows are
            // normalised to '|'-joined fields for comparison with access-control.json.
            result.put(matcher.group(1), matcher.group(2).lines()
                    .filter(line -> !line.isBlank())
                    .map(line -> String.join("|", line.trim().split("\\s+")))
                    .toList());
        }
        assertThat(result).containsOnlyKeys("permissions", "topic");
        assertThat(script).doesNotContain("IFS='|'");
        return result;
    }
}
