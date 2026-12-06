package com.dcp.order.domain;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The reconciliation decision matrices (PROJECT_SPEC.md §6.8.4), as one pure function of the
 * persisted saga, its (reconstructed) step facts and the two participant states. Generation (C0),
 * intent (C1) and reachability (C2) are checked by the caller before this runs; C3 and C4 are the
 * first checks here. Every cell of every matrix is named in the returned decision.
 */
public final class ReconciliationMatrix {

    private ReconciliationMatrix() {
    }

    /**
     * @param type                    persisted {@code saga_type}
     * @param repair                  the saga repairs an already-final order (trigger
     *                                {@code INVARIANT_REPAIR}/{@code OPERATOR_ASSIGNED} on a final order)
     * @param order                   order state
     * @param steps                   this saga's steps, with outcomes proposed from exact receipts applied
     * @param everIssued              steps issued by any saga of this order (C4)
     * @param payment                 payment state, null for none
     * @param reservation             reservation state, null for none
     * @param preCommitDeadlinePassed placement window passed (database time)
     * @param leaseSufficient         remaining lease ≥ required-commit-lease (§6.7.2)
     * @param captureMatchesOrder     payment amount/currency and reservation lines equal the order's
     * @param otherSagaExisted        any other saga ever existed for this order
     */
    public record Facts(SagaType type, boolean repair, OrderStatus order, Map<Step, StepStatus> steps,
                        Set<Step> everIssued, String payment, String reservation, boolean preCommitDeadlinePassed,
                        boolean leaseSufficient, boolean captureMatchesOrder, boolean otherSagaExisted) {

        public Facts {
            steps = steps.isEmpty() ? new EnumMap<>(Step.class) : new EnumMap<>(steps);
            everIssued = Set.copyOf(everIssued);
        }

        StepStatus step(Step step) {
            return steps.get(step);
        }

        boolean succeeded(Step step) {
            return steps.get(step) == StepStatus.SUCCEEDED;
        }

        boolean issued(Step step) {
            return everIssued.contains(step);
        }
    }

    public enum Kind {
        /** Saga completes at its target (or {@code REJECTED} for a placement); no command. */
        COMPLETE,
        /** Saga resumes ({@code RUNNING}) with the listed commands. */
        RESUME,
        /** Placement hands off to cancellation ({@code RECONCILIATION_DECISION}). */
        HANDOFF,
        /** No command; case {@code AWAITING_OPERATOR} with {@code INTENT_CONFLICT}. */
        CONFLICT,
        /** Saga stays suspended; case {@code AWAITING_OPERATOR} ({@code REFUND_FAILED}); commands "+ operator". */
        AWAIT_OPERATOR
    }

    /**
     * @param orderAtApply placement only: the state the order is advanced to at apply (V5)
     * @param outcome      for {@code COMPLETE}: the final order state
     */
    public record Decision(Kind kind, String cell, List<Step> commands, OrderStatus orderAtApply,
                           OrderStatus outcome) {

        public Decision {
            commands = List.copyOf(commands);
        }

        static Decision complete(String cell, OrderStatus outcome) {
            return new Decision(Kind.COMPLETE, cell, List.of(), null, outcome);
        }

        static Decision resume(String cell, OrderStatus orderAtApply, Step... commands) {
            return new Decision(Kind.RESUME, cell, List.of(commands), orderAtApply, null);
        }

        static Decision handoff(String cell) {
            return new Decision(Kind.HANDOFF, cell, List.of(), null, null);
        }

        static Decision conflict(String cell) {
            return new Decision(Kind.CONFLICT, cell, List.of(), null, null);
        }

        static Decision awaitOperator(String cell, List<Step> commands) {
            return new Decision(Kind.AWAIT_OPERATOR, cell, commands, null, null);
        }

        public String caseReason() {
            return switch (kind) {
                case CONFLICT -> "INTENT_CONFLICT";
                case AWAIT_OPERATOR -> "REFUND_FAILED";
                default -> null;
            };
        }
    }

    // Payment groups (§6.8.4).
    static final Set<String> P0 = Set.of("DECLINED", "VOIDED", "EXPIRED");
    static final String PA = "AUTHORIZED";
    static final String PC = "CAPTURED";
    static final String PRP = "REFUND_PENDING";
    static final String PRF = "REFUND_FAILED";
    static final String PRD = "REFUNDED";

    // Reservation groups.
    static final String RF = "FAILED";
    static final String RR = "RESERVED";
    static final Set<String> RX = Set.of("RELEASED", "EXPIRED");
    static final String RC = "COMMITTED";
    static final String RS = "RESTOCKED";

    public static Decision decide(Facts f) {
        String c3 = contradictedStep(f);
        if (c3 != null) {
            return Decision.conflict("C3:" + c3);
        }
        String c4 = unissuedEffect(f);
        if (c4 != null) {
            return Decision.conflict("C4:" + c4);
        }
        return switch (f.type()) {
            case PLACEMENT -> placement(f);
            case CANCELLATION -> cancellation(f);
            case REFUND -> refund(f);
        };
    }

    // ---- pre-checks -------------------------------------------------------------------------

    /** C3: a step recorded {@code SUCCEEDED} whose effect the participant does not show. */
    static String contradictedStep(Facts f) {
        String p = f.payment();
        String r = f.reservation();
        if (f.succeeded(Step.RESERVE_INVENTORY) && (r == null || RF.equals(r))) {
            return "RESERVE_INVENTORY";
        }
        if (f.succeeded(Step.AUTHORIZE_PAYMENT) && (p == null || "DECLINED".equals(p))) {
            return "AUTHORIZE_PAYMENT";
        }
        if (f.succeeded(Step.COMMIT_INVENTORY) && !(RC.equals(r) || RS.equals(r))) {
            return "COMMIT_INVENTORY";
        }
        if (f.succeeded(Step.CAPTURE_PAYMENT) && !(PC.equals(p) || isRefundState(p))) {
            return "CAPTURE_PAYMENT";
        }
        if (f.succeeded(Step.VOID_PAYMENT) && (PA.equals(p) || PC.equals(p) || isRefundState(p))) {
            return "VOID_PAYMENT";
        }
        if (f.succeeded(Step.RELEASE_INVENTORY) && (RR.equals(r) || RC.equals(r))) {
            return "RELEASE_INVENTORY";
        }
        if (f.succeeded(Step.RESTOCK_INVENTORY) && !RS.equals(r)) {
            return "RESTOCK_INVENTORY";
        }
        if (f.succeeded(Step.REFUND_PAYMENT) && !PRD.equals(p)) {
            return "REFUND_PAYMENT";
        }
        return null;
    }

    /** C4: the participant shows an effect of a command no saga of this order ever issued. */
    static String unissuedEffect(Facts f) {
        String p = f.payment();
        String r = f.reservation();
        if (p != null) {
            boolean tombstone = "VOIDED".equals(p) && f.issued(Step.VOID_PAYMENT);
            if (!tombstone && !f.issued(Step.AUTHORIZE_PAYMENT)) {
                return "payment-without-authorize";
            }
            if ((PC.equals(p) || isRefundState(p)) && !f.issued(Step.CAPTURE_PAYMENT)) {
                return "capture-without-command";
            }
            if (isRefundState(p) && !f.issued(Step.REFUND_PAYMENT)) {
                return "refund-without-command";
            }
        }
        if (r != null) {
            boolean tombstone = "RELEASED".equals(r) && f.issued(Step.RELEASE_INVENTORY);
            if (!tombstone && !f.issued(Step.RESERVE_INVENTORY)) {
                return "reservation-without-reserve";
            }
            if ((RC.equals(r) || RS.equals(r)) && !f.issued(Step.COMMIT_INVENTORY)) {
                return "commit-without-command";
            }
            if (RS.equals(r) && !f.issued(Step.RESTOCK_INVENTORY)) {
                return "restock-without-command";
            }
        }
        return null;
    }

    // ---- PLACEMENT (L1–L23) -----------------------------------------------------------------

    private static Decision placement(Facts f) {
        String p = f.payment();
        String r = f.reservation();
        if (p == null || P0.contains(p)) {
            boolean none = p == null;
            if (r == null) {
                if (!none) {
                    return Decision.conflict("L3");
                }
                if (f.step(Step.RESERVE_INVENTORY) == StepStatus.IN_FLIGHT && !f.preCommitDeadlinePassed()) {
                    return forward(f, "L1", OrderStatus.PENDING, Step.RESERVE_INVENTORY);
                }
                return Decision.handoff("L2");
            }
            if (RF.equals(r)) {
                return none && !f.issued(Step.AUTHORIZE_PAYMENT) ? Decision.complete("L4", OrderStatus.REJECTED)
                        : Decision.conflict("L5");
            }
            if (RR.equals(r)) {
                StepStatus authorize = f.step(Step.AUTHORIZE_PAYMENT);
                boolean authorizeOutstanding = authorize == null || authorize == StepStatus.PENDING
                        || authorize == StepStatus.IN_FLIGHT;
                if (none && authorizeOutstanding && !f.preCommitDeadlinePassed()) {
                    // Only through a reserve this saga is proven to have made (§6.8.3.1).
                    return f.succeeded(Step.RESERVE_INVENTORY)
                            ? forward(f, "L6", OrderStatus.INVENTORY_RESERVED, Step.AUTHORIZE_PAYMENT)
                            : Decision.conflict("L6:unproven-reserve");
                }
                return Decision.handoff("L7");
            }
            if (RX.contains(r)) {
                return Decision.handoff("L8");
            }
            if (RC.equals(r)) {
                return "VOIDED".equals(p) || "EXPIRED".equals(p) ? Decision.handoff("L9") : Decision.conflict("L10");
            }
            return Decision.conflict("L11");
        }
        if (PA.equals(p)) {
            if (r == null || RF.equals(r)) {
                return Decision.conflict("L12");
            }
            if (RR.equals(r)) {
                StepStatus commit = f.step(Step.COMMIT_INVENTORY);
                if (commit != null && commit != StepStatus.PENDING) {
                    return f.succeeded(Step.AUTHORIZE_PAYMENT)
                            ? forward(f, "L14", OrderStatus.PAYMENT_AUTHORIZED, Step.COMMIT_INVENTORY)
                            : Decision.conflict("L14:unproven-authorize");
                }
                if (!f.preCommitDeadlinePassed() && f.leaseSufficient()) {
                    return f.succeeded(Step.AUTHORIZE_PAYMENT)
                            ? forward(f, "L13", OrderStatus.PAYMENT_AUTHORIZED, Step.COMMIT_INVENTORY)
                            : Decision.conflict("L13:unproven-authorize");
                }
                return Decision.handoff("L15");
            }
            if (RX.contains(r)) {
                return Decision.handoff("L16");
            }
            if (RC.equals(r)) {
                return f.succeeded(Step.COMMIT_INVENTORY)
                        ? forward(f, "L17", OrderStatus.INVENTORY_COMMITTED, Step.CAPTURE_PAYMENT)
                        : Decision.conflict("L17:unproven-commit");
            }
            return Decision.conflict("L18");
        }
        if (PC.equals(p)) {
            if (RC.equals(r)) {
                boolean proven = f.succeeded(Step.CAPTURE_PAYMENT) && f.succeeded(Step.COMMIT_INVENTORY);
                return proven && f.captureMatchesOrder() && !f.otherSagaExisted()
                        ? Decision.complete("L20", OrderStatus.CONFIRMED) : Decision.conflict("L21");
            }
            return RS.equals(r) ? Decision.conflict("L22") : Decision.conflict("L19");
        }
        return Decision.conflict("L23");
    }

    private static final List<OrderStatus> FORWARD = List.of(OrderStatus.PENDING, OrderStatus.INVENTORY_RESERVED,
            OrderStatus.PAYMENT_AUTHORIZED, OrderStatus.INVENTORY_COMMITTED);

    /** "Resume at X" moves the order only forward; an order already ahead is a conflict (§6.8.4). */
    private static Decision forward(Facts f, String cell, OrderStatus orderAtApply, Step command) {
        int at = FORWARD.indexOf(orderAtApply);
        int now = FORWARD.indexOf(f.order());
        if (now < 0 || now > at) {
            return Decision.conflict(cell + ":order-ahead");
        }
        return Decision.resume(cell, orderAtApply, command);
    }

    // ---- CANCELLATION (X1–X18) --------------------------------------------------------------

    private static Decision cancellation(Facts f) {
        String p = f.payment();
        String r = f.reservation();
        Step inventory = RR.equals(r) ? Step.RELEASE_INVENTORY : RC.equals(r) ? Step.RESTOCK_INVENTORY : null;
        int column = r == null || RF.equals(r) || RX.contains(r) || RS.equals(r) ? 0 : RR.equals(r) ? 1 : 2;
        int row;
        Step payment;
        if (p == null || P0.contains(p)) {
            row = 0;
            payment = null;
        } else if (PA.equals(p)) {
            row = 1;
            payment = Step.VOID_PAYMENT;
        } else if (PC.equals(p)) {
            row = 2;
            payment = Step.REFUND_PAYMENT;
        } else if (PRP.equals(p)) {
            row = 3;
            payment = Step.REFUND_PAYMENT;
        } else if (PRF.equals(p)) {
            row = 4;
            payment = null;
        } else {
            row = 5;
            payment = null;
        }
        String cell = "X" + (row * 3 + column + 1);
        List<Step> commands = new ArrayList<>(2);
        if (payment != null) {
            commands.add(payment);
        }
        if (inventory != null) {
            commands.add(inventory);
        }
        if (row == 4) {
            return Decision.awaitOperator(cell, commands);
        }
        if (commands.isEmpty()) {
            return Decision.complete(cell, OrderStatus.CANCELLED);
        }
        return new Decision(Kind.RESUME, cell, commands, null, null);
    }

    // ---- REFUND (Y1–Y10) --------------------------------------------------------------------

    private static Decision refund(Facts f) {
        String p = f.payment();
        String r = f.reservation();
        if (p == null || P0.contains(p) || PA.equals(p)) {
            return Decision.conflict("Y10");
        }
        if (!(RC.equals(r) || RS.equals(r))) {
            return Decision.conflict("Y9");
        }
        boolean restock = RC.equals(r);
        return switch (p) {
            case PC -> restock ? new Decision(Kind.RESUME, "Y1", List.of(Step.REFUND_PAYMENT, Step.RESTOCK_INVENTORY),
                    null, null) : new Decision(Kind.RESUME, "Y2", List.of(Step.REFUND_PAYMENT), null, null);
            case PRP -> restock ? new Decision(Kind.RESUME, "Y3", List.of(Step.REFUND_PAYMENT,
                    Step.RESTOCK_INVENTORY), null, null) : new Decision(Kind.RESUME, "Y4", List.of(Step.REFUND_PAYMENT),
                    null, null);
            case PRF -> restock ? Decision.awaitOperator("Y5", List.of(Step.RESTOCK_INVENTORY))
                    : Decision.awaitOperator("Y6", List.of());
            default -> restock ? new Decision(Kind.RESUME, "Y7", List.of(Step.RESTOCK_INVENTORY), null, null)
                    : Decision.complete("Y8", OrderStatus.REFUNDED);
        };
    }

    static boolean isRefundState(String payment) {
        return PRP.equals(payment) || PRF.equals(payment) || PRD.equals(payment);
    }

    /**
     * Steps a successor derives from authoritative post-fence snapshots alone (§6.8.8 step 5, §6.8.6
     * repairs): the decision matrix of its type applied to the fenced participant states. Used when
     * the predecessor's steps cannot or must not be trusted.
     */
    public static Decision fromSnapshots(SagaType type, boolean repair, OrderStatus order, String payment,
                                         String reservation) {
        return switch (type) {
            case CANCELLATION -> cancellation(new Facts(type, repair, order, Map.of(), Set.of(), payment, reservation,
                    true, false, false, true));
            case REFUND -> refund(new Facts(type, repair, order, Map.of(), Set.of(), payment, reservation, true,
                    false, false, true));
            case PLACEMENT -> throw new IllegalArgumentException("A placement is never derived from snapshots");
        };
    }
}
