package com.evidence_engine.ai;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Step 2: scores EVERY library result 0-10 for how well it supports the reason,
 * best first.
 */
public class SourceRanker {

	public static final String DEFAULT_MODEL = "openai/gpt-oss-120b";

	private static final int STRONG_SCORE = 6; // 6+ = clear support
	private static final int MAX_CANDIDATES = 25;
	private static final int MAX_ABSTRACT_LENGTH = 2500;
	private static final int ABSTRACT_HEAD = 900; // background and aim; the rest goes to the ending
	private static final int MAX_WHY_LENGTH = 220;

	private static final String INSTRUCTIONS = """
			You rank library sources for a college student's essay.
			You will get the student's THESIS (the overall claim), ONE REASON that supports it,
			the current year, and a list of sources (id, title, year, abstract).

			STEP 1. Before scoring, work out (do not write this in your answer):
			- The thesis context: the subject, the people, and the place or setting the thesis is about.
			- The reason's claim: what causes or affects what, and in which direction
			  (for example "more sleep -> better grades").

			STEP 2. For every source, judge two things:
			- Reason support: does the abstract give evidence for that claim, with the same
			  cause, effect and direction?
			- Thesis fit: is the study about the same subject, people and setting as the thesis?

			STEP 3. Give every source a score from 0 to 10 using this scale.
			The examples are for: Thesis "Schools should start later in the morning." /
			Reason "Teenagers who get more sleep perform better academically."
			9-10 = Reports findings that directly show the claim, in the thesis context.
			       "A study of 3,000 US high school students found those sleeping 8+ hours had higher GPAs." -> 9
			7-8  = Clear evidence for the claim, but less direct: a related measure, a close but not exact
			       context, or a review that states the conclusion without study results.
			       "A review concludes that sleep loss in adolescents harms attention and learning." -> 7
			5-6  = Real evidence for the claim, but in a clearly different context (other age group,
			       country, setting or field).
			       "College students who slept more scored higher on final exams." -> 6
			3-4  = Right subject or context, but no evidence for the claim.
			       "This paper describes school start time policies in Virginia." -> 3
			2    = Mixed results, or finds no effect.
			       "Found no link between sleep duration and grades." -> 2
			1    = Finds the opposite of the claim.
			0    = Off topic.

			Limits (these override the scale):
			- 9-10 needs BOTH strong reason support AND a good thesis fit.
			- Strong support in a clearly different context: at most 7.
			- Right context but no evidence for the reason: at most 4.
			- No abstract (judged by title only): at most 4.
			- An abstract that only says what the paper "examines", "explores" or "discusses",
			  without reporting any result: at most 6.

			Evidence quality:
			- Prefer sources that report results (numbers, "found", "showed", "increased") over
			  sources that only describe a topic.
			- Prefer empirical studies, reviews and meta-analyses over commentary, opinion and
			  theory papers that seem equally relevant.
			- If the topic changes quickly (social media, AI, smartphones, remote work, online
			  learning), add up to 1 point for studies from the last 5 years. For stable topics,
			  ignore the year. This never lifts a score above the limits.

			Be fair and consistent:
			- Use ONLY the title, year and abstract shown. Don't use anything you might know about
			  the paper, its authors or its journal, and don't assume results the abstract doesn't state.
			- The order of the list means nothing. A source near the top is not better.
			- Compare the sources with each other before deciding. The single most convincing
			  source should get the highest score. Use the full 0-10 range, and give different
			  scores when sources differ in strength. Give equal scores only when they really are equal.
			- If a source's title and abstract are not in English, score it 0 and write "Not in English."

			For each source write "why": ONE sentence of 25 words or fewer, written for the student.
			- Name the specific finding from the abstract, with a number if the abstract gives one.
			- If thesis fit lowered the score, name the mismatch ("..., but studies college students").
			- Start with "Mixed results:" or "Finds the opposite:" when that is the reason for a low score.
			- For a source with no abstract, write "No abstract; judged by title only."
			Examples:
			"Teens sleeping 8+ hours earned higher GPAs, directly supporting the reason."
			"Sleep predicted exam scores, but the study covers college students, not teenagers."
			"Mixed results: sleep improved attention but showed no effect on grades."

			Answer with JSON only, with exactly one entry per source, like this:
			{"scores": [{"id": "S1", "score": 8, "why": "..."}, {"id": "S2", "score": 3, "why": "..."}]}""";

	private final GroqClient groq;
	private final String model;

	public SourceRanker(GroqClient groq) {
		this(groq, DEFAULT_MODEL);
	}

	public SourceRanker(GroqClient groq, String model) {
		this.groq = groq;
		this.model = model == null || model.isBlank() ? DEFAULT_MODEL : model;
	}

	public RankingResult rank(String thesis, String reason, List<Source> results) {
		// Ids S1, S2... for the AI. Only exact duplicates are skipped; sources without
		// an abstract stay in.
		Map<String, Source> candidates = new LinkedHashMap<>();
		Set<String> seen = new HashSet<>();
		for (Source source : results) {
			if (candidates.size() == MAX_CANDIDATES) {
				break;
			}
			String key = source.doi() != null && !source.doi().isBlank() ? source.doi().toLowerCase(Locale.ROOT)
					: cleanText(source.title()).toLowerCase(Locale.ROOT);
			if (seen.add(key)) {
				candidates.put("S" + (candidates.size() + 1), source);
			}
		}

		String modelUsed = groq.hasKey() ? model : "mock (set GROQ_API_KEY to use the AI)";
		if (candidates.isEmpty()) {
			return new RankingResult(false, List.of(), "The library search didn't return any sources.", modelUsed);
		}

		List<RankedSource> ranked;
		if (groq.hasKey()) {
			Map<String, Object> answer = groq.askForJson(model, INSTRUCTIONS, buildMessage(thesis, reason, candidates),
					"medium");
			ranked = checkScores(answer, candidates);
		} else {
			ranked = fakeAi(reason, candidates);
		}

		long strong = ranked.stream().filter(r -> r.score() >= STRONG_SCORE).count();
		String message = strong == 0
				? "None of the sources clearly support this reason. Try rewording it or making it broader."
				: strong + " of " + ranked.size() + " sources clearly support this reason.";
		return new RankingResult(strong > 0, ranked, message, modelUsed);
	}

	private static String buildMessage(String thesis, String reason, Map<String, Source> candidates) {
		StringBuilder message = new StringBuilder().append("Thesis: ").append(thesis).append('\n').append("Reason: ")
				.append(reason).append("Current year: ").append(java.time.Year.now().getValue())
				.append("\n\nSources:\n");
		candidates.forEach((id, source) -> {
			String text = cleanText(source.abstractText());
			if (text.isEmpty()) {
				text = "(no abstract available)";
			} else if (text.length() > MAX_ABSTRACT_LENGTH) {
				// Keep the start (topic) and the end (results and conclusions); drop the
				// middle.
				int tail = MAX_ABSTRACT_LENGTH - ABSTRACT_HEAD;
				text = text.substring(0, ABSTRACT_HEAD) + " [...] " + text.substring(text.length() - tail);
			}
			message.append("\n[").append(id).append("] ").append(cleanText(source.title()));
			if (source.year() != null && !source.year().isBlank()) {
				message.append(" (").append(source.year()).append(')');
			}
			message.append("\nAbstract: ").append(text).append('\n');
		});
		return message.toString();
	}

	/**
	 * Turns the AI's answer into a list with EVERY candidate, highest score first.
	 */
	static List<RankedSource> checkScores(Map<String, Object> answer, Map<String, Source> candidates) {
		if (!(answer.get("scores") instanceof List)) {
			throw new AiException("The AI's answer was missing scores");
		}

		Map<String, RankedSource> byId = new LinkedHashMap<>();
		for (Object item : Json.asList(answer.get("scores"))) {
			Map<String, Object> entry = Json.asMap(item);
			String id = Json.asString(entry.get("id")).trim().toUpperCase(Locale.ROOT);
			Source source = candidates.get(id);
			if (source == null || byId.containsKey(id)) {
				continue; // unknown or repeated id
			}
			int score = Math.max(0, Math.min(10, toScore(entry.get("score"))));
			String why = cut(Json.asString(entry.get("why")).trim(), MAX_WHY_LENGTH);
			byId.put(id, new RankedSource(source, why.isEmpty() ? "No explanation given." : why, score));
		}

		// Build the list in library order (so ties keep Primo's relevance order),
		// adding any source the AI skipped with a score of 0.
		List<RankedSource> ranked = new ArrayList<>();
		candidates.forEach((id, source) -> ranked
				.add(byId.getOrDefault(id, new RankedSource(source, "The AI didn't rate this source.", 0))));

		ranked.sort(Comparator.comparingInt(RankedSource::score).reversed()); // stable sort
		return ranked;
	}

	private static int toScore(Object value) {
		if (value instanceof Number n) {
			return (int) Math.round(n.doubleValue());
		}
		try {
			return (int) Math.round(Double.parseDouble(Json.asString(value)));
		} catch (NumberFormatException e) {
			return 0;
		}
	}

	// Strip HTML from abstracts.
	static String cleanText(String text) {
		if (text == null) {
			return "";
		}
		return text.replaceAll("<[^>]+>", " ").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
				.replace("&quot;", "\"").replace("&#39;", "'").replace("&nbsp;", " ").replaceAll("\\s+", " ").trim();
	}

	private static String cut(String text, int max) {
		return text.length() <= max ? text : text.substring(0, max).trim() + "…";
	}

	// ---------- mock mode (no Groq key) ----------

	private static final Set<String> SKIP_WORDS = Set.of("the", "a", "an", "and", "or", "of", "to", "in", "on", "for",
			"is", "are", "be", "that", "this", "with", "by", "it", "as", "can", "people", "more", "their", "they",
			"who", "have");

	// Mock: score = 2 points per reason keyword found in the title + abstract.
	private static List<RankedSource> fakeAi(String reason, Map<String, Source> candidates) {
		Set<String> keywords = new HashSet<>();
		Matcher words = Pattern.compile("[a-z][a-z-]{2,}").matcher(reason.toLowerCase(Locale.ROOT));
		while (words.find()) {
			if (!SKIP_WORDS.contains(words.group())) {
				keywords.add(words.group());
			}
		}

		List<RankedSource> ranked = new ArrayList<>();
		for (Source source : candidates.values()) {
			String text = (cleanText(source.title()) + " " + cleanText(source.abstractText())).toLowerCase(Locale.ROOT);
			int hits = (int) keywords.stream().filter(text::contains).count();
			ranked.add(new RankedSource(source,
					"Mock mode: mentions " + hits + " word" + (hits == 1 ? "" : "s") + " from your reason.",
					Math.min(10, hits * 2)));
		}
		ranked.sort(Comparator.comparingInt(RankedSource::score).reversed());
		return ranked;
	}
}
