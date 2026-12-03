package com.evidence_engine.ai;

/** A library source with its 0-10 support score and a one-sentence reason for that score. */
public record RankedSource(Source source, String why, int score) {
}
