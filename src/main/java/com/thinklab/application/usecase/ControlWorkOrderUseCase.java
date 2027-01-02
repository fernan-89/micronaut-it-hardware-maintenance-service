package com.thinklab.application.usecase;

import com.thinklab.domain.exception.WorkOrderNotFoundException;
import com.thinklab.domain.model.WorkOrder;
import com.thinklab.domain.model.WorkOrder.WorkOrderAuditEntry;
import com.thinklab.domain.repository.WorkOrderRepository;
import jakarta.inject.Singleton;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

import java.util.UUID;

/**
 * Use Case governing every WorkOrder transition that changes status alone - no extra data, no side
 * effect (start/pass are their own use cases: they also publish an outbox event). Waiting for parts stops the
 * clock of the deadlines, and resuming moves them (ADR-037). Mirrors the Asset
 * Registry's {@code ControlAssetUseCase} dispatch-by-enum shape.
 */
@Singleton
public class ControlWorkOrderUseCase {

    private static final Logger log = LoggerFactory.getLogger(ControlWorkOrderUseCase.class);

    private final WorkOrderRepository workOrderRepository;
    private final WorkOrderDeadlines deadlines;

    public ControlWorkOrderUseCase(WorkOrderRepository workOrderRepository, WorkOrderDeadlines deadlines) {
        this.workOrderRepository = workOrderRepository;
        this.deadlines = deadlines;
    }

    public Mono<Void> execute(UUID id, UUID organisationId, Action action, String executor) {
        log.info("[USE CASE] Controlling WorkOrder lifecycle: {} for ID: {}", action, id);

        return workOrderRepository.findById(id, organisationId)
                .switchIfEmpty(Mono.error(new WorkOrderNotFoundException(id)))
                .flatMap(workOrder -> {
                    WorkOrderAuditEntry entry = action.apply(workOrder, executor);
                    if (!action.touchesTheClock || workOrder.getSlaClock() == null) {
                        return workOrderRepository.updateStatus(id, workOrder.getStatus(), entry);
                    }
                    Mono<WorkOrder> settled = action == Action.RESUME ? deadlines.resume(workOrder) : Mono.just(workOrder);
                    return settled.flatMap(ready -> workOrderRepository.updateDeadlines(ready, entry));
                });
    }

    public enum Action {
        SCHEDULE(false) {
            @Override WorkOrderAuditEntry apply(WorkOrder workOrder, String executor) { return workOrder.schedule(executor); }
        },
        AWAIT_PARTS(true) {
            @Override WorkOrderAuditEntry apply(WorkOrder workOrder, String executor) { return workOrder.awaitParts(executor); }
        },
        RESUME(true) {
            @Override WorkOrderAuditEntry apply(WorkOrder workOrder, String executor) { return workOrder.resume(executor); }
        },
        FAIL(false) {
            @Override WorkOrderAuditEntry apply(WorkOrder workOrder, String executor) { return workOrder.fail(executor); }
        },
        CLOSE(false) {
            @Override WorkOrderAuditEntry apply(WorkOrder workOrder, String executor) { return workOrder.close(executor); }
        },
        REOPEN(false) {
            @Override WorkOrderAuditEntry apply(WorkOrder workOrder, String executor) { return workOrder.reopen(executor); }
        },
        CANCEL(false) {
            @Override WorkOrderAuditEntry apply(WorkOrder workOrder, String executor) { return workOrder.cancel(executor); }
        };

        /** Whether the deadlines stop or run again with it (ADR-037). */
        private final boolean touchesTheClock;

        Action(boolean touchesTheClock) {
            this.touchesTheClock = touchesTheClock;
        }

        abstract WorkOrderAuditEntry apply(WorkOrder workOrder, String executor);
    }
}
