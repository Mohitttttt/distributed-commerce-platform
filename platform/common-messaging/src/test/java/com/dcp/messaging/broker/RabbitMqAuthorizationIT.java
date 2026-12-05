package com.dcp.messaging.broker;

import static com.dcp.messaging.broker.MessagingContract.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.awaitility.Awaitility.await;

import com.dcp.messaging.broker.BrokerDefinitions.Binding;
import com.dcp.messaging.broker.BrokerDefinitions.Exchange;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.GetResponse;
import com.rabbitmq.client.MessageProperties;
import com.rabbitmq.client.PossibleAuthenticationFailureException;
import com.rabbitmq.client.ShutdownSignalException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.FieldSource;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.core.type.TypeReference;

/**
 * Broker-enforced authorization for the approved RabbitMQ design (PROJECT_SPEC.md §7.1, AGENTS.md
 * §4.1 rule 11), exercised with real AMQP 0-9-1 clients against the pinned RabbitMQ image.
 *
 * <p>Every denied case asserts both that the broker refused the operation (channel closed with
 * ACCESS_REFUSED) and that no message reached any queue.
 */
class RabbitMqAuthorizationIT {

    private static final long CONFIRM_TIMEOUT_MILLIS = 5_000;
    private static final String DEFAULT_EXCHANGE = "";

    private static RabbitMqBroker broker;
    private static Connection admin;
    private static final Map<String, Connection> CONNECTIONS = new HashMap<>();

    @BeforeAll
    static void connect() throws Exception {
        broker = RabbitMqBroker.shared();
        admin = broker.connectAsAdministrator();
        for (String user : APPLICATION_USERS) {
            CONNECTIONS.put(user, broker.connect(user));
        }
    }

    @AfterAll
    static void disconnect() throws Exception {
        for (Connection connection : CONNECTIONS.values()) {
            connection.close();
        }
        CONNECTIONS.clear();
        if (admin != null) {
            admin.close();
        }
    }

    @BeforeEach
    void emptyEveryQueue() throws Exception {
        try (Channel channel = admin.createChannel()) {
            for (String queue : allQueues()) {
                channel.queuePurge(queue);
            }
        }
    }

    // =====================================================================  identities

    @Test
    void passwordsDeliveredOnStdinAuthenticateEveryApplicationIdentity() {
        // Passwords contain $, quotes, a space and a non-ASCII character; a stray BOM/CR or a shell
        // expansion on the stdin path would make these connections fail in connect().
        assertThat(CONNECTIONS).containsOnlyKeys(APPLICATION_USERS);
        assertThat(CONNECTIONS.values()).allMatch(Connection::isOpen);
    }

    @Test
    void guestAccountDoesNotExistAndCannotAuthenticate() throws Exception {
        List<ManagementUser> users = broker.managementJson("/api/users", new TypeReference<>() { });
        assertThat(users).extracting(ManagementUser::name).doesNotContain("guest");

        assertThatThrownBy(() -> broker.connect("/", "guest", "guest").close())
                .isInstanceOf(PossibleAuthenticationFailureException.class);
        assertThat(broker.managementStatus("/api/whoami", "guest", "guest")).isEqualTo(401);
    }

    @Test
    void applicationIdentitiesHaveNoTagsAndNoManagementAccess() throws Exception {
        List<ManagementUser> users = broker.managementJson("/api/users", new TypeReference<>() { });
        for (String user : APPLICATION_USERS) {
            ManagementUser view = users.stream().filter(u -> u.name().equals(user)).findFirst().orElseThrow();
            assertThat(view.tagList()).as(user).isEmpty();
            assertThat(broker.managementStatus("/api/whoami", user, broker.passwordOf(user))).as(user).isEqualTo(401);
        }
        // Positive control: the separate administrative identity does have management access.
        assertThat(broker.managementStatus("/api/whoami", broker.administratorUser(), broker.administratorPassword()))
                .isEqualTo(200);
    }

    // =====================================================================  allowed publishing

    @Test
    void orderServiceCommandsReachOnlyTheIntendedParticipantQueue() throws Exception {
        List<String> returned = publishAllowed(ORDER, COMMANDS, concat(INVENTORY_COMMANDS, PAYMENT_COMMANDS));

        assertThat(returned).as("unroutable commands").isEmpty();
        assertThat(drain(INVENTORY, INVENTORY_COMMANDS_Q)).containsExactlyInAnyOrderElementsOf(INVENTORY_COMMANDS);
        assertThat(drain(PAYMENT, PAYMENT_COMMANDS_Q)).containsExactlyInAnyOrderElementsOf(PAYMENT_COMMANDS);
        assertAllQueuesEmpty();
    }

    @Test
    void participantsPublishOnlyTheirOwnRepliesToOrder() throws Exception {
        assertThat(publishAllowed(INVENTORY, REPLIES, INVENTORY_REPLIES)).isEmpty();
        assertThat(publishAllowed(PAYMENT, REPLIES, PAYMENT_REPLIES)).isEmpty();

        assertThat(drain(ORDER, ORDER_REPLIES_Q))
                .containsExactlyInAnyOrderElementsOf(concat(INVENTORY_REPLIES, PAYMENT_REPLIES));
        assertAllQueuesEmpty();
    }

    @Test
    void eventPublishersReachTheSubscribedQueues() throws Exception {
        assertThat(publishAllowed(ORDER, EVENTS, ORDER_EVENTS)).isEmpty();
        assertThat(publishAllowed(IDENTITY, EVENTS, IDENTITY_EVENTS)).isEmpty();
        // product-updated/archived are authorized but have no subscriber yet (returned as unroutable).
        assertThat(publishAllowed(CATALOG, EVENTS, CATALOG_EVENTS))
                .containsExactlyInAnyOrder("catalog.product-updated", "catalog.product-archived");

        assertThat(drain(NOTIFICATION, NOTIFICATION_EVENTS_Q))
                .containsExactlyInAnyOrderElementsOf(concat(ORDER_EVENTS, IDENTITY_EVENTS));
        assertThat(drain(INVENTORY, INVENTORY_EVENTS_Q)).containsExactly("catalog.product-created");
        assertAllQueuesEmpty();
    }

    // =====================================================================  fencing (critical)

    static Stream<Arguments> fencePublishAttemptsByNonOrderIdentities() {
        List<String[]> routes = new ArrayList<>();
        for (String fenceKey : FENCE_KEYS) {
            for (String exchange : List.of(COMMANDS, REPLIES, EVENTS, DLX, "amq.topic", "amq.direct")) {
                routes.add(new String[] {exchange, fenceKey});
            }
        }
        // Default exchange: routing key = queue name would deliver straight into a command queue.
        for (String commandQueue : COMMAND_QUEUES) {
            routes.add(new String[] {DEFAULT_EXCHANGE, commandQueue});
        }
        return NON_ORDER_USERS.stream()
                .flatMap(user -> routes.stream().map(route -> Arguments.of(user, route[0], route[1])));
    }

    @ParameterizedTest(name = "{0} cannot publish ''{2}'' via ''{1}''")
    @MethodSource("fencePublishAttemptsByNonOrderIdentities")
    void onlyOrderServiceCanPublishFenceCommands(String user, String exchange, String routingKey) throws Exception {
        assertPublishRefused(user, exchange, routingKey);
        assertAllQueuesEmpty();
    }

    @ParameterizedTest(name = "order-service can publish {0}")
    @FieldSource("com.dcp.messaging.broker.MessagingContract#FENCE_KEYS")
    void orderServiceFenceCommandsReachOnlyTheirParticipant(String fenceKey) throws Exception {
        assertThat(publishAllowed(ORDER, COMMANDS, List.of(fenceKey))).isEmpty();

        String participantQueue = fenceKey.equals(INVENTORY_FENCE) ? INVENTORY_COMMANDS_Q : PAYMENT_COMMANDS_Q;
        String participant = fenceKey.equals(INVENTORY_FENCE) ? INVENTORY : PAYMENT;
        assertThat(drain(participant, participantQueue)).containsExactly(fenceKey);
        assertAllQueuesEmpty();
    }

    // =====================================================================  other denied publishing

    static Stream<Arguments> unauthorizedPublishAttempts() {
        return Stream.of(
                // order-service: only its exact command and event keys
                Arguments.of(ORDER, COMMANDS, "inventory.fence.extra"),
                Arguments.of(ORDER, COMMANDS, "inventory.*"),
                Arguments.of(ORDER, COMMANDS, "inventory.#"),
                Arguments.of(ORDER, COMMANDS, "catalog.product-created"),
                Arguments.of(ORDER, COMMANDS, "order.confirmed"),
                Arguments.of(ORDER, REPLIES, "order.inventory-fenced"),
                Arguments.of(ORDER, REPLIES, "order.payment-fenced"),
                Arguments.of(ORDER, EVENTS, INVENTORY_FENCE),
                Arguments.of(ORDER, EVENTS, "catalog.product-created"),
                Arguments.of(ORDER, DEFAULT_EXCHANGE, INVENTORY_COMMANDS_Q),
                Arguments.of(ORDER, "amq.topic", INVENTORY_FENCE),
                // participants cannot forge each other's replies or publish anywhere else
                Arguments.of(INVENTORY, REPLIES, "order.payment-fenced"),
                Arguments.of(INVENTORY, REPLIES, "order.payment-authorized"),
                Arguments.of(INVENTORY, EVENTS, "inventory.reserved"),
                Arguments.of(INVENTORY, COMMANDS, "inventory.reserve"),
                Arguments.of(PAYMENT, REPLIES, "order.inventory-fenced"),
                Arguments.of(PAYMENT, REPLIES, "order.inventory-reserved"),
                Arguments.of(PAYMENT, COMMANDS, "payment.capture"),
                // event publishers are limited to their own event keys
                Arguments.of(CATALOG, EVENTS, "identity.user-registered"),
                Arguments.of(CATALOG, EVENTS, "order.confirmed"),
                Arguments.of(IDENTITY, EVENTS, "catalog.product-created"),
                Arguments.of(NOTIFICATION, EVENTS, "order.confirmed"),
                Arguments.of(NOTIFICATION, REPLIES, "order.inventory-fenced"));
    }

    @ParameterizedTest(name = "{0} cannot publish ''{2}'' via ''{1}''")
    @MethodSource("unauthorizedPublishAttempts")
    void publishingOutsideTheApprovedMatrixIsRefused(String user, String exchange, String routingKey)
            throws Exception {
        assertPublishRefused(user, exchange, routingKey);
        assertAllQueuesEmpty();
    }

    static Stream<Arguments> deadLetterExchangePublishAttempts() {
        return APPLICATION_USERS.stream().flatMap(user -> Stream.concat(
                        deadLetterQueues().stream(),
                        Stream.of(INVENTORY_COMMANDS_Q, PAYMENT_COMMANDS_Q, INVENTORY_FENCE))
                .map(key -> Arguments.of(user, key)));
    }

    @ParameterizedTest(name = "{0} cannot publish ''{1}'' to commerce.dlx")
    @MethodSource("deadLetterExchangePublishAttempts")
    void applicationsCannotPublishToTheDeadLetterExchange(String user, String routingKey) throws Exception {
        assertPublishRefused(user, DLX, routingKey);
        assertAllQueuesEmpty();
    }

    // =====================================================================  consumption

    static Stream<Arguments> foreignQueues() {
        return APPLICATION_USERS.stream().flatMap(user -> allQueues().stream()
                .filter(queue -> !CONSUMABLE_QUEUES.get(user).contains(queue))
                .map(queue -> Arguments.of(user, queue)));
    }

    @ParameterizedTest(name = "{0} cannot consume, get or purge {1}")
    @MethodSource("foreignQueues")
    void identitiesCannotConsumeQueuesTheyDoNotOwn(String user, String queue) throws Exception {
        seed(queue);
        Connection connection = CONNECTIONS.get(user);

        assertAccessRefused(connection, user + " basic.consume " + queue,
                channel -> channel.basicConsume(queue, false, (tag, delivery) -> { }, tag -> { }));
        assertAccessRefused(connection, user + " basic.get " + queue, channel -> channel.basicGet(queue, false));
        assertAccessRefused(connection, user + " queue.purge " + queue, channel -> channel.queuePurge(queue));

        assertThat(messageCount(queue)).as("seeded message must still be in " + queue).isEqualTo(1);
    }

    // =====================================================================  topology changes

    static Stream<Arguments> topologyChangeAttempts() {
        return APPLICATION_USERS.stream().flatMap(user -> {
            String ownOrCommandQueue = CONSUMABLE_QUEUES.get(user).stream().findFirst().orElse(INVENTORY_COMMANDS_Q);
            Map<String, ChannelOperation> operations = Map.of(
                    "exchange.declare", channel -> channel.exchangeDeclare("dcp.attacker.x", "topic", true),
                    "exchange.declare with alternate-exchange", channel -> channel.exchangeDeclare(
                            "dcp.attacker.ae", "topic", true, false, Map.of("alternate-exchange", COMMANDS)),
                    "queue.declare", channel -> channel.queueDeclare("dcp.attacker.q", true, false, false, Map.of()),
                    "queue.bind own/command queue to events with fence key",
                    channel -> channel.queueBind(ownOrCommandQueue, EVENTS, INVENTORY_FENCE),
                    "queue.bind command queue to replies with #",
                    channel -> channel.queueBind(INVENTORY_COMMANDS_Q, REPLIES, "#"),
                    "exchange.bind events -> commands", channel -> channel.exchangeBind(COMMANDS, EVENTS, "#"),
                    "queue.delete", channel -> channel.queueDelete(ownOrCommandQueue),
                    "exchange.delete commands", channel -> channel.exchangeDelete(COMMANDS));
            return operations.entrySet().stream().map(op -> Arguments.of(user, op.getKey(), op.getValue()));
        });
    }

    @ParameterizedTest(name = "{0}: {1} is refused")
    @MethodSource("topologyChangeAttempts")
    void applicationIdentitiesCannotChangeTopology(String user, String description, ChannelOperation operation)
            throws Exception {
        assertAccessRefused(CONNECTIONS.get(user), user + " " + description, operation);
        assertTopologyUnchanged();
    }

    @Test
    void provisionedTopologyHasNoBypassRouteIntoCommandQueues() throws Exception {
        assertTopologyUnchanged();
        List<Exchange> exchanges = broker.managementJson("/api/exchanges/" + VHOST, new TypeReference<>() { });
        assertThat(exchanges).filteredOn(exchange -> EXCHANGES.contains(exchange.name()))
                .hasSize(EXCHANGES.size())
                .allSatisfy(exchange -> {
                    assertThat(exchange.type()).isEqualTo("topic");
                    assertThat(exchange.durable()).isTrue();
                });
        assertThat(exchanges).allSatisfy(exchange ->
                assertThat(exchange.arguments()).as(exchange.name()).doesNotContainKey("alternate-exchange"));
    }

    // =====================================================================  dead-lettering

    static Stream<Arguments> deadLetterRoutes() {
        return Stream.of(
                Arguments.of(ORDER, COMMANDS, "inventory.reserve", INVENTORY, INVENTORY_COMMANDS_Q),
                Arguments.of(ORDER, COMMANDS, PAYMENT_FENCE, PAYMENT, PAYMENT_COMMANDS_Q),
                Arguments.of(INVENTORY, REPLIES, "order.inventory-reserved", ORDER, ORDER_REPLIES_Q),
                Arguments.of(CATALOG, EVENTS, "catalog.product-created", INVENTORY, INVENTORY_EVENTS_Q),
                Arguments.of(ORDER, EVENTS, "order.confirmed", NOTIFICATION, NOTIFICATION_EVENTS_Q));
    }

    @ParameterizedTest(name = "rejected message on {4} is dead-lettered by the broker")
    @MethodSource("deadLetterRoutes")
    void brokerDeadLettersRejectedMessagesWithoutApplicationDlxRights(
            String publisher, String exchange, String routingKey, String consumer, String queue) throws Exception {
        assertThat(publishAllowed(publisher, exchange, List.of(routingKey))).isEmpty();

        try (Channel channel = CONNECTIONS.get(consumer).createChannel()) {
            GetResponse delivery = channel.basicGet(queue, false);
            assertThat(delivery).isNotNull();
            channel.basicReject(delivery.getEnvelope().getDeliveryTag(), false);
        }

        String deadLetterQueue = deadLetterQueue(queue);
        await().atMost(Duration.ofSeconds(10)).until(() -> messageCount(deadLetterQueue) >= 1);
        // At-least-once dead-lettering settles the source copy only after the DLQ confirmed it; once the
        // source has drained, no further copies can be produced.
        await().atMost(Duration.ofSeconds(10)).until(() -> messageCount(queue) == 0);
        // At-least-once dead-lettering may produce duplicate copies (PROJECT_SPEC.md §7.4): accept all, check each.
        int copies = 0;
        try (Channel channel = admin.createChannel()) {
            GetResponse deadLetter;
            while ((deadLetter = channel.basicGet(deadLetterQueue, true)) != null) {
                copies++;
                assertThat(deadLetter.getEnvelope().getRoutingKey()).isEqualTo(deadLetterQueue);
                List<?> xDeath = (List<?>) deadLetter.getProps().getHeaders().get("x-death");
                assertThat(xDeath).hasSize(1);
                Map<?, ?> death = (Map<?, ?>) xDeath.get(0);
                assertThat(String.valueOf(death.get("queue"))).isEqualTo(queue);
                assertThat(String.valueOf(death.get("reason"))).isEqualTo("rejected");
                assertThat(String.valueOf(death.get("exchange"))).isEqualTo(exchange);
                assertThat(((Number) death.get("count")).longValue()).isEqualTo(1L);
            }
        }
        assertThat(copies).as("dead-letter copies").isPositive();
        assertAllQueuesEmpty();
    }

    // =====================================================================  helpers

    @FunctionalInterface
    interface ChannelOperation {
        void run(Channel channel) throws Exception;
    }

    /** Publishes with confirms and the mandatory flag; returns routing keys the broker returned as unroutable. */
    private static List<String> publishAllowed(String user, String exchange, Collection<String> routingKeys)
            throws Exception {
        List<String> returned = java.util.Collections.synchronizedList(new ArrayList<>());
        try (Channel channel = CONNECTIONS.get(user).createChannel()) {
            channel.addReturnListener(message -> returned.add(message.getRoutingKey()));
            channel.confirmSelect();
            for (String routingKey : routingKeys) {
                channel.basicPublish(exchange, routingKey, true, MessageProperties.PERSISTENT_TEXT_PLAIN,
                        body(routingKey));
            }
            channel.waitForConfirmsOrDie(CONFIRM_TIMEOUT_MILLIS);
        }
        return List.copyOf(returned);
    }

    private static void assertPublishRefused(String user, String exchange, String routingKey) throws Exception {
        assertAccessRefused(CONNECTIONS.get(user), user + " publish '" + routingKey + "' via '" + exchange + "'",
                channel -> {
                    channel.confirmSelect();
                    channel.basicPublish(exchange, routingKey, true, MessageProperties.PERSISTENT_TEXT_PLAIN,
                            body(routingKey));
                    channel.waitForConfirmsOrDie(CONFIRM_TIMEOUT_MILLIS);
                });
    }

    /** The broker must close the channel with ACCESS_REFUSED (403); the connection must stay open. */
    private static void assertAccessRefused(Connection connection, String description, ChannelOperation operation)
            throws Exception {
        Channel channel = connection.createChannel();
        Throwable thrown = catchThrowable(() -> operation.run(channel));

        assertThat(thrown).as(description + ": the broker accepted an operation that must be refused").isNotNull();
        ShutdownSignalException closeReason = channel.getCloseReason();
        assertThat(closeReason).as(description + ": channel was not closed by the broker").isNotNull();
        assertThat(closeReason.isHardError()).as(description).isFalse();
        assertThat(closeReason.isInitiatedByApplication()).as(description).isFalse();
        assertThat(closeReason.getReason()).isInstanceOfSatisfying(AMQP.Channel.Close.class, close ->
                assertThat(close.getReplyCode()).as(description + ": " + close.getReplyText())
                        .isEqualTo(AMQP.ACCESS_REFUSED));
        assertThat(connection.isOpen()).as(description + ": connection must survive a channel-level refusal").isTrue();
    }

    private static List<String> drain(String user, String queue) throws Exception {
        List<String> routingKeys = new ArrayList<>();
        try (Channel channel = CONNECTIONS.get(user).createChannel()) {
            GetResponse response;
            while ((response = channel.basicGet(queue, true)) != null) {
                routingKeys.add(response.getEnvelope().getRoutingKey());
            }
        }
        return routingKeys;
    }

    /** Places one message directly in {@code queue} using the administrative identity. */
    private static void seed(String queue) throws Exception {
        try (Channel channel = admin.createChannel()) {
            channel.confirmSelect();
            channel.basicPublish(DEFAULT_EXCHANGE, queue, true, MessageProperties.PERSISTENT_TEXT_PLAIN, body("seed"));
            channel.waitForConfirmsOrDie(CONFIRM_TIMEOUT_MILLIS);
        }
    }

    private static long messageCount(String queue) throws Exception {
        try (Channel channel = admin.createChannel()) {
            return channel.queueDeclarePassive(queue).getMessageCount();
        }
    }

    private static void assertAllQueuesEmpty() throws Exception {
        for (String queue : allQueues()) {
            assertThat(messageCount(queue)).as("unexpected message in " + queue).isZero();
        }
    }

    private static void assertTopologyUnchanged() throws Exception {
        List<Binding> bindings = broker.managementJson("/api/bindings/" + VHOST, new TypeReference<>() { });
        List<String> explicitBindings = bindings.stream()
                .filter(binding -> !binding.source().isEmpty()) // implicit default-exchange bindings
                .map(binding -> binding.source() + " -> " + binding.destination() + " [" + binding.routingKey() + "]")
                .toList();
        List<String> expected = BrokerDefinitions.loadTopology().bindings().stream()
                .map(binding -> binding.source() + " -> " + binding.destination() + " [" + binding.routingKey() + "]")
                .toList();
        assertThat(explicitBindings).containsExactlyInAnyOrderElementsOf(expected);

        List<Exchange> exchanges = broker.managementJson("/api/exchanges/" + VHOST, new TypeReference<>() { });
        assertThat(exchanges).extracting(Exchange::name)
                .filteredOn(name -> !name.isEmpty() && !name.startsWith("amq."))
                .containsExactlyInAnyOrderElementsOf(EXCHANGES);
        List<ManagementQueue> queues = broker.managementJson("/api/queues/" + VHOST, new TypeReference<>() { });
        assertThat(queues).extracting(ManagementQueue::name).containsExactlyInAnyOrderElementsOf(allQueues());
    }

    private static byte[] body(String routingKey) {
        return ("{\"test\":\"authorization\",\"routingKey\":\"" + routingKey + "\"}").getBytes(StandardCharsets.UTF_8);
    }

    private static List<String> concat(List<String> first, List<String> second) {
        return Stream.concat(first.stream(), second.stream()).toList();
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record ManagementUser(String name, Object tags) {
        /** RabbitMQ 4.x returns tags as a list; older versions used a comma-separated string. */
        List<String> tagList() {
            if (tags instanceof List<?> list) {
                return list.stream().map(String::valueOf).toList();
            }
            String text = tags == null ? "" : tags.toString().strip();
            return text.isEmpty() ? List.of() : List.of(text.split(","));
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record ManagementQueue(String name) {
    }
}
