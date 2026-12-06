package com.dcp.events.payment;

import com.dcp.events.Exchanges;
import com.dcp.events.MessageContract;
import com.dcp.events.payment.PaymentMessages.AuthorizePayment;
import com.dcp.events.payment.PaymentMessages.CapturePayment;
import com.dcp.events.payment.PaymentMessages.FenceOrder;
import com.dcp.events.payment.PaymentMessages.OrderFenceRejected;
import com.dcp.events.payment.PaymentMessages.OrderFenced;
import com.dcp.events.payment.PaymentMessages.PaymentAuthorized;
import com.dcp.events.payment.PaymentMessages.PaymentCaptureFailed;
import com.dcp.events.payment.PaymentMessages.PaymentCaptured;
import com.dcp.events.payment.PaymentMessages.PaymentDeclined;
import com.dcp.events.payment.PaymentMessages.PaymentRefundFailed;
import com.dcp.events.payment.PaymentMessages.PaymentRefunded;
import com.dcp.events.payment.PaymentMessages.PaymentVoidRejected;
import com.dcp.events.payment.PaymentMessages.PaymentVoided;
import com.dcp.events.payment.PaymentMessages.RefundPayment;
import com.dcp.events.payment.PaymentMessages.StaleSagaCommandRejected;
import com.dcp.events.payment.PaymentMessages.VoidPayment;

/**
 * Wire identities of the payment messages. Command keys match order-service's topic permission;
 * reply keys match payment-service's (infra/docker/rabbitmq/access-control.json).
 */
public final class PaymentContracts {

    /** Aggregate used for reply ordering: all replies about one order are published in order. */
    public static final String REPLY_AGGREGATE = "PaymentOrder";

    public static final MessageContract<FenceOrder> FENCE_ORDER = command("FenceOrder", "payment.fence",
            FenceOrder.class);
    public static final MessageContract<AuthorizePayment> AUTHORIZE = command("AuthorizePayment",
            "payment.authorize", AuthorizePayment.class);
    public static final MessageContract<CapturePayment> CAPTURE = command("CapturePayment", "payment.capture",
            CapturePayment.class);
    public static final MessageContract<VoidPayment> VOID = command("VoidPayment", "payment.void", VoidPayment.class);
    public static final MessageContract<RefundPayment> REFUND = command("RefundPayment", "payment.refund",
            RefundPayment.class);

    public static final MessageContract<OrderFenced> ORDER_FENCED = reply("OrderFenced", "order.payment-fenced",
            OrderFenced.class);
    public static final MessageContract<OrderFenceRejected> ORDER_FENCE_REJECTED = reply("OrderFenceRejected",
            "order.payment-fence-rejected", OrderFenceRejected.class);
    public static final MessageContract<PaymentAuthorized> AUTHORIZED = reply("PaymentAuthorized",
            "order.payment-authorized", PaymentAuthorized.class);
    public static final MessageContract<PaymentDeclined> DECLINED = reply("PaymentDeclined", "order.payment-declined",
            PaymentDeclined.class);
    public static final MessageContract<PaymentCaptured> CAPTURED = reply("PaymentCaptured", "order.payment-captured",
            PaymentCaptured.class);
    public static final MessageContract<PaymentCaptureFailed> CAPTURE_FAILED = reply("PaymentCaptureFailed",
            "order.payment-capture-failed", PaymentCaptureFailed.class);
    public static final MessageContract<PaymentVoided> VOIDED = reply("PaymentVoided", "order.payment-voided",
            PaymentVoided.class);
    public static final MessageContract<PaymentVoidRejected> VOID_REJECTED = reply("PaymentVoidRejected",
            "order.payment-void-rejected", PaymentVoidRejected.class);
    public static final MessageContract<PaymentRefunded> REFUNDED = reply("PaymentRefunded", "order.payment-refunded",
            PaymentRefunded.class);
    public static final MessageContract<PaymentRefundFailed> REFUND_FAILED = reply("PaymentRefundFailed",
            "order.payment-refund-failed", PaymentRefundFailed.class);
    public static final MessageContract<StaleSagaCommandRejected> STALE_COMMAND_REJECTED = reply(
            "StaleSagaCommandRejected", "order.payment-stale-command-rejected", StaleSagaCommandRejected.class);

    private PaymentContracts() {
    }

    private static <T> MessageContract<T> command(String type, String key, Class<T> payload) {
        return new MessageContract<>(type, 1, Exchanges.COMMANDS, key, payload);
    }

    private static <T> MessageContract<T> reply(String type, String key, Class<T> payload) {
        return new MessageContract<>(type, 1, Exchanges.REPLIES, key, payload);
    }
}
