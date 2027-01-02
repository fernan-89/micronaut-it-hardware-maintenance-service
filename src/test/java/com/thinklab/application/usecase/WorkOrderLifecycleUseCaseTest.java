package com.thinklab.application.usecase;

import com.thinklab.application.dto.request.CompleteRepairRequest;
import com.thinklab.application.dto.request.EscalateWorkOrderRequest;
import com.thinklab.application.dto.request.PassQualityCheckRequest;
import com.thinklab.application.dto.request.TriageWorkOrderRequest;
import com.thinklab.application.mapper.WorkOrderMapper;
import com.thinklab.domain.exception.InvalidWorkOrderStatusException;
import com.thinklab.domain.exception.WorkOrderNotFoundException;
import com.thinklab.domain.model.SlaClock;
import com.thinklab.domain.model.WorkOrder;
import com.thinklab.domain.model.WorkOrder.Priority;
import com.thinklab.domain.model.WorkOrder.WorkOrderType;
import com.thinklab.domain.port.WorkingTimePort;
import com.thinklab.domain.port.WorkingTimePort.Deadlines;
import com.thinklab.domain.repository.WorkOrderRepository;
import com.thinklab.infrastructure.adapter.out.persistence.entity.WorkOrderDocument.WorkOrderPersistenceMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WorkOrderLifecycleUseCaseTest {

    @Mock private WorkOrderRepository workOrderRepository;
    @Mock private WorkingTimePort workingTime;
    @Mock private WorkOrderEventPublisher eventPublisher;

    private UUID organisationId;
    private UUID assetId;
    private UUID requesterId;
    private WorkOrder workOrder;
    private static final String EXECUTOR = "op-1";

    @BeforeEach
    void setUp() {
        organisationId = UUID.randomUUID();
        assetId = UUID.randomUUID();
        requesterId = UUID.randomUUID();
        workOrder = WorkOrder.createNew(UUID.randomUUID(), organisationId, assetId, requesterId, "t", "s",
                WorkOrderType.CORRECTIVE, null, null, EXECUTOR);
        lenient().when(workOrderRepository.findById(workOrder.getId(), workOrder.getOrganisationId())).thenReturn(Mono.just(workOrder));
    }

    // --- TriageWorkOrderUseCase ---

    @Test
    @DisplayName("triage: computes SLA due dates from the calendar port and persists them")
    void triageSuccess() {
        Instant responseDue = Instant.now().plusSeconds(3600);
        Instant resolutionDue = Instant.now().plusSeconds(14400);
        when(workingTime.dueDates(eq(organisationId), any(), eq(List.of(Priority.P1.responseTarget(), Priority.P1.resolutionTarget())), eq("P1"), eq(assetId)))
                .thenReturn(Mono.just(new Deadlines(null, List.of(responseDue, resolutionDue))));
        when(workOrderRepository.updateDeadlines(any(), any())).thenReturn(Mono.empty());
        TriageWorkOrderUseCase useCase = new TriageWorkOrderUseCase(workOrderRepository, new WorkOrderDeadlines(workingTime));

        StepVerifier.create(useCase.execute(workOrder.getId(), workOrder.getOrganisationId(), new TriageWorkOrderRequest(Priority.P1), EXECUTOR)).verifyComplete();
        verify(workOrderRepository).updateDeadlines(workOrder, workOrder.getAuditTrail().get(1));
        assertEquals(List.of(responseDue, resolutionDue, SlaClock.running(null)), List.of(workOrder.getSlaResponseDueAt(), workOrder.getSlaResolutionDueAt(), workOrder.getSlaClock()));
    }

    @Test
    @DisplayName("triage: with the calendar turned off the targets run on the clock of the wall, without a clock that stops")
    void triageOnTheWall() {
        when(workingTime.dueDates(any(), any(), any(), any(), any())).thenReturn(Mono.empty());
        when(workOrderRepository.updateDeadlines(any(), any())).thenReturn(Mono.empty());

        new TriageWorkOrderUseCase(workOrderRepository, new WorkOrderDeadlines(workingTime))
                .execute(workOrder.getId(), organisationId, new TriageWorkOrderRequest(Priority.P2), EXECUTOR).block();

        assertEquals(Duration.ofHours(4), Duration.between(workOrder.getSlaResponseDueAt(), workOrder.getSlaResolutionDueAt()));
        assertNull(workOrder.getSlaClock());
    }

    @Test
    @DisplayName("waiting for parts stops the clock, and resuming moves the resolution deadline to where the calendar says; both are stored with the status")
    void waitingForParts() {
        UUID calendar = UUID.randomUUID();
        Instant due = Instant.now().plusSeconds(14400);
        Instant moved = due.plusSeconds(3600);
        workOrder.triage(Priority.P1, Instant.now(), due, EXECUTOR);
        workOrder.withSlaClock(SlaClock.running(calendar));
        workOrder.schedule(EXECUTOR);
        workOrder.start(EXECUTOR);
        when(workOrderRepository.updateDeadlines(any(), any())).thenReturn(Mono.empty());
        when(workingTime.resumed(eq(organisationId), eq(due), any(), eq(calendar))).thenReturn(Mono.just(moved));
        ControlWorkOrderUseCase useCase = new ControlWorkOrderUseCase(workOrderRepository, new WorkOrderDeadlines(workingTime));

        useCase.execute(workOrder.getId(), organisationId, ControlWorkOrderUseCase.Action.AWAIT_PARTS, EXECUTOR).block();
        assertEquals(workOrder.getUpdatedAt(), WorkOrderMapper.toResponse(workOrder, true).slaPausedAt());
        useCase.execute(workOrder.getId(), organisationId, ControlWorkOrderUseCase.Action.RESUME, EXECUTOR).block();

        assertEquals(moved, workOrder.getSlaResolutionDueAt());
        assertNull(WorkOrderMapper.toResponse(workOrder, true).slaPausedAt());
        assertEquals(1, workOrder.getSlaClock().waits().size());
        assertEquals(workOrder.getSlaClock(), WorkOrderPersistenceMapper.toDomain(WorkOrderPersistenceMapper.toDocument(workOrder)).getSlaClock());
        verify(workOrderRepository, times(2)).updateDeadlines(eq(workOrder), any());
    }

    @Test
    @DisplayName("triage: not found surfaces WorkOrderNotFoundException")
    void triageNotFound() {
        UUID unknown = UUID.randomUUID();
        when(workOrderRepository.findById(unknown, organisationId)).thenReturn(Mono.empty());
        TriageWorkOrderUseCase useCase = new TriageWorkOrderUseCase(workOrderRepository, new WorkOrderDeadlines(workingTime));

        StepVerifier.create(useCase.execute(unknown, organisationId, new TriageWorkOrderRequest(Priority.P1), EXECUTOR)).expectError(WorkOrderNotFoundException.class).verify();
    }

    // --- ControlWorkOrderUseCase ---

    @Test
    @DisplayName("control: SCHEDULE requires TRIAGED first; an illegal source status surfaces the domain's 409")
    void controlIllegalTransition() {
        ControlWorkOrderUseCase useCase = new ControlWorkOrderUseCase(workOrderRepository, new WorkOrderDeadlines(workingTime));

        StepVerifier.create(useCase.execute(workOrder.getId(), workOrder.getOrganisationId(), ControlWorkOrderUseCase.Action.SCHEDULE, EXECUTOR))
                .expectError(InvalidWorkOrderStatusException.class)
                .verify();
    }

    @Test
    @DisplayName("control: every simple Action reaches its target status")
    void controlEverySimpleAction() {
        when(workOrderRepository.updateStatus(any(), any(), any())).thenReturn(Mono.empty());
        ControlWorkOrderUseCase useCase = new ControlWorkOrderUseCase(workOrderRepository, new WorkOrderDeadlines(workingTime));

        workOrder.triage(Priority.P1, Instant.now(), Instant.now(), EXECUTOR);
        StepVerifier.create(useCase.execute(workOrder.getId(), workOrder.getOrganisationId(), ControlWorkOrderUseCase.Action.SCHEDULE, EXECUTOR)).verifyComplete();

        workOrder.start(EXECUTOR);
        StepVerifier.create(useCase.execute(workOrder.getId(), workOrder.getOrganisationId(), ControlWorkOrderUseCase.Action.AWAIT_PARTS, EXECUTOR)).verifyComplete();
        StepVerifier.create(useCase.execute(workOrder.getId(), workOrder.getOrganisationId(), ControlWorkOrderUseCase.Action.RESUME, EXECUTOR)).verifyComplete();

        workOrder.completeRepair("d", 0, EXECUTOR);
        StepVerifier.create(useCase.execute(workOrder.getId(), workOrder.getOrganisationId(), ControlWorkOrderUseCase.Action.FAIL, EXECUTOR)).verifyComplete();

        workOrder.completeRepair("d2", 0, EXECUTOR);
        workOrder.pass("rc", EXECUTOR);
        StepVerifier.create(useCase.execute(workOrder.getId(), workOrder.getOrganisationId(), ControlWorkOrderUseCase.Action.REOPEN, EXECUTOR)).verifyComplete();

        workOrder.escalateToVendor("v", "c", EXECUTOR);
        workOrder.vendorReturned(EXECUTOR);
        workOrder.completeRepair("d3", 0, EXECUTOR);
        workOrder.pass("rc2", EXECUTOR);
        StepVerifier.create(useCase.execute(workOrder.getId(), workOrder.getOrganisationId(), ControlWorkOrderUseCase.Action.CLOSE, EXECUTOR)).verifyComplete();
    }

    @Test
    @DisplayName("control: CANCEL from REQUESTED")
    void controlCancel() {
        when(workOrderRepository.updateStatus(any(), any(), any())).thenReturn(Mono.empty());
        ControlWorkOrderUseCase useCase = new ControlWorkOrderUseCase(workOrderRepository, new WorkOrderDeadlines(workingTime));

        StepVerifier.create(useCase.execute(workOrder.getId(), workOrder.getOrganisationId(), ControlWorkOrderUseCase.Action.CANCEL, EXECUTOR)).verifyComplete();
    }

    // --- StartRepairUseCase ---

    @Test
    @DisplayName("start: persists IN_REPAIR and publishes repair-started")
    void startPublishesEvent() {
        workOrder.triage(Priority.P1, Instant.now(), Instant.now(), EXECUTOR);
        workOrder.schedule(EXECUTOR);
        when(workOrderRepository.updateStatus(any(), any(), any())).thenReturn(Mono.empty());
        when(eventPublisher.publishRepairStarted(workOrder)).thenReturn(Mono.empty());
        StartRepairUseCase useCase = new StartRepairUseCase(workOrderRepository, eventPublisher);

        StepVerifier.create(useCase.execute(workOrder.getId(), workOrder.getOrganisationId(), EXECUTOR)).verifyComplete();
        verify(eventPublisher).publishRepairStarted(workOrder);
    }

    @Test
    @DisplayName("start: not found surfaces WorkOrderNotFoundException")
    void startNotFound() {
        UUID unknown = UUID.randomUUID();
        when(workOrderRepository.findById(unknown, organisationId)).thenReturn(Mono.empty());
        StartRepairUseCase useCase = new StartRepairUseCase(workOrderRepository, eventPublisher);

        StepVerifier.create(useCase.execute(unknown, organisationId, EXECUTOR)).expectError(WorkOrderNotFoundException.class).verify();
    }

    // --- EscalateWorkOrderUseCase / VendorReturnedUseCase ---

    @Test
    @DisplayName("escalate then vendor-returned")
    void escalateAndVendorReturned() {
        workOrder.triage(Priority.P1, Instant.now(), Instant.now(), EXECUTOR);
        when(workOrderRepository.updateRma(any(), any(), any(), any())).thenReturn(Mono.empty());
        EscalateWorkOrderUseCase escalate = new EscalateWorkOrderUseCase(workOrderRepository);
        VendorReturnedUseCase vendorReturned = new VendorReturnedUseCase(workOrderRepository);

        StepVerifier.create(escalate.execute(workOrder.getId(), workOrder.getOrganisationId(), new EscalateWorkOrderRequest("Acme", "CASE-1"), EXECUTOR)).verifyComplete();
        StepVerifier.create(vendorReturned.execute(workOrder.getId(), workOrder.getOrganisationId(), EXECUTOR)).verifyComplete();
    }

    // --- CompleteRepairUseCase / PassQualityCheckUseCase ---

    @Test
    @DisplayName("completeRepair then pass publishes repair-completed")
    void completeRepairThenPass() {
        workOrder.triage(Priority.P1, Instant.now(), Instant.now(), EXECUTOR);
        workOrder.schedule(EXECUTOR);
        workOrder.start(EXECUTOR);
        when(workOrderRepository.updateCompleteRepair(any(), any(), anyInt(), any(), any())).thenReturn(Mono.empty());
        when(workOrderRepository.updatePass(any(), any(), any(), any())).thenReturn(Mono.empty());
        when(eventPublisher.publishRepairCompleted(workOrder)).thenReturn(Mono.empty());
        CompleteRepairUseCase completeRepair = new CompleteRepairUseCase(workOrderRepository);
        PassQualityCheckUseCase pass = new PassQualityCheckUseCase(workOrderRepository, eventPublisher);

        StepVerifier.create(completeRepair.execute(workOrder.getId(), workOrder.getOrganisationId(), new CompleteRepairRequest("diag", 30), EXECUTOR)).verifyComplete();
        StepVerifier.create(pass.execute(workOrder.getId(), workOrder.getOrganisationId(), new PassQualityCheckRequest("RC-1"), EXECUTOR)).verifyComplete();
        verify(eventPublisher).publishRepairCompleted(workOrder);
    }

    @Test
    @DisplayName("every by-id lookup is made in the caller's tenant: another tenant's work order is the same as none, and nothing is written")
    void anotherTenantsWorkOrder() {
        UUID id = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        when(workOrderRepository.findById(id, other)).thenReturn(Mono.empty());

        StepVerifier.create(new RetrieveWorkOrderUseCase(workOrderRepository).execute(id, other, EXECUTOR, "OPERATOR")).expectError(WorkOrderNotFoundException.class).verify();
        StepVerifier.create(new RetrieveWorkOrderAuditLogUseCase(workOrderRepository).execute(id, other, EXECUTOR, "OPERATOR")).expectError(WorkOrderNotFoundException.class).verify();
        StepVerifier.create(new ControlWorkOrderUseCase(workOrderRepository, new WorkOrderDeadlines(workingTime)).execute(id, other, ControlWorkOrderUseCase.Action.CANCEL, EXECUTOR)).expectError(WorkOrderNotFoundException.class).verify();

        org.mockito.Mockito.verify(workOrderRepository, org.mockito.Mockito.never()).findById(id, organisationId);
        org.mockito.Mockito.verifyNoMoreInteractions(workOrderRepository);
    }
}
