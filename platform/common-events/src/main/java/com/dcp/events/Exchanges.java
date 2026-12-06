package com.dcp.events;

/** Exchange names declared centrally in infra/docker/rabbitmq/topology.json (§7.1). */
public final class Exchanges {

    public static final String COMMANDS = "commerce.commands";
    public static final String REPLIES = "commerce.replies";
    public static final String EVENTS = "commerce.events";

    private Exchanges() {
    }
}
