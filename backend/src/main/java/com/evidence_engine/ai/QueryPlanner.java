package com.evidence_engine.ai;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.HashSet;

/** Step 1: thesis + reason -> search terms (small fast model). Code builds the query. */
public class QueryPlanner {

    public static final String DEFAULT_MODEL = "openai/gpt-oss-20b";
    private static final int MAX_QUERIES = 4;
    private static final String INSTRUCTIONS = """
            You help college students search scholarly library databases.
            You will get an essay thesis and one reason that supports it.

            The THESIS is the main topic. The REASON only narrows it. Build every
            search around the thesis first, and use the reason to narrow it.

            Write 3 different search queries, in this order:
            1. Thesis only: 2-3 ideas from the thesis. This is the broadest search.
            2. Thesis + reason: 1-2 ideas from the thesis, then 1-2 ideas from the reason.
            3. Thesis in different words: the thesis ideas again with other synonyms,
               plus the single most important idea from the reason.

            Each idea is a list of 2-4 search terms (synonyms or the words researchers
            would use, like "physical activity" instead of "working out").

            Answer with JSON only, like this:
            {"queries": [
               {"label": "thesis only",
                "concept_groups": [["term", "term"], ["term", "term"]],
                "exclude": []},
               {"label": "thesis + reason",
                "concept_groups": [["term", "term"], ["term", "term"]],
                "exclude": []},
               {"label": "thesis reworded",
                "concept_groups": [["term", "term"], ["term", "term"]],
                "exclude": []}],
             "peer_reviewed_only": true}

            Rules:
            - Every query must have at least one idea that comes from the thesis.
            - In every query, the ideas from the thesis must be at least as many as the
              ideas from the reason.
            - Each inner list is one idea. Its terms get OR-ed together.
            - The ideas in a query get AND-ed together, so only include ideas that
              really matter.
            - Don't put AND/OR/NOT, quotes or brackets inside a term.
            - Leave "exclude" empty unless a word has a misleading meaning.
            - peer_reviewed_only should almost always be true.""";

    private final GroqClient groq;
    private final String model;

    public QueryPlanner(GroqClient groq) {
        this(groq, DEFAULT_MODEL);
    }

    public QueryPlanner(GroqClient groq, String model) {
        this.groq = groq;
        this.model = model == null || model.isBlank() ? DEFAULT_MODEL : model;
    }

    public List<QueryPlan> plan(String thesis, String reason) {
        if (!groq.hasKey()) {
            return checkPlans(fakeAi(thesis, reason), "mock (set GROQ_API_KEY to use the AI)");
        }
        Map<String, Object> answer = groq.askForJson(model, INSTRUCTIONS,
                "Thesis (the main topic, give it the most weight): " + thesis
                        + "\nReason (only narrows the thesis): " + reason, "low");
        return checkPlans(answer, model);
    }

    // Validate the AI's answer.
    static List<QueryPlan> checkPlans(Map<String, Object> answer, String modelUsed) {
        boolean peerReviewed = !Boolean.FALSE.equals(answer.get("peer_reviewed_only"));

        List<Object> rawQueries = new ArrayList<>(Json.asList(answer.get("queries")));
        if (rawQueries.isEmpty() && answer.get("concept_groups") instanceof List) {
            rawQueries.add(answer); // the old single-query format still works
        }
        if (rawQueries.isEmpty()) {
            throw new AiException("The AI's answer was missing queries");
        }

        List<QueryPlan> plans = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Object raw : rawQueries) {
            if (plans.size() == MAX_QUERIES) {
                break;
            }
            QueryPlan plan = checkQuery(Json.asMap(raw), peerReviewed, modelUsed);
            if (plan != null && seen.add(plan.booleanQuery().toLowerCase(Locale.ROOT))) {
                plans.add(plan);
            }
        }
        if (plans.isEmpty()) {
            throw new AiException("The AI didn't give us any usable search terms");
        }
        return plans;
    }

    // One query object -> QueryPlan, or null if it has no usable terms.
    private static QueryPlan checkQuery(Map<String, Object> query, boolean peerReviewed, String modelUsed) {
        List<List<String>> groups = new ArrayList<>();
        for (Object group : Json.asList(query.get("concept_groups"))) {
            if (groups.size() == 5) {
                break;
            }
            List<String> terms = new ArrayList<>();
            for (Object term : Json.asList(group)) {
                String cleaned = cleanTerm(Json.asString(term));
                if (!cleaned.isEmpty() && terms.size() < 5) {
                    terms.add(cleaned);
                }
            }
            if (!terms.isEmpty()) {
                groups.add(terms);
            }
        }
        if (groups.isEmpty()) {
            return null;
        }

        List<String> exclude = new ArrayList<>();
        for (Object term : Json.asList(query.get("exclude"))) {
            String cleaned = cleanTerm(Json.asString(term));
            if (!cleaned.isEmpty() && exclude.size() < 3) {
                exclude.add(cleaned);
            }
        }
        return new QueryPlan(groups, exclude, peerReviewed, modelUsed);
    }

    // Strip search syntax.
    static String cleanTerm(String term) {
        String cleaned = term.replaceAll("[\"()\\[\\]{}]", " ")
                .replaceAll("\\b(AND|OR|NOT)\\b", " ")
                .trim()
                .replaceAll("\\s+", " ");
        return cleaned.length() > 60 ? cleaned.substring(0, 60).trim() : cleaned;
    }

    private static final Set<String> SKIP_WORDS = Set.of(
            "the", "a", "an", "and", "or", "of", "to", "in", "on", "for", "is", "are", "be",
            "that", "this", "with", "by", "it", "as", "can", "people", "more", "their", "they");

    // Mock: keywords from the reason.
   private static Map<String, Object> fakeAi(String thesis, String reason) {
        List<String> seen = new ArrayList<>();
        List<Object> thesisGroups = keywordGroups(thesis, 3, seen);
        List<Object> reasonGroups = keywordGroups(reason, 2, seen);
        if (thesisGroups.isEmpty()) {
            thesisGroups.add(List.of(thesis));
        }

        List<Object> queries = new ArrayList<>();
        queries.add(query(thesisGroups));
        List<Object> balanced = new ArrayList<>(thesisGroups.subList(0, Math.min(2, thesisGroups.size())));
        balanced.addAll(reasonGroups);
        queries.add(query(balanced));
        List<Object> narrow = new ArrayList<>(thesisGroups.subList(0, 1));
        narrow.addAll(reasonGroups);
        queries.add(query(narrow));
        return Map.of("queries", queries, "peer_reviewed_only", true);
    }

    private static Map<String, Object> query(List<Object> groups) {
        return Map.of("concept_groups", groups, "exclude", List.of());
    }

    // Up to `max` new keywords from the text, one single-word group each.
    private static List<Object> keywordGroups(String text, int max, List<String> seen) {
        List<Object> groups = new ArrayList<>();
        Matcher words = Pattern.compile("[a-zA-Z][a-zA-Z-]+").matcher(text.toLowerCase(Locale.ROOT));
        while (words.find() && groups.size() < max) {
            String word = words.group();
            if (!SKIP_WORDS.contains(word) && !seen.contains(word)) {
                seen.add(word);
                groups.add(List.of(word));
            }
        }
        return groups;
    }
}
