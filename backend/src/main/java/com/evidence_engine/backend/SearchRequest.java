package com.evidence_engine.backend;

import com.evidence_engine.ai.QueryPlan;
import com.evidence_engine.ai.Source;
import java.util.stream.Collectors;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record SearchRequest(
        UUID id,
        String thesis,
        String reason,
        Status status,
        Instant createdAt,
        String query,          // boolean search string from the AI
        String gmuSearchUrl,   // same search as a GMU library link
        String error,          // why it failed, if it did
        List<Source> sources   // parsed library results
) {
    public enum Status { PENDING, RUNNING, COMPLETED, FAILED }
    
    public SearchRequest withPlan(QueryPlan plan) {
        return withPlans(List.of(plan));
    }

    // Saves all the AI's queries (one per line) and the library link of the first, main query.
    public SearchRequest withPlans(List<QueryPlan> plans) {
        String allQueries = plans.stream().map(QueryPlan::booleanQuery).collect(Collectors.joining("\n"));
        return new SearchRequest(id, thesis, reason, Status.COMPLETED, createdAt,
                allQueries, plans.get(0).gmuSearchUrl(), null, null);
    }

    public SearchRequest failed(String message) {
        return new SearchRequest(id, thesis, reason, Status.FAILED, createdAt,
                null, null, message, null);
    }
    
    public SearchRequest withSources(List<Source> sources) {
        return new SearchRequest(id, thesis, reason, status, createdAt,
                query, gmuSearchUrl, error, sources);
    }
}
