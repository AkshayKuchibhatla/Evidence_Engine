package com.evidence_engine.ai;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Step 1: thesis + reason -> search terms (small fast model). Code builds the
 * query.
 */
public class QueryPlanner {

	public static final String DEFAULT_MODEL = "openai/gpt-oss-20b";

	private static final String INSTRUCTIONS = """
			You help college students find scholarly articles in a university library catalog.
			You will get an essay THESIS (the overall claim) and ONE REASON that supports it.
			The articles must give evidence for the REASON, and they must be about the same
			subject and setting as the THESIS.

			Step 1. Find the context in the thesis: the specific subject, group of people,
			place or setting it is about (for example "high school students", "US cities",
			"remote work"). Ignore opinion words like "should", "good", "harms" or "benefits".

			Step 2. Find what the reason claims, stated the way a researcher would measure it
			(for example "sleep duration" and "academic performance", or "employee productivity").

			Step 3. Build 2 or 3 concept groups:
			- Group 1: the context from the thesis.
			- Group 2: the main factor in the reason.
			- Group 3 (only if needed): the outcome the reason claims, if it is different from group 2.
			If the reason already names the thesis context, use only 2 groups. Never use more than 3.

			Rules for terms:
			- 2-4 terms per group. Terms in a group are OR-ed, so each term must mean the same
			  thing as the others, at the same level of detail. Leave out broad single words
			  (like "growth", "health", "technology", "students", "effects", "impact"):
			  one broad term lets in articles from unrelated fields.
			- Prefer 2-3 word phrases that researchers use in titles and abstracts
			  ("sleep duration", "academic achievement") over single everyday words.
			- Groups are AND-ed: every group must be essential, and no term may appear in two groups.
			- Don't put AND/OR/NOT, quotes, brackets or other punctuation inside a term.
			- Use "exclude" only for a phrase from an unrelated field that shares a key word
			  (for example "great depression" when searching for depression as a mental health
			  condition). Usually leave it empty.
			- peer_reviewed_only should almost always be true.

			Example 1
			Thesis: Schools should start later in the morning.
			Reason: Teenagers who get more sleep perform better academically.
			{"concept_groups": [["high school students", "adolescents", "teenagers"],
			                    ["sleep duration", "sleep deprivation", "insufficient sleep"],
			                    ["academic performance", "academic achievement", "school grades"]],
			 "exclude": [],
			 "peer_reviewed_only": true}

			Example 2
			Thesis: Remote work benefits companies.
			Reason: Employees who work from home are more productive.
			{"concept_groups": [["remote work", "telework", "telecommuting", "working from home"],
			                    ["employee productivity", "job performance", "work performance"]],
			 "exclude": [],
			 "peer_reviewed_only": true}

			Answer with JSON only, in exactly this format:
			{"concept_groups": [["term", "term"], ["term", "term"]],
			 "exclude": [],
			 "peer_reviewed_only": true}""";

	private final GroqClient groq;
	private final String model;

	public QueryPlanner(GroqClient groq) {
		this(groq, DEFAULT_MODEL);
	}

	public QueryPlanner(GroqClient groq, String model) {
		this.groq = groq;
		this.model = model == null || model.isBlank() ? DEFAULT_MODEL : model;
	}

	public QueryPlan plan(String thesis, String reason) {
		if (!groq.hasKey()) {
			return checkPlan(fakeAi(reason), "mock (set GROQ_API_KEY to use the AI)");
		}
		Map<String, Object> answer = groq.askForJson(model, INSTRUCTIONS, "Thesis: " + thesis + "\nReason: " + reason,
				"low");
		return checkPlan(answer, model);
	}

	// Validate the AI's answer.
	static QueryPlan checkPlan(Map<String, Object> answer, String modelUsed) {
		if (!(answer.get("concept_groups") instanceof List)) {
			throw new AiException("The AI's answer was missing concept_groups");
		}

		List<List<String>> groups = new ArrayList<>();
		for (Object group : Json.asList(answer.get("concept_groups"))) {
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
			throw new AiException("The AI didn't give us any usable search terms");
		}

		List<String> exclude = new ArrayList<>();
		for (Object term : Json.asList(answer.get("exclude"))) {
			String cleaned = cleanTerm(Json.asString(term));
			if (!cleaned.isEmpty() && exclude.size() < 3) {
				exclude.add(cleaned);
			}
		}

		boolean peerReviewed = !Boolean.FALSE.equals(answer.get("peer_reviewed_only"));
		return new QueryPlan(groups, exclude, peerReviewed, modelUsed);
	}

	// Strip search syntax.
	static String cleanTerm(String term) {
		String cleaned = term.replaceAll("[\"()\\[\\]{}]", " ").replaceAll("\\b(AND|OR|NOT)\\b", " ").trim()
				.replaceAll("\\s+", " ");
		return cleaned.length() > 60 ? cleaned.substring(0, 60).trim() : cleaned;
	}

	private static final Set<String> SKIP_WORDS = Set.of("the", "a", "an", "and", "or", "of", "to", "in", "on", "for",
			"is", "are", "be", "that", "this", "with", "by", "it", "as", "can", "people", "more", "their", "they");

	// Mock: keywords from the reason.
	private static Map<String, Object> fakeAi(String reason) {
		List<Object> groups = new ArrayList<>();
		List<String> seen = new ArrayList<>();
		Matcher words = Pattern.compile("[a-zA-Z][a-zA-Z-]+").matcher(reason.toLowerCase(Locale.ROOT));
		while (words.find() && groups.size() < 4) {
			String word = words.group();
			if (!SKIP_WORDS.contains(word) && !seen.contains(word)) {
				seen.add(word);
				groups.add(List.of(word));
			}
		}
		if (groups.isEmpty()) {
			groups.add(List.of(reason));
		}
		return Map.of("concept_groups", groups, "exclude", List.of(), "peer_reviewed_only", true);
	}
}
