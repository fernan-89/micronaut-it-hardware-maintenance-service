package com.thinklab.application.usecase;

import com.thinklab.application.dto.request.TriageWorkOrderRequest;
import com.thinklab.domain.exception.WorkOrderNotFoundException;
import com.thinklab.domain.repository.WorkOrderRepository;
import jakarta.inject.Singleton;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

import java.util.UUID;

/**
 * Use Case for WorkOrder triage (BIAN Behavior Qualifier: {@code triage}). The deadlines come from the chosen
 * {@link com.thinklab.domain.model.WorkOrder.Priority} and from the working time of the company ({@link WorkOrderDeadlines}, ADR-037), and are handed
 * already worked out to the pure domain method.
 */
@Singleton
public class TriageWorkOrderUseCase {

    private static final Logger log = LoggerFactory.getLogger(TriageWorkOrderUseCase.class);

    private final WorkOrderRepository workOrderRepository;
    private final WorkOrderDeadlines deadlines;

    public TriageWorkOrderUseCase(WorkOrderRepository workOrderRepository, WorkOrderDeadlines deadlines) {
        this.workOrderRepository = workOrderRepository;
        this.deadlines = deadlines;
    }

    public Mono<Void> execute(UUID id, UUID organisationId, TriageWorkOrderRequest request, String executor) {
        log.info("[USE CASE] Triaging WorkOrder ID: {} with priority: {}", id, request.priority());

        return workOrderRepository.findById(id, organisationId)
                .switchIfEmpty(Mono.error(new WorkOrderNotFoundException(id)))
                .flatMap(workOrder -> deadlines.triage(workOrder, request.priority(), executor).flatMap(entry -> workOrderRepository.updateDeadlines(workOrder, entry)));
    }
}
