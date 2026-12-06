package com.dcp.notification.delivery;

/** Delivers one message or throws {@link DeliveryException}. */
public interface Notifier {

    void deliver(Message message);
}
