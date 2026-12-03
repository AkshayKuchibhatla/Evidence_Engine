package com.evidence_engine.ai;

import java.util.List;

/** Every source, strongest support first. enoughEvidence = at least one source scored 6 or more. */
public record RankingResult(boolean enoughEvidence, List<RankedSource> sources, String message,
                            String model) {
}
