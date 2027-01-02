package com.thinklab.infrastructure.adapter.out.persistence.repository;

import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Updates;
import com.mongodb.reactivestreams.client.MongoCollection;
import com.thinklab.domain.exception.InvalidWorkOrderStatusException;
import com.thinklab.domain.exception.WorkOrderNotFoundException;
import com.thinklab.domain.model.WorkOrder;
import com.thinklab.domain.model.WorkOrder.Comment;
import com.thinklab.domain.model.WorkOrder.Part;
import com.thinklab.domain.model.WorkOrder.RmaDetails;
import com.thinklab.domain.model.WorkOrder.WorkOrderAuditEntry;
import com.thinklab.domain.model.WorkOrder.WorkOrderStatus;
import com.thinklab.domain.repository.WorkOrderRepository;
import com.thinklab.infrastructure.adapter.out.persistence.entity.SlaClockDocument;
import com.thinklab.infrastructure.adapter.out.persistence.entity.WorkOrderDocument;
import com.thinklab.infrastructure.adapter.out.persistence.entity.WorkOrderDocument.AuditEntryDocument;
import com.thinklab.infrastructure.adapter.out.persistence.entity.WorkOrderDocument.CommentDocument;
import com.thinklab.infrastructure.adapter.out.persistence.entity.WorkOrderDocument.PartDocument;
import com.thinklab.infrastructure.adapter.out.persistence.entity.WorkOrderDocument.RmaDocument;
import com.thinklab.infrastructure.adapter.out.persistence.entity.WorkOrderDocument.WorkOrderPersistenceMapper;
import com.thinklab.kit.data.ListOrder;
import com.thinklab.kit.data.MongoPages;
import com.thinklab.kit.data.ServiceDatabase;
import com.thinklab.kit.page.Page;
import com.thinklab.kit.page.PageRequest;
import jakarta.inject.Singleton;
import org.bson.conversions.Bson;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * MongoDB Reactive Repository Adapter for the WorkOrder aggregate, same pattern as
 * {@code AssetMongoRepositoryAdapter}: every transition is a single atomic {@code $set}/{@code $push}
 * that also appends the forensic audit entry, so state and ledger can never diverge.
 */
@Singleton
public class WorkOrderMongoRepositoryAdapter implements WorkOrderRepository {

    private static final Logger log = LoggerFactory.getLogger(WorkOrderMongoRepositoryAdapter.class);
    static final String COLLECTION_NAME = "work_orders";
    static final ListOrder<WorkOrderDocument> NEWEST_FIRST = ListOrder.descending("createdAt", WorkOrderDocument::getCreatedAt, WorkOrderDocument::getId);
    private static final String FIELD_ID = "_id";
    private static final String FIELD_UPDATED_AT = "updatedAt";
    private static final String FIELD_AUDIT_TRAIL = "auditTrail";

    private final ServiceDatabase database;

    public WorkOrderMongoRepositoryAdapter(ServiceDatabase database) {
        this.database = database;
    }

    private MongoCollection<WorkOrderDocument> getCollection() {
        return database.collection(COLLECTION_NAME, WorkOrderDocument.class);
    }

    @Override
    public Mono<WorkOrder> create(WorkOrder workOrder) {
        log.debug("[PERSISTENCE] Monolithic create for WorkOrder Aggregate: {}", workOrder.getId());

        WorkOrderDocument document = WorkOrderPersistenceMapper.toDocument(workOrder);
        return Mono.from(getCollection().insertOne(document)).map(result -> workOrder);
    }

    @Override
    public Mono<WorkOrder> findById(UUID id, UUID organisationId) {
        return Mono.from(getCollection().find(Filters.and(Filters.eq(FIELD_ID, id), Filters.eq("organisationId", organisationId))).first())
                .map(WorkOrderPersistenceMapper::toDomain);
    }

    @Override
    public Mono<Page<WorkOrder>> findAllByOrganisationId(UUID organisationId, WorkOrderStatus status, UUID requesterId, PageRequest part) {
        List<Bson> filters = new ArrayList<>();
        filters.add(Filters.eq("organisationId", organisationId));
        if (status != null) {
            filters.add(Filters.eq("status", status.name()));
        }
        if (requesterId != null) {
            filters.add(Filters.eq("requesterId", requesterId));
        }

        return MongoPages.read(getCollection(), Filters.and(filters), NEWEST_FIRST, part, FIELD_AUDIT_TRAIL, "comments").map(page -> page.map(WorkOrderPersistenceMapper::toDomain));
    }

    @Override
    public Mono<Void> updateBasicInfo(UUID id, String title, String symptom, String location, UUID loanerAssetId, WorkOrderAuditEntry auditEntry) {
        Bson update = Updates.combine(
                Updates.set("title", title),
                Updates.set("symptom", symptom),
                Updates.set("location", location),
                Updates.set("loanerAssetId", loanerAssetId),
                Updates.set(FIELD_UPDATED_AT, Instant.now()),
                Updates.push(FIELD_AUDIT_TRAIL, AuditEntryDocument.fromDomain(auditEntry))
        );
        return executeUpdate(id, auditEntry, update);
    }

    @Override
    public Mono<Void> updateStatus(UUID id, WorkOrderStatus status, WorkOrderAuditEntry auditEntry) {
        Bson update = Updates.combine(
                Updates.set("status", status.name()),
                Updates.set(FIELD_UPDATED_AT, Instant.now()),
                Updates.push(FIELD_AUDIT_TRAIL, AuditEntryDocument.fromDomain(auditEntry))
        );
        // Only reopening comes back to TRIAGED through here: it is no longer resolved (ADR-038).
        return executeUpdate(id, auditEntry, status == WorkOrderStatus.TRIAGED ? Updates.combine(update, Updates.unset("resolvedAt")) : update);
    }

    @Override
    public Mono<Void> updateDeadlines(WorkOrder workOrder, WorkOrderAuditEntry auditEntry) {
        Bson update = Updates.combine(
                Updates.set("priority", workOrder.getPriority().name()),
                Updates.set("slaResponseDueAt", workOrder.getSlaResponseDueAt()),
                Updates.set("slaResolutionDueAt", workOrder.getSlaResolutionDueAt()),
                Updates.set("slaClock", SlaClockDocument.fromDomain(workOrder.getSlaClock())),
                Updates.set("status", workOrder.getStatus().name()),
                Updates.set(FIELD_UPDATED_AT, Instant.now()),
                Updates.push(FIELD_AUDIT_TRAIL, AuditEntryDocument.fromDomain(auditEntry))
        );
        return executeUpdate(workOrder.getId(), auditEntry, update);
    }

    @Override
    public Mono<Void> updateRma(UUID id, RmaDetails rma, WorkOrderStatus status, WorkOrderAuditEntry auditEntry) {
        Bson update = Updates.combine(
                Updates.set("rma", RmaDocument.fromDomain(rma)),
                Updates.set("status", status.name()),
                Updates.set(FIELD_UPDATED_AT, Instant.now()),
                Updates.push(FIELD_AUDIT_TRAIL, AuditEntryDocument.fromDomain(auditEntry))
        );
        return executeUpdate(id, auditEntry, update);
    }

    @Override
    public Mono<Void> updateCompleteRepair(UUID id, String diagnosis, int laborMinutes, WorkOrderStatus status, WorkOrderAuditEntry auditEntry) {
        Bson update = Updates.combine(
                Updates.set("diagnosis", diagnosis),
                Updates.set("laborMinutes", laborMinutes),
                Updates.set("status", status.name()),
                Updates.set(FIELD_UPDATED_AT, Instant.now()),
                Updates.push(FIELD_AUDIT_TRAIL, AuditEntryDocument.fromDomain(auditEntry))
        );
        return executeUpdate(id, auditEntry, update);
    }

    @Override
    public Mono<Void> updatePass(UUID id, String resolutionCode, WorkOrderStatus status, WorkOrderAuditEntry auditEntry) {
        Bson update = Updates.combine(
                Updates.set("resolutionCode", resolutionCode),
                Updates.set("resolvedAt", auditEntry.occurredAt()),
                Updates.set("status", status.name()),
                Updates.set(FIELD_UPDATED_AT, Instant.now()),
                Updates.push(FIELD_AUDIT_TRAIL, AuditEntryDocument.fromDomain(auditEntry))
        );
        return executeUpdate(id, auditEntry, update);
    }

    @Override
    public Mono<Void> addPart(UUID id, Part part, WorkOrderAuditEntry auditEntry) {
        Bson update = Updates.combine(
                Updates.push("parts", PartDocument.fromDomain(part)),
                Updates.set(FIELD_UPDATED_AT, Instant.now()),
                Updates.push(FIELD_AUDIT_TRAIL, AuditEntryDocument.fromDomain(auditEntry))
        );
        return executeUpdate(id, auditEntry, update);
    }

    @Override
    public Mono<Void> addComment(UUID id, Comment comment, WorkOrderAuditEntry auditEntry) {
        Bson update = Updates.combine(
                Updates.push("comments", CommentDocument.fromDomain(comment)),
                Updates.set(FIELD_UPDATED_AT, Instant.now()),
                Updates.push(FIELD_AUDIT_TRAIL, AuditEntryDocument.fromDomain(auditEntry))
        );
        return executeUpdate(id, auditEntry, update);
    }

    /**
     * A guarded write (platform race audit): only if the work order still has the status the caller read, which is the {@code fromStatus} of the audit
     * entry. No match is a 404 when the work order does not exist and a conflict when it does (someone else changed it since it was read).
     */
    private Mono<Void> executeUpdate(UUID id, WorkOrderAuditEntry auditEntry, Bson update) {
        Bson filter = Filters.and(Filters.eq(FIELD_ID, id), Filters.eq("status", auditEntry.fromStatus().name()));
        return Mono.from(getCollection().updateOne(filter, update))
                .flatMap(result -> {
                    if (result.getMatchedCount() > 0) {
                        return Mono.<Void>empty();
                    }
                    return Mono.from(getCollection().countDocuments(Filters.eq(FIELD_ID, id)))
                            .flatMap(count -> count == 0
                                    ? Mono.<Void>error(new WorkOrderNotFoundException(id))
                                    : Mono.<Void>error(new InvalidWorkOrderStatusException(
                                            "The work order was changed by someone else while this change was being recorded; read it again and retry.")));
                });
    }
}
