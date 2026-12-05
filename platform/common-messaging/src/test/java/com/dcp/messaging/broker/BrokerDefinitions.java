package com.dcp.messaging.broker;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import tools.jackson.databind.json.JsonMapper;

/**
 * Typed views of {@code infra/docker/rabbitmq/topology.json} (RabbitMQ definitions format) and
 * {@code infra/docker/rabbitmq/access-control.json} (the approved permission matrix).
 */
final class BrokerDefinitions {

    private static final JsonMapper JSON = JsonMapper.shared();

    private BrokerDefinitions() {
    }

    static Topology loadTopology() {
        return read(RepositoryFiles.topologyFile(), Topology.class);
    }

    static AccessControl loadAccessControl() {
        return read(RepositoryFiles.accessControlFile(), AccessControl.class);
    }

    private static <T> T read(Path file, Class<T> type) {
        return JSON.readValue(file, type);
    }

    /**
     * RabbitMQ evaluates permission and topic-permission regexes as an unanchored search, so the
     * Java equivalent is {@link java.util.regex.Matcher#find()}, not {@code matches()}.
     */
    static boolean rabbitMatches(String regex, String value) {
        return Pattern.compile(regex).matcher(value).find();
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Topology(List<Vhost> vhosts, List<Exchange> exchanges, List<Queue> queues, List<Binding> bindings,
                    List<Policy> policies) {

        /** Policies whose pattern matches {@code queueName}, using RabbitMQ's unanchored regex search. */
        List<Policy> policiesMatching(String queueName) {
            return policies.stream().filter(policy -> rabbitMatches(policy.pattern(), queueName)).toList();
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Vhost(String name) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Exchange(String name, String vhost, String type, boolean durable, boolean internal,
                    Map<String, Object> arguments) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Queue(String name, String vhost, boolean durable, Map<String, Object> arguments) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Binding(String source, String vhost, String destination,
                   @JsonProperty("destination_type") String destinationType,
                   @JsonProperty("routing_key") String routingKey) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Policy(String vhost, String name, String pattern, @JsonProperty("apply-to") String applyTo, int priority,
                  Map<String, Object> definition) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record AccessControl(String vhost, List<String> exchanges, Administrator administrator,
                         List<String> forbiddenUsers, List<ApplicationUser> applicationUsers) {

        ApplicationUser user(String name) {
            return applicationUsers.stream()
                    .filter(user -> user.name().equals(name))
                    .findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("No application user " + name));
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Administrator(String usernameVariable, String passwordVariable, List<String> tags,
                         Permissions permissions) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record ApplicationUser(String name, String passwordVariable, List<String> tags, Permissions permissions,
                           Map<String, TopicPermission> topicPermissions) {

        /** Whether the broker would accept a publish to {@code exchange} with {@code routingKey}. */
        boolean mayPublish(String exchange, String routingKey) {
            String permissionResource = exchange.isEmpty() ? "amq.default" : exchange;
            if (!rabbitMatches(permissions.write(), permissionResource)) {
                return false;
            }
            TopicPermission topic = topicPermissions.get(exchange);
            // Topic permissions are only defined for the commerce.* topic exchanges; the exchange-level
            // write check above already excludes every other exchange for application users.
            return topic != null && rabbitMatches(topic.write(), routingKey);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Permissions(String configure, String write, String read) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record TopicPermission(String write, String read) {
    }
}
