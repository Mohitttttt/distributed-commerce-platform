package com.dcp.messaging.broker;

import static com.dcp.messaging.broker.MessagingContract.VHOST;

import com.dcp.messaging.broker.BrokerDefinitions.AccessControl;
import com.dcp.messaging.broker.BrokerDefinitions.ApplicationUser;
import com.dcp.messaging.broker.BrokerDefinitions.TopicPermission;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeoutException;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.containers.ExecConfig;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Single-use RabbitMQ broker for authorization tests: the pinned image, the committed
 * {@code rabbitmq.conf}, and the committed topology and access-control matrix applied the same way
 * the provisioning script will apply them (rabbitmqctl, passwords on standard input).
 *
 * <p>All credentials are random per run and never logged.
 */
public final class RabbitMqBroker {

    static final int AMQP_PORT = 5672;
    static final int MANAGEMENT_PORT = 15672;
    private static final String TOPOLOGY_IN_CONTAINER = "/tmp/dcp/topology.json";
    private static final int READABLE_BY_ALL = 0644;
    /** Same hard limit as the rabbitmq service in docker-compose.yml (gate G7 measures under it). */
    static final long MEMORY_LIMIT_BYTES = 512L * 1024 * 1024;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final GenericContainer<?> container;
    private final AccessControl accessControl;
    private final String adminUser = "dcp-it-admin";
    private final String adminPassword = randomPassword();
    private final Map<String, String> applicationPasswords = new LinkedHashMap<>();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    private RabbitMqBroker() {
        this.accessControl = BrokerDefinitions.loadAccessControl();
        this.container = new GenericContainer<>(DockerImageName.parse(RabbitMqTestImage.IMAGE))
                .withExposedPorts(AMQP_PORT, MANAGEMENT_PORT)
                .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig()
                        .withMemory(MEMORY_LIMIT_BYTES)
                        .withMemorySwap(MEMORY_LIMIT_BYTES))
                // Consumed by $(VAR) interpolation inside the committed rabbitmq.conf.
                .withEnv("RABBITMQ_ADMIN_USER", adminUser)
                .withEnv("RABBITMQ_ADMIN_PASSWORD", adminPassword)
                .withCopyFileToContainer(
                        MountableFile.forHostPath(RepositoryFiles.brokerConfigFile(), READABLE_BY_ALL),
                        "/etc/rabbitmq/rabbitmq.conf")
                .withCopyFileToContainer(
                        MountableFile.forHostPath(RepositoryFiles.topologyFile(), READABLE_BY_ALL),
                        TOPOLOGY_IN_CONTAINER)
                // Never poll with the CLI during boot: `docker exec` runs as root with HOME=/var/lib/rabbitmq,
                // so an early CLI call creates .erlang.cookie owned by root and the broker (user rabbitmq)
                // then fails with "eacces" (reproduced 2026-12-06). Wait for the broker's own log line.
                .waitingFor(Wait.forLogMessage(".*Server startup complete.*", 1)
                        .withStartupTimeout(Duration.ofMinutes(3)));
    }

    private static RabbitMqBroker shared;

    /**
     * One broker per test JVM (singleton container pattern, AGENTS.md §7) to bound memory and
     * start-up time. Testcontainers' resource reaper removes the container when the JVM exits; test
     * classes must leave every queue empty (they purge before each test).
     */
    public static synchronized RabbitMqBroker shared() throws IOException, InterruptedException {
        if (shared == null) {
            RabbitMqBroker broker = new RabbitMqBroker();
            broker.container.start();
            broker.provision();
            shared = broker;
        }
        return shared;
    }

    private void provision() throws IOException, InterruptedException {
        rabbitmqctl("import_definitions", TOPOLOGY_IN_CONTAINER);
        rabbitmqctl("set_permissions", "-p", VHOST, adminUser, ".*", ".*", ".*");
        for (ApplicationUser user : accessControl.applicationUsers()) {
            String password = randomPassword();
            addUserWithPasswordOnStdin(user.name(), password);
            rabbitmqctl("set_user_tags", user.name());
            rabbitmqctl("set_permissions", "-p", VHOST, user.name(),
                    user.permissions().configure(), user.permissions().write(), user.permissions().read());
            for (Map.Entry<String, TopicPermission> topic : user.topicPermissions().entrySet()) {
                rabbitmqctl("set_topic_permissions", "-p", VHOST, user.name(), topic.getKey(),
                        topic.getValue().write(), topic.getValue().read());
            }
            applicationPasswords.put(user.name(), password);
        }
    }

    /**
     * Mirrors the approved provisioning path: the password reaches {@code rabbitmqctl add_user} on
     * standard input (terminated by a single LF), never as a command-line argument. Inside this
     * throwaway container it travels via an exec environment variable to {@code printf}.
     */
    private void addUserWithPasswordOnStdin(String user, String password) throws IOException, InterruptedException {
        ExecConfig exec = ExecConfig.builder()
                .user("rabbitmq")
                .envVars(Map.of("DCP_USER", user, "DCP_PASSWORD", password))
                .command(new String[] {"sh", "-c", "printf '%s\\n' \"$DCP_PASSWORD\" | rabbitmqctl add_user \"$DCP_USER\""})
                .build();
        requireSuccess("add_user " + user, container.execInContainer(StandardCharsets.UTF_8, exec));
    }

    ExecResult rabbitmqctl(String... arguments) throws IOException, InterruptedException {
        String[] command = new String[arguments.length + 1];
        command[0] = "rabbitmqctl";
        System.arraycopy(arguments, 0, command, 1, arguments.length);
        ExecResult result = container.execInContainer(StandardCharsets.UTF_8,
                ExecConfig.builder().user("rabbitmq").command(command).build());
        return requireSuccess(arguments[0], result);
    }

    private static ExecResult requireSuccess(String step, ExecResult result) {
        if (result.getExitCode() != 0) {
            throw new IllegalStateException("rabbitmqctl " + step + " failed (exit " + result.getExitCode()
                    + "): " + result.getStderr());
        }
        return result;
    }

    public Connection connect(String applicationUser) throws IOException, TimeoutException {
        return connect(VHOST, applicationUser, applicationPasswords.get(applicationUser));
    }

    public Connection connectAsAdministrator() throws IOException, TimeoutException {
        return connect(VHOST, adminUser, adminPassword);
    }

    Connection connect(String vhost, String user, String password) throws IOException, TimeoutException {
        ConnectionFactory factory = new ConnectionFactory();
        factory.setHost(container.getHost());
        factory.setPort(container.getMappedPort(AMQP_PORT));
        factory.setVirtualHost(vhost);
        factory.setUsername(user);
        factory.setPassword(password);
        // Recovery would hide broker-initiated closures that the tests must observe.
        factory.setAutomaticRecoveryEnabled(false);
        factory.setTopologyRecoveryEnabled(false);
        return factory.newConnection("dcp-authorization-it:" + user);
    }

    public String host() {
        return container.getHost();
    }

    public int amqpPort() {
        return container.getMappedPort(AMQP_PORT);
    }

    public String adminUser() {
        return adminUser;
    }

    public String adminPassword() {
        return adminPassword;
    }

    public String passwordOf(String applicationUser) {
        return applicationPasswords.get(applicationUser);
    }

    String administratorUser() {
        return adminUser;
    }

    String administratorPassword() {
        return adminPassword;
    }

    int managementStatus(String path, String user, String password) throws IOException, InterruptedException {
        return managementGet(path, user, password).statusCode();
    }

    <T> T managementJson(String path, TypeReference<T> type) throws IOException, InterruptedException {
        HttpResponse<String> response = managementGet(path, adminUser, adminPassword);
        if (response.statusCode() != 200) {
            throw new IllegalStateException("GET " + path + " returned " + response.statusCode());
        }
        return JsonMapper.shared().readValue(response.body(), type);
    }

    private HttpResponse<String> managementGet(String path, String user, String password)
            throws IOException, InterruptedException {
        String credentials = Base64.getEncoder()
                .encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://" + container.getHost() + ":"
                        + container.getMappedPort(MANAGEMENT_PORT) + path))
                .header("Authorization", "Basic " + credentials)
                .timeout(Duration.ofSeconds(15))
                .GET()
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    /**
     * Random password that also exercises the characters most likely to be damaged on the
     * provisioning path: shell metacharacters, quotes and a space. Printable ASCII only: RabbitMQ
     * 4.4 fails to boot when {@code default_pass} (interpolated into rabbitmq.conf) contains a
     * character above U+00FF (observed: "Error transforming datatype for: default_pass").
     */
    private static String randomPassword() {
        byte[] bytes = new byte[18];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes) + "$ 'q\"!";
    }
}
