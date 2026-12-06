package com.dcp.order.domain;

import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Intent validation (PROJECT_SPEC.md §6.8.3, checks V1–V5): automatic resolution, and any command
 * derived from a saga, is allowed only when the persisted intent is coherent. Pure: the caller
 * supplies the rows it read under the order lock.
 */
public final class IntentValidation {

    private IntentValidation() {
    }

    /** The persisted intent of one saga, as read (§6.2.3). */
    public record SagaIntent(UUID id, SagaType type, Trigger trigger, String targetOutcome, SagaStatus status,
                             Step.Stage currentStep, UUID predecessorId) {
    }

    private static final List<Step> PLACEMENT_FORWARD = List.of(Step.RESERVE_INVENTORY, Step.AUTHORIZE_PAYMENT,
            Step.COMMIT_INVENTORY, Step.CAPTURE_PAYMENT);

    private static final Map<SagaType, Set<Step>> ALLOWED_STEPS = Map.of(
            SagaType.PLACEMENT, EnumSet.of(Step.FENCE_INVENTORY, Step.FENCE_PAYMENT, Step.RESERVE_INVENTORY,
                    Step.AUTHORIZE_PAYMENT, Step.COMMIT_INVENTORY, Step.CAPTURE_PAYMENT),
            SagaType.CANCELLATION, EnumSet.of(Step.FENCE_INVENTORY, Step.FENCE_PAYMENT, Step.RELEASE_INVENTORY,
                    Step.RESTOCK_INVENTORY, Step.VOID_PAYMENT, Step.REFUND_PAYMENT),
            SagaType.REFUND, EnumSet.of(Step.FENCE_INVENTORY, Step.FENCE_PAYMENT, Step.REFUND_PAYMENT,
                    Step.RESTOCK_INVENTORY));

    private static final Map<Step.Stage, OrderStatus> PLACEMENT_STAGE_STATE = Map.of(
            Step.Stage.FENCE_PARTICIPANTS, OrderStatus.PENDING,
            Step.Stage.RESERVE_INVENTORY, OrderStatus.PENDING,
            Step.Stage.AUTHORIZE_PAYMENT, OrderStatus.INVENTORY_RESERVED,
            Step.Stage.COMMIT_INVENTORY, OrderStatus.PAYMENT_AUTHORIZED,
            Step.Stage.CAPTURE_PAYMENT, OrderStatus.INVENTORY_COMMITTED);

    /**
     * @param caseSagaId  the case's {@code saga_id}
     * @param active      every active saga of the order
     * @param saga        the case's saga
     * @param predecessor its predecessor, if any
     * @param steps       the saga's steps
     * @param order       the order's state
     * @return the first failed check ({@code V1}…{@code V5} with a detail), or empty when intent is valid
     */
    public static Optional<String> validate(UUID caseSagaId, List<SagaIntent> active, SagaIntent saga,
                                            SagaIntent predecessor, Map<Step, StepStatus> steps, OrderStatus order) {
        if (active.size() != 1 || saga == null || !active.getFirst().id().equals(caseSagaId)
                || !saga.id().equals(caseSagaId) || saga.status() != SagaStatus.SUSPENDED) {
            return Optional.of("V1: the case's saga is not the order's single suspended saga");
        }
        return validateIntent(saga, predecessor, steps, order);
    }

    /**
     * V2–V5 for a saga about to derive a command or apply a reply (F28: "intent validation in any
     * handler, scheduler, or run"); V1 is the reconciliation-only claim check.
     */
    public static Optional<String> validateIntent(SagaIntent saga, SagaIntent predecessor, Map<Step, StepStatus> steps,
                                                  OrderStatus order) {
        Optional<String> v2 = intentAndSuccession(saga, predecessor);
        if (v2.isPresent()) {
            return v2;
        }
        if (!owns(saga, order)) {
            return Optional.of("V3: order state " + order + " is not owned by " + saga.type());
        }
        Optional<String> v4 = stepsMatchCatalogue(saga, steps);
        if (v4.isPresent()) {
            return v4;
        }
        if (saga.type() == SagaType.PLACEMENT && PLACEMENT_STAGE_STATE.get(saga.currentStep()) != order) {
            return Optional.of("V5: order " + order + " does not match placement step " + saga.currentStep());
        }
        return Optional.empty();
    }

    /** V2: known type/trigger/target combination and a §6.2.2 predecessor chain. */
    static Optional<String> intentAndSuccession(SagaIntent saga, SagaIntent predecessor) {
        if (saga.type() == null || saga.trigger() == null || !saga.type().targetOutcome().equals(saga.targetOutcome())) {
            return Optional.of("V2: unknown or inconsistent type/target");
        }
        boolean valid = switch (saga.type()) {
            case PLACEMENT -> saga.trigger() == Trigger.ORDER_PLACED && saga.predecessorId() == null;
            case CANCELLATION -> predecessor != null && predecessor.id().equals(saga.predecessorId())
                    && cancellationPredecessorValid(saga.trigger(), predecessor);
            case REFUND -> switch (saga.trigger()) {
                case ADMIN_REFUND -> predecessor != null && predecessor.id().equals(saga.predecessorId())
                        && predecessor.type() == SagaType.PLACEMENT
                        && (predecessor.status() == SagaStatus.COMPLETED || predecessor.status() == SagaStatus.QUARANTINED);
                case INVARIANT_REPAIR, OPERATOR_ASSIGNED -> saga.predecessorId() == null
                        || (predecessor != null && predecessor.status().isFinal());
                default -> false;
            };
        };
        return valid ? Optional.empty() : Optional.of("V2: trigger " + saga.trigger() + " with this predecessor is not a "
                + "valid " + saga.type() + " succession");
    }

    private static boolean cancellationPredecessorValid(Trigger trigger, SagaIntent predecessor) {
        return switch (trigger) {
            case INVARIANT_REPAIR -> predecessor.status() == SagaStatus.COMPLETED;
            case OPERATOR_ASSIGNED -> predecessor.status() == SagaStatus.QUARANTINED;
            case ORDER_PLACED, ADMIN_REFUND -> false;
            default -> predecessor.type() == SagaType.PLACEMENT && predecessor.status() == SagaStatus.HANDED_OFF;
        };
    }

    /** V3: the order state belongs to the saga type (repairs and assignments may hold the final state). */
    static boolean owns(SagaIntent saga, OrderStatus order) {
        boolean repairs = saga.trigger() == Trigger.INVARIANT_REPAIR || saga.trigger() == Trigger.OPERATOR_ASSIGNED;
        return switch (saga.type()) {
            case PLACEMENT -> OrderStatus.HANDOFF_SOURCES.contains(order);
            case CANCELLATION -> order == OrderStatus.CANCELLING || (repairs && order == OrderStatus.CANCELLED);
            case REFUND -> order == OrderStatus.REFUND_PENDING || (repairs && order == OrderStatus.REFUNDED);
        };
    }

    /** V4: steps belong to the type, succeed in catalogue order, and {@code current_step} matches. */
    static Optional<String> stepsMatchCatalogue(SagaIntent saga, Map<Step, StepStatus> steps) {
        for (Step step : steps.keySet()) {
            if (!ALLOWED_STEPS.get(saga.type()).contains(step)) {
                return Optional.of("V4: step " + step + " does not belong to a " + saga.type() + " saga");
            }
        }
        boolean fenced = steps.get(Step.FENCE_INVENTORY) == StepStatus.SUCCEEDED
                && steps.get(Step.FENCE_PAYMENT) == StepStatus.SUCCEEDED;
        boolean business = steps.keySet().stream().anyMatch(s -> s.stage() != Step.Stage.FENCE_PARTICIPANTS);
        if (business && !fenced) {
            return Optional.of("V4: a business step exists before both fences succeeded");
        }
        if (!fenced) {
            return saga.currentStep() == Step.Stage.FENCE_PARTICIPANTS ? Optional.empty()
                    : Optional.of("V4: current_step " + saga.currentStep() + " before both fences succeeded");
        }
        if (saga.type() != SagaType.PLACEMENT) {
            Step.Stage expected = saga.type() == SagaType.REFUND ? Step.Stage.REFUND_AND_RESTOCK : Step.Stage.COMPENSATE;
            return saga.currentStep() == expected ? Optional.empty()
                    : Optional.of("V4: current_step " + saga.currentStep() + " for a fenced " + saga.type());
        }
        Step.Stage expected = Step.Stage.RESERVE_INVENTORY;
        boolean predecessorsSucceeded = true;
        for (Step step : PLACEMENT_FORWARD) {
            StepStatus status = steps.get(step);
            if (status == null) {
                break;
            }
            if (!predecessorsSucceeded) {
                return Optional.of("V4: " + step + " recorded after an unsucceeded predecessor");
            }
            expected = step.stage();
            if (status != StepStatus.SUCCEEDED) {
                predecessorsSucceeded = false;
            } else {
                int next = PLACEMENT_FORWARD.indexOf(step) + 1;
                if (next < PLACEMENT_FORWARD.size()) {
                    expected = PLACEMENT_FORWARD.get(next).stage();
                }
            }
        }
        return saga.currentStep() == expected ? Optional.empty()
                : Optional.of("V4: current_step " + saga.currentStep() + " but the earliest open step is " + expected);
    }
}
