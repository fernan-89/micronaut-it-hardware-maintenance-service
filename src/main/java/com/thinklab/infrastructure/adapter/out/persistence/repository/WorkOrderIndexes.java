package com.thinklab.infrastructure.adapter.out.persistence.repository;

import com.mongodb.client.model.IndexModel;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import com.thinklab.kit.data.DeclaredIndexes;
import jakarta.inject.Singleton;

import java.util.List;

/** The indexes of the collection, which the kit creates at startup (kit ADR-012). The queue, and the orders one person asked for in it. */
@Singleton
public class WorkOrderIndexes implements DeclaredIndexes {

    @Override
    public String collection() {
        return WorkOrderMongoRepositoryAdapter.COLLECTION_NAME;
    }

    @Override
    public List<IndexModel> indexes() {
        return List.of(
                new IndexModel(Indexes.ascending("organisationId", "status", "requesterId"),
                        new IndexOptions().name("organisationId_1_status_1_requesterId_1")),
                WorkOrderMongoRepositoryAdapter.NEWEST_FIRST.index("organisationId"));
    }
}
