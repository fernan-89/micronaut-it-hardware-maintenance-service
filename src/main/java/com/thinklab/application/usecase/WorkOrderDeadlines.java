package com.thinklab.application.usecase;

import com.thinklab.domain.model.SlaClock;
import com.thinklab.domain.model.WorkOrder;
import com.thinklab.domain.model.WorkOrder.Priority;
import com.thinklab.domain.model.WorkOrder.WorkOrderAuditEntry;
import com.thinklab.domain.port.WorkingTimePort;
import jakarta.inject.Singleton;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;

/**
 * The deadlines of a work order in the working time of the company (ADR-037). The place of the asset says which calendar counts. With the calendar turned
 * off, they run on the clock of the wall and never stop.
 */
@Singleton
public class WorkOrderDeadlines {

    private final WorkingTimePort workingTime;

    public WorkOrderDeadlines(WorkingTimePort workingTime) {
        this.workingTime = workingTime;
    }

    Mono<WorkOrderAuditEntry> triage(WorkOrder workOrder, Priority priority, String executor) {
        Instant now = Instant.now();
        Instant response = now.plus(priority.responseTarget());
        Instant resolution = now.plus(priority.resolutionTarget());
        return workingTime.dueDates(workOrder.getOrganisationId(), now, List.of(priority.responseTarget(), priority.resolutionTarget()), priority.name(), workOrder.getAssetId())
                .map(given -> {
                    WorkOrderAuditEntry entry = workOrder.triage(priority, given.dueAt().get(0), given.dueAt().get(1), executor);
                    workOrder.withSlaClock(SlaClock.running(given.calendarId()));
                    return entry;
                })
                .switchIfEmpty(Mono.fromSupplier(() -> workOrder.triage(priority, response, resolution, executor)));
    }

    /** For one just resumed: what was left of the resolution target when the repair stopped is what is left now. */
    Mono<WorkOrder> resume(WorkOrder workOrder) {
        SlaClock clock = workOrder.getSlaClock();
        return workingTime.resumed(workOrder.getOrganisationId(), workOrder.getSlaResolutionDueAt(), clock.waits().getLast(), clock.calendarId())
                .doOnNext(workOrder::moveResolutionDueAt).thenReturn(workOrder);
    }
}
