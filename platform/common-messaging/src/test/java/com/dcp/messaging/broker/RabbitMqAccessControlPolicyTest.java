package com.dcp.messaging.broker;

import static com.dcp.messaging.broker.BrokerDefinitions.rabbitMatches;
import static com.dcp.messaging.broker.MessagingContract.*;
import static org.assertj.core.api.Assertions.assertThat;

import com.dcp.messaging.broker.BrokerDefinitions.AccessControl;
import com.dcp.messaging.broker.BrokerDefinitions.ApplicationUser;
import com.dcp.messaging.broker.BrokerDefinitions.Binding;
import com.dcp.messaging.broker.BrokerDefinitions.Exchange;
import com.dcp.messaging.broker.BrokerDefinitions.Queue;
import com.dcp.messaging.broker.BrokerDefinitions.Topology;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.FieldSource;

/**
 * Static verification (no broker, no Docker) of the committed RabbitMQ topology and access-control
 * matrix against the approved design. Broker behaviour itself is verified by {@link RabbitMqAuthorizationIT}.
 */
class RabbitMqAccessControlPolicyTest {

    private static final List<String> BUILT_IN_EXCHANGES = List.of(
            "amq.default", "amq.direct", "amq.topic", "amq.fanout", "amq.headers", "amq.match",
            "amq.rabbitmq.trace");

    private static Topology topology;
    private static AccessControl accessControl;

    @BeforeAll
    static void loadDefinitions() {
        topology = BrokerDefinitions.loadTopology();
        accessControl = BrokerDefinitions.loadAccessControl();
    }

    // ---------------------------------------------------------------- identities

    @Test
    void definesExactlyOneDedicatedIdentityPerMessagingService() {
        assertThat(accessControl.vhost()).isEqualTo(VHOST);
        assertThat(accessControl.applicationUsers()).extracting(ApplicationUser::name)
                .containsExactlyInAnyOrderElementsOf(APPLICATION_USERS);
        assertThat(accessControl.applicationUsers()).extracting(ApplicationUser::passwordVariable)
                .doesNotHaveDuplicates();
        assertThat(accessControl.forbiddenUsers()).containsExactly("guest");
    }

    @Test
    void applicationUsersHaveNoTagsAndCannotConfigureAnything() {
        for (ApplicationUser user : accessControl.applicationUsers()) {
            assertThat(user.tags()).as(user.name()).isEmpty();
            assertThat(user.permissions().configure()).as(user.name()).isEqualTo("^$");
        }
    }

    @Test
    void onlyTheAdministratorHasAdministrativeTagsOrUnrestrictedPermissions() {
        assertThat(accessControl.administrator().tags()).containsExactly("administrator");
        for (ApplicationUser user : accessControl.applicationUsers()) {
            assertThat(List.of(user.permissions().configure(), user.permissions().write(), user.permissions().read()))
                    .as(user.name())
                    .doesNotContain(".*", "^.*$", ".+", "");
        }
    }

    // ---------------------------------------------------------------- publishing

    @ParameterizedTest
    @FieldSource("com.dcp.messaging.broker.MessagingContract#APPLICATION_USERS")
    void exchangeWritePermissionMatchesTheApprovedMatrix(String userName) {
        ApplicationUser user = accessControl.user(userName);
        Set<String> writableExchanges = Stream.concat(EXCHANGES.stream(), BUILT_IN_EXCHANGES.stream())
                .filter(exchange -> rabbitMatches(user.permissions().write(), exchange))
                .collect(Collectors.toSet());

        assertThat(writableExchanges).isEqualTo(PUBLISHABLE.get(userName).keySet());
    }

    @ParameterizedTest
    @FieldSource("com.dcp.messaging.broker.MessagingContract#APPLICATION_USERS")
    void topicPermissionsAreExplicitForEveryCommerceExchange(String userName) {
        ApplicationUser user = accessControl.user(userName);

        assertThat(user.topicPermissions()).containsOnlyKeys(EXCHANGES);
        user.topicPermissions().forEach((exchange, topic) ->
                assertThat(topic.read()).as(userName + " topic read on " + exchange).isEqualTo("^$"));
        assertThat(user.topicPermissions().get(DLX).write()).as(userName + " DLX topic write").isEqualTo("^$");
    }

    @ParameterizedTest
    @FieldSource("com.dcp.messaging.broker.MessagingContract#APPLICATION_USERS")
    void effectivePublishRightsAreExactlyTheApprovedRoutingKeys(String userName) {
        ApplicationUser user = accessControl.user(userName);
        Map<String, List<String>> expected = PUBLISHABLE.get(userName);

        for (String exchange : EXCHANGES) {
            for (String key : everyKnownRoutingKey()) {
                boolean shouldBeAllowed = expected.getOrDefault(exchange, List.of()).contains(key);
                assertThat(user.mayPublish(exchange, key))
                        .as("%s publishing %s on %s", userName, key, exchange)
                        .isEqualTo(shouldBeAllowed);
            }
        }
    }

    @Test
    void onlyOrderServiceCanPublishFenceCommandsByAnyRoute() {
        List<String> routes = Stream.concat(Stream.concat(EXCHANGES.stream(), BUILT_IN_EXCHANGES.stream()),
                Stream.of("")).toList();
        for (ApplicationUser user : accessControl.applicationUsers()) {
            for (String exchange : routes) {
                for (String key : Stream.concat(FENCE_KEYS.stream(), COMMAND_QUEUES.stream()).toList()) {
                    boolean allowed = user.mayPublish(exchange, key);
                    boolean expected = user.name().equals(ORDER) && exchange.equals(COMMANDS) && FENCE_KEYS.contains(key);
                    assertThat(allowed).as("%s publishing %s via '%s'", user.name(), key, exchange).isEqualTo(expected);
                }
            }
        }
    }

    @Test
    void noApplicationIdentityCanWriteToAnyQueueOrDeadLetterExchange() {
        for (ApplicationUser user : accessControl.applicationUsers()) {
            for (Queue queue : topology.queues()) {
                assertThat(rabbitMatches(user.permissions().write(), queue.name()))
                        .as("%s write on queue %s (would allow queue.bind)", user.name(), queue.name())
                        .isFalse();
            }
            assertThat(rabbitMatches(user.permissions().write(), DLX)).as(user.name()).isFalse();
        }
    }

    // ---------------------------------------------------------------- consuming and binding

    @ParameterizedTest
    @FieldSource("com.dcp.messaging.broker.MessagingContract#APPLICATION_USERS")
    void readPermissionCoversExactlyTheIdentitysOwnQueuesAndNoExchange(String userName) {
        ApplicationUser user = accessControl.user(userName);
        Set<String> readableQueues = topology.queues().stream()
                .map(Queue::name)
                .filter(queue -> rabbitMatches(user.permissions().read(), queue))
                .collect(Collectors.toSet());

        assertThat(readableQueues).isEqualTo(CONSUMABLE_QUEUES.get(userName));
        Stream.concat(EXCHANGES.stream(), BUILT_IN_EXCHANGES.stream()).forEach(exchange ->
                assertThat(rabbitMatches(user.permissions().read(), exchange))
                        .as("%s read on exchange %s (would allow queue.bind/exchange.bind)", userName, exchange)
                        .isFalse());
    }

    // ---------------------------------------------------------------- topology

    @Test
    void declaresTheFourDurableTopicExchangesWithoutAlternateExchanges() {
        assertThat(topology.vhosts()).extracting(BrokerDefinitions.Vhost::name).containsExactly(VHOST);
        assertThat(topology.exchanges()).extracting(Exchange::name).containsExactlyInAnyOrderElementsOf(EXCHANGES);
        for (Exchange exchange : topology.exchanges()) {
            assertThat(exchange.type()).as(exchange.name()).isEqualTo("topic");
            assertThat(exchange.durable()).as(exchange.name()).isTrue();
            assertThat(exchange.internal()).as(exchange.name()).isFalse();
            assertThat(exchange.arguments()).as(exchange.name()).doesNotContainKey("alternate-exchange");
        }
    }

    @Test
    void commandQueuesAreReachableOnlyThroughTheirExactCommandBindings() {
        assertThat(bindingsInto(INVENTORY_COMMANDS_Q))
                .containsExactlyInAnyOrderElementsOf(INVENTORY_COMMANDS.stream().map(key -> COMMANDS + " " + key).toList());
        assertThat(bindingsInto(PAYMENT_COMMANDS_Q))
                .containsExactlyInAnyOrderElementsOf(PAYMENT_COMMANDS.stream().map(key -> COMMANDS + " " + key).toList());
        assertThat(topology.bindings()).extracting(Binding::destinationType).containsOnly("queue");
    }

    // ---------------------------------------------------------------- queue type and retry policy

    @Test
    void everyQueueIsADurableQuorumQueueWhoseOnlyArgumentIsItsType() {
        assertThat(topology.queues()).extracting(Queue::name).containsExactlyInAnyOrderElementsOf(allQueues());
        for (Queue queue : topology.queues()) {
            assertThat(queue.durable()).as(queue.name()).isTrue();
            // Reliability settings must come from policies: client x-arguments would override them.
            assertThat(queue.arguments()).as(queue.name()).containsExactlyEntriesOf(Map.of("x-queue-type", QUEUE_TYPE));
        }
    }

    @Test
    void everyQueueIsGovernedByExactlyOnePolicy() {
        for (String queue : allQueues()) {
            assertThat(topology.policiesMatching(queue)).as("policies matching " + queue).hasSize(1);
        }
    }

    @ParameterizedTest
    @FieldSource("com.dcp.messaging.broker.MessagingContract#MAIN_QUEUES")
    void mainQueuesRetryInTheBrokerAndDeadLetterAtLeastOnceToTheirOwnDlq(String queue) {
        assertThat(topology.policiesMatching(queue).get(0).definition())
                .containsExactlyInAnyOrderEntriesOf(mainQueuePolicy(queue));
        assertThat(bindingsInto(deadLetterQueue(queue))).containsExactly(DLX + " " + deadLetterQueue(queue));
    }

    @Test
    void deadLetterQueuesApplyBackPressureAndNeverDropParkedMessages() {
        for (String dlq : deadLetterQueues()) {
            assertThat(topology.policiesMatching(dlq).get(0).definition())
                    .as(dlq)
                    .containsExactlyInAnyOrderEntriesOf(DEAD_LETTER_QUEUE_POLICY);
        }
    }

    @Test
    void policiesApplyOnlyToQueuesAndCannotIntroduceARoutingBypass() {
        assertThat(topology.policies()).allSatisfy(policy -> {
            assertThat(policy.vhost()).isEqualTo(VHOST);
            assertThat(policy.applyTo()).as(policy.name()).isEqualTo("queues");
            assertThat(policy.definition()).as(policy.name())
                    .doesNotContainKeys("alternate-exchange", "federation-upstream", "federation-upstream-set",
                            "shovel", "queue-mode");
            Stream.concat(EXCHANGES.stream(), BUILT_IN_EXCHANGES.stream()).forEach(exchange ->
                    assertThat(rabbitMatches(policy.pattern(), exchange)).as(policy.name() + " vs " + exchange).isFalse());
        });
    }

    @Test
    void retryScheduleIsLinearCappedAndBoundedByTheDeliveryLimit() {
        List<Long> delays = Stream.iterate(1, count -> count + 1).limit(DELIVERY_LIMIT)
                .map(MessagingContract::expectedRetryDelayMillis)
                .toList();

        assertThat(delays).containsExactly(2_000L, 4_000L, 6_000L, 8_000L);
        assertThat(delays.stream().mapToLong(Long::longValue).sum()).isEqualTo(20_000L);
    }

    private static List<String> bindingsInto(String queue) {
        return topology.bindings().stream()
                .filter(binding -> binding.destination().equals(queue))
                .map(binding -> binding.source() + " " + binding.routingKey())
                .toList();
    }

    private static List<String> everyKnownRoutingKey() {
        return Stream.of(INVENTORY_COMMANDS, PAYMENT_COMMANDS, INVENTORY_REPLIES, PAYMENT_REPLIES, ORDER_EVENTS,
                        CATALOG_EVENTS, IDENTITY_EVENTS, MAIN_QUEUES, deadLetterQueues(),
                        List.of("inventory.fence.x", "inventory.*", "inventory.#", "#", "order.inventory-x"))
                .flatMap(List::stream)
                .distinct()
                .toList();
    }
}
