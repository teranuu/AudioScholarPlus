package edu.cit.audioscholar.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.fasterxml.jackson.databind.ObjectMapper;

import edu.cit.audioscholar.model.MultiSourceJob;
import edu.cit.audioscholar.model.SourceAttribution;
import edu.cit.audioscholar.model.SourceFile;
import edu.cit.audioscholar.model.Summary;

class SemanticEvidenceServiceTest {
	private GeminiService groundedGemini() {
		return mock(GeminiService.class, call -> {
			if (call.getMethod().getName().equals("callValidatedTextAPI")
					&& String.valueOf((Object) call.getArgument(2)).startsWith("multi-source.grounded-")) {
				var rotation = new GeminiSmartRotationService("first,second", 0, 0, 1);
				return rotation.executeWithRotation(model -> {
					String response = ((GeminiService) call.getMock()).callSimpleTextAPI(call.getArgument(0),
							call.getArgument(1), call.getArgument(2));
					return call.<java.util.function.Function<String, ?>>getArgument(4).apply(response);
				}, 1);
			}
			return org.mockito.Answers.RETURNS_DEFAULTS.answer(call);
		});
	}

	@Test
	void missingSourcePassagesFailBeforeSpendingGeminiRequests() throws Exception {
		var gemini = groundedGemini();
		var firebase = mock(FirebaseService.class);
		var service = new SemanticEvidenceService(gemini, firebase, new ObjectMapper(),
				mock(ValidationEventService.class), .80, "app", "summary", "semantic");
		var job = new MultiSourceJob();
		job.setJobId("missing-passages");
		job.setOutputType("REVIEW_MATERIAL");
		job.setSourceFiles(List.of(source("a", "A")));
		var failure = assertThrows(IllegalStateException.class, () -> service.evaluateGrounded(job));
		assertTrue(failure.getMessage().contains("No usable transcript passages for source A"));
		org.mockito.Mockito.verifyNoInteractions(gemini);
	}

	@Test
	void extractionMustCoverEveryPartitionSourceAndUseOnlyItsPassages() throws Exception {
		var json = new ObjectMapper();
		Map<String, Map<String, Object>> passages = Map.of("sa", Map.of("sourceFileId", "a", "text", "Shared fact."),
				"sb", Map.of("sourceFileId", "b", "text", "Shared fact."), "sc",
				Map.of("sourceFileId", "c", "text", "Shared fact."));
		var partial = json.readTree("""
				{"claims":[{"sourceFileId":"a","segmentId":"sa","quote":"Shared fact.","text":"Shared fact"}]}
				""");
		assertFalse(SemanticEvidenceService.validGroundedPartition(partial, passages));
		assertFalse(SemanticEvidenceService.validGroundedPartition(json.readTree("{\"claims\":[]}"), passages));
		var complete = partial.deepCopy();
		((com.fasterxml.jackson.databind.node.ArrayNode) complete.path("claims")).addObject().put("sourceFileId", "b")
				.put("segmentId", "sb").put("quote", "Shared fact.").put("text", "Shared fact");
		assertFalse(SemanticEvidenceService.validGroundedPartition(complete, passages));
		((com.fasterxml.jackson.databind.node.ArrayNode) complete.path("claims")).addObject().put("sourceFileId", "c")
				.put("segmentId", "sc").put("quote", "Shared fact.").put("text", "Shared fact");
		assertTrue(SemanticEvidenceService.validGroundedPartition(complete, passages));
		assertFalse(SemanticEvidenceService.validGroundedPartition(complete, Map.of("sa", passages.get("sa"))));
	}

	@Test
	void reviewRequiresNonemptyCardsAndCompleteClaimCoverage() throws Exception {
		var job = new MultiSourceJob();
		job.setOutputType("REVIEW_MATERIAL");
		var json = new ObjectMapper();
		assertFalse(SemanticEvidenceService.validReview(job, json.readTree("{\"flashcards\":[]}"), Set.of("a")));
		var deck = json.readTree("""
				{"flashcards":[{"front":"What is phi?","back":"Approximately 1.618.","claimIds":["a"]}]}
				""");
		assertTrue(SemanticEvidenceService.validReview(job, deck, Set.of("a")));
		assertFalse(SemanticEvidenceService.validReview(job, deck, Set.of("a", "b")));
		((com.fasterxml.jackson.databind.node.ObjectNode) deck.path("flashcards").get(0)).put("back", "");
		assertFalse(SemanticEvidenceService.validReview(job, deck, Set.of("a")));
	}

	@Test
	void incompatibleQuantitiesRemainSeparateAndAliasesResolve() throws Exception {
		var json = new ObjectMapper();
		var response = json.readTree("""
				{"groups":[{"text":"Temperatures","claimIds":["c1","c2"]}],
				 "flashcards":[{"front":"Temperature?","back":"100 C","claimIds":["c1"]}]}
				""");
		Map<String, Map<String, Object>> claims = Map.of("a", Map.of("text", "Water boils at 100 C"), "b",
				Map.of("text", "Water freezes at 0 C"));
		var result = SemanticEvidenceService.normalizeGroups(response, claims, Map.of("c1", "a", "c2", "b"));
		assertEquals(2, result.path("groups").size());
		assertEquals("Water freezes at 0 C", result.path("groups").get(1).path("text").asText());
		assertEquals("a", result.path("flashcards").get(0).path("claimIds").get(0).asText());
	}

	@Test
	void studyMaterialRequiresStructuredCoverageAndRendersLessons() throws Exception {
		var job = new MultiSourceJob();
		job.setOutputType("STUDY_MATERIAL");
		var json = new ObjectMapper();
		assertFalse(SemanticEvidenceService.validStudyGuide(job,
				json.readTree("{\"summaryText\":\"A short abstract\"}"), Set.of("a", "b")));
		var guide = json.readTree(
				"""
						{"studySections":[
						 {"title":"Definitions and relationships","content":"Phi is approximately 1.618. Ratios of successive Fibonacci numbers approach phi.","claimIds":["a","b"]},
						 {"title":"Key terms and review","content":"Golden ratio: approximately 1.618.","claimIds":["a"]}]}
						""");
		assertTrue(SemanticEvidenceService.validStudyGuide(job, guide, Set.of("a", "b")));
		assertFalse(SemanticEvidenceService.validStudyGuide(job, guide, Set.of("a", "b", "missing")));
		assertFalse(SemanticEvidenceService.validStudyGuide(job, guide, Set.of("a")));
		String rendered = SemanticEvidenceService.renderStudyGuide(job, guide);
		assertTrue(rendered.contains("## Definitions and relationships"));
		assertTrue(rendered.contains("1.618"));
		assertTrue(rendered.contains("## Key terms and review"));
	}

	@Test
	void classifiesAll636PairsAndResumesAfterTwoBatches() throws Exception {
		ObjectMapper json = new ObjectMapper();
		GeminiService gemini = groundedGemini();
		FirebaseService firebase = mock(FirebaseService.class);
		SemanticEvidenceService service = new SemanticEvidenceService(gemini, firebase, json,
				mock(ValidationEventService.class), .80, "app", "summary", "semantic");
		MultiSourceJob job = new MultiSourceJob();
		job.setJobId("many-pairs");
		job.setOutputType("NOTES");
		job.setSourceFiles(List.of(source("a", "A"), source("b", "B"), source("c", "C")));
		Map<String, Object> checkpoints = new HashMap<>();
		Map<String, List<String>> points = new LinkedHashMap<>();
		int[] sizes = {12, 18, 14};
		String[] ids = {"a", "b", "c"};
		for (int sourceIndex = 0; sourceIndex < ids.length; sourceIndex++) {
			String sourceId = ids[sourceIndex];
			List<String> sourcePoints = new ArrayList<>();
			List<Map<String, Object>> segments = new ArrayList<>();
			for (int i = 0; i < sizes[sourceIndex]; i++) {
				String claim = "Unique claim " + sourceId + " number " + i;
				sourcePoints.add(claim);
				segments.add(Map.of("segmentId", sourceId + i, "sourceFileId", sourceId, "text", claim, "startMs", 0L,
						"endMs", 1000L));
			}
			points.put(sourceId, sourcePoints);
			when(firebase.queryCollection("transcriptSegments", "sourceFileId", sourceId)).thenReturn(segments);
		}
		checkpoints.put(ValidationEventService.digest("many-pairs:source-key-point-checkpoint-v2"),
				Map.of("pointsBySource", points));
		when(firebase.getData(eq("multiSourceStageCheckpoints"), anyString()))
				.thenAnswer(call -> checkpoints.get(call.getArgument(1)));
		doAnswer(call -> {
			checkpoints.put(call.getArgument(1), call.getArgument(2));
			return null;
		}).when(firebase).saveData(eq("multiSourceStageCheckpoints"), anyString(), anyMap());
		int[] requests = {0};
		when(gemini.callValidatedTextAPI(anyString(), eq("many-pairs"),
				org.mockito.ArgumentMatchers.startsWith("multi-source.semantic-pair-batch-"), anyMap(),
				org.mockito.ArgumentMatchers.any())).thenAnswer(call -> {
					int request = requests[0]++;
					int expectedBatch = request < 3 ? request : request - 1;
					assertEquals("multi-source.semantic-pair-batch-" + expectedBatch + ".generateContent",
							(String) call.getArgument(2));
					if (requests[0] == 3)
						throw new IllegalStateException("Interrupted after two batches");
					String prompt = call.getArgument(0);
					String input = prompt.substring(prompt.indexOf("INPUT_PAIRS=") + "INPUT_PAIRS=".length()).trim();
					List<Map<String, Object>> response = new ArrayList<>();
					for (com.fasterxml.jackson.databind.JsonNode pair : json.readTree(input))
						response.add(
								Map.of("pairId", pair.path("pairId").asText(), "duplicate", false, "confidence", 1.0));
					return call.<java.util.function.Function<String, ?>>getArgument(4)
							.apply(json.writeValueAsString(Map.of("pairs", response)));
				});
		assertThrows(IllegalStateException.class,
				() -> service.evaluate(job, new Summary("summary", "many-pairs", "merged")));
		requests[0] = 3;
		Summary summary = new Summary("summary", "many-pairs", "merged");
		List<SourceAttribution> attributions = service.evaluate(job, summary);
		assertEquals(636, checkpoints.entrySet().stream()
				.filter(entry -> entry.getValue() instanceof Map<?, ?> row && "SEMANTIC_PAIRS".equals(row.get("stage")))
				.mapToInt(entry -> ((List<?>) ((Map<?, ?>) entry.getValue()).get("pairs")).size()).sum());
		assertEquals(636,
				checkpoints.values().stream()
						.filter(value -> value instanceof Map<?, ?> row && "SEMANTIC_PAIRS".equals(row.get("stage")))
						.flatMap(value -> ((List<?>) ((Map<?, ?>) value).get("pairs")).stream())
						.map(pair -> ((Map<?, ?>) pair).get("pairId")).distinct().count());
		assertEquals(44, attributions.size());
		assertFalse(job.isMeasurementIncomplete());
		verify(gemini, times(8)).callValidatedTextAPI(anyString(), eq("many-pairs"),
				org.mockito.ArgumentMatchers.startsWith("multi-source.semantic-pair-batch-"), anyMap(),
				org.mockito.ArgumentMatchers.any());
	}
	@org.junit.jupiter.params.ParameterizedTest
	@org.junit.jupiter.params.provider.ValueSource(strings = {"NOTES", "REVIEW_MATERIAL", "STUDY_MATERIAL"})
	void groundedMergeRequiresEveryClaimAndPreservesBothContributors(String outputType) throws Exception {
		GeminiService gemini = groundedGemini();
		FirebaseService firebase = mock(FirebaseService.class);
		SemanticEvidenceService service = new SemanticEvidenceService(gemini, firebase, new ObjectMapper(),
				mock(ValidationEventService.class), .80, "app", "summary", "semantic");
		MultiSourceJob job = new MultiSourceJob();
		job.setJobId("grounded-1");
		job.setOutputType(outputType);
		job.setSourceFiles(List.of(source("a", "A"), source("b", "B")));
		// A previous attempt saved a quote-valid response that omitted source B.
		String partialExtraction = "{\"claims\":[{\"sourceFileId\":\"a\",\"segmentId\":\"sa\",\"quote\":\"Water boils at 100 C.\",\"text\":\"Boiling point is 100 C\"}]}";
		when(firebase.getData("multiSourceStageCheckpoints",
				ValidationEventService.digest("grounded-1:grounded-claims-v1:0")))
				.thenReturn(Map.of("pipelineVersion", "grounded-merge-v1", "response",
						new ObjectMapper().readTree(partialExtraction)));

		when(firebase.queryCollection("transcriptSegments", "sourceFileId", "a")).thenReturn(List.of(Map.of("segmentId",
				"sa", "sourceFileId", "a", "text", "Water boils at 100 C.", "startMs", 0L, "endMs", 1000L)));
		when(firebase.queryCollection("transcriptSegments", "sourceFileId", "b")).thenReturn(List
				.of(Map.of("segmentId", "sb", "sourceFileId", "b", "text", "Water boils at 100 C.", "pageNumber", 3)));
		when(gemini.callSimpleTextAPI(anyString(), eq("grounded-1"),
				eq("multi-source.grounded-claims-0.generateContent"))).thenReturn(partialExtraction,
						"{\"claims\":[{\"sourceFileId\":\"a\",\"segmentId\":\"sa\",\"quote\":\"Water boils at 100 C.\",\"text\":\"Boiling point is 100 C\"},{\"sourceFileId\":\"b\",\"segmentId\":\"sb\",\"quote\":\"Water boils at 100 C.\",\"text\":\"Boiling point is 100 C\"}]}");
		String a = ValidationEventService
				.digest("grounded-1:claim-v1:a:sa:Water boils at 100 C.:Boiling point is 100 C");
		String b = ValidationEventService
				.digest("grounded-1:claim-v1:b:sb:Water boils at 100 C.:Boiling point is 100 C");
		when(gemini.callSimpleTextAPI(anyString(), eq("grounded-1"),
				eq("multi-source.grounded-groups.generateContent")))
				.thenReturn("{\"summaryText\":\"Short abstract\",\"groups\":[]}",
						new ObjectMapper().writeValueAsString(Map.of("summaryText", "Boiling point", "groups",
								List.of(Map.of("claimIds", List.of(a, b), "text", "Water boils at 100 C")),
								"flashcards",
								List.of(Map.of(
										"front", "Boiling temperature?", "back", "100 C", "claimIds", List.of(a, b))),
								"studySections",
								List.of(Map.of("title", "Boiling temperature", "content", "Water boils at 100 C.",
										"claimIds", List.of(a, b)),
										Map.of("title", "Review", "content", "Recall the boiling temperature: 100 C.",
												"claimIds", List.of(a, b))))));
		SemanticEvidenceService.GroundedResult result = service.evaluateGrounded(job);
		if ("STUDY_MATERIAL".equals(outputType))
			assertTrue(result.summary().getFormattedSummaryText().contains("## Boiling temperature"));
		if ("REVIEW_MATERIAL".equals(outputType))
			assertEquals(1, result.summary().getFlashcards().size());
		verify(gemini, times(2)).callSimpleTextAPI(anyString(), eq("grounded-1"),
				eq("multi-source.grounded-groups.generateContent"));
		assertEquals(1, result.summary().getSummaryKeyPoints().size());
		var evidence = result.summary().getSummaryKeyPoints().get(0).getClaimEvidence();
		assertEquals("00:01", evidence.get(0).get("endTime"));
		assertEquals("3", evidence.get(1).get("pageNumber"));
		assertFalse(evidence.get(1).containsKey("startTime"));
		assertEquals(2, result.attributions().size());
		verify(gemini, times(2)).callSimpleTextAPI(anyString(), eq("grounded-1"),
				eq("multi-source.grounded-claims-0.generateContent"));
		verify(firebase).saveData(eq("multiSourceStageCheckpoints"),
				eq(ValidationEventService.digest("grounded-1:grounded-claims-v1:0")), anyMap());

		assertTrue(result.attributions().stream().allMatch(x -> "MULTI_SOURCE".equals(x.getAttributionStatus())));
		verify(firebase).createEvidenceBatch(eq("multiSourceGroupCoverage"), anyMap());
	}

	@Test
	void groundedMergeRejectsInventedQuote() throws Exception {
		GeminiService gemini = groundedGemini();
		FirebaseService firebase = mock(FirebaseService.class);
		SemanticEvidenceService service = new SemanticEvidenceService(gemini, firebase, new ObjectMapper(),
				mock(ValidationEventService.class), .80, "app", "summary", "semantic");
		MultiSourceJob job = new MultiSourceJob();
		job.setJobId("bad-quote");
		job.setSourceFiles(List.of(source("a", "A")));
		when(firebase.queryCollection("transcriptSegments", "sourceFileId", "a"))
				.thenReturn(List.of(Map.of("segmentId", "sa", "sourceFileId", "a", "text", "Water boils at 100 C.")));
		when(gemini.callSimpleTextAPI(anyString(), eq("bad-quote"),
				eq("multi-source.grounded-claims-0.generateContent"))).thenReturn(
						"{\"claims\":[{\"sourceFileId\":\"a\",\"segmentId\":\"sa\",\"quote\":\"Water boils at 10 C.\",\"text\":\"Wrong\"}]}");
		assertThrows(IllegalStateException.class, () -> service.evaluateGrounded(job));
		verify(firebase, never()).createEvidenceBatch(eq("sourceKeyPoints"), anyMap());
	}
	@Test
	void vocabularyOverlapDoesNotProveSupportingEvidence() {
		Map<String, Object> passage = Map.of("text", "The dose is 15 mg.");
		assertEquals(null, SemanticEvidenceService.bestSegment("The dose is 1.5 mg.", List.of(passage)));
		assertEquals(null, SemanticEvidenceService.bestSegment("The dose is not 15 mg.", List.of(passage)));
		assertEquals(passage, SemanticEvidenceService.bestSegment("The dose is 15 mg.", List.of(passage)));
		assertEquals(passage, SemanticEvidenceService.bestSegment("The dose is 15 mg", List.of(passage)));
	}

	@Test
	void doesNotMergeTransitiveDuplicatesWithoutEveryPairConfirmed() {
		int[] parent = {0, 1, 2};
		Set<Long> chain = Set.of(1L, (1L << 32) | 2L);
		assertTrue(SemanticEvidenceService.mergeIfFullyConfirmed(parent, 0, 1, chain));
		assertFalse(SemanticEvidenceService.mergeIfFullyConfirmed(parent, 1, 2, chain));
		assertEquals(2, parent[2]);
		assertTrue(SemanticEvidenceService.mergeIfFullyConfirmed(parent, 1, 2, Set.of(1L, 2L, (1L << 32) | 2L)));
	}

	@Test
	void incompleteSemanticBatchFailsInsteadOfPublishingPartialDeduplication() throws Exception {
		GeminiService gemini = groundedGemini();
		FirebaseService firebase = mock(FirebaseService.class);
		ValidationEventService events = mock(ValidationEventService.class);
		SemanticEvidenceService service = new SemanticEvidenceService(gemini, firebase, new ObjectMapper(), events, .80,
				"test-version", "summary-model-v1", "semantic-model-v1");
		MultiSourceJob job = new MultiSourceJob();
		job.setJobId("job-1");
		SourceFile first = source("source-a", "A");
		SourceFile second = source("source-b", "B");
		job.setSourceFiles(List.of(first, second));
		when(gemini.callSimpleTextAPI(anyString(), eq("job-1"), eq("multi-source.key-point-batch.generateContent"),
				anyMap()))
				.thenReturn("{\"sources\":[{\"sourceFileId\":\"source-a\",\"keyPoints\":[\"claim A\"]},"
						+ "{\"sourceFileId\":\"source-b\",\"keyPoints\":[\"claim B\"]}]}");
		when(gemini.callValidatedTextAPI(anyString(), eq("job-1"),
				eq("multi-source.semantic-pair-batch-0.generateContent"), anyMap(), org.mockito.ArgumentMatchers.any()))
				.thenAnswer(
						call -> call.<java.util.function.Function<String, ?>>getArgument(4).apply("{\"pairs\":[]}"));
		when(firebase.queryCollection(eq("transcriptSegments"), eq("sourceFileId"), anyString())).thenReturn(List.of());

		IllegalStateException failure = assertThrows(IllegalStateException.class,
				() -> service.evaluate(job, new Summary("summary-1", "job-1", "merged")));

		assertTrue(failure.getMessage().contains("omitted one or more pairs"));
	}

	@Test
	void decisionsReferencePersistedMergedPointAndAttributionIsPerContributor() throws Exception {
		GeminiService gemini = groundedGemini();
		FirebaseService firebase = mock(FirebaseService.class);
		ValidationEventService events = mock(ValidationEventService.class);
		SemanticEvidenceService service = new SemanticEvidenceService(gemini, firebase, new ObjectMapper(), events, .80,
				"test-version", "summary-model-v1", "semantic-model-v1");
		MultiSourceJob job = new MultiSourceJob();
		job.setJobId("job-1");
		job.setOutputType("NOTES");
		SourceFile unresolved = source("source-a", "A");
		SourceFile resolved = source("source-b", "B");
		job.setSourceFiles(List.of(unresolved, resolved));
		Summary summary = new Summary("summary-1", "job-1", "merged");

		when(gemini.callSimpleTextAPI(anyString(), eq("job-1"), eq("multi-source.key-point-batch.generateContent"),
				anyMap()))
				.thenReturn("{\"sources\":[{\"sourceFileId\":\"source-a\",\"keyPoints\":[\"shared claim\"]},"
						+ "{\"sourceFileId\":\"source-b\",\"keyPoints\":[\"shared claim\"]}]}");
		when(firebase.queryCollection("transcriptSegments", "sourceFileId", "source-a")).thenReturn(List.of());
		when(firebase.queryCollection("transcriptSegments", "sourceFileId", "source-b"))
				.thenReturn(List.of(Map.of("segmentId", "segment-b", "sourceFileId", "source-b", "text", "shared claim",
						"startMs", 1000L, "endMs", 2000L)));

		List<SourceAttribution> attributions = service.evaluate(job, summary);

		String mergedPointId = summary.getSummaryKeyPoints().get(0).getKeyPointId();
		ArgumentCaptor<Map<String, Object>> decision = ArgumentCaptor.forClass(Map.class);
		verify(firebase).createEvidence(eq("semanticDecisions"), anyString(), decision.capture());
		assertEquals(mergedPointId, decision.getValue().get("canonicalKeyPointId"));
		assertEquals("source-b", summary.getSummaryKeyPoints().get(0).getSourceFileId());
		assertTrue(job.isMeasurementIncomplete());
		assertEquals("UNRESOLVED", status(attributions, "source-a"));
		assertEquals("MULTI_SOURCE", status(attributions, "source-b"));
		ArgumentCaptor<String> sourcePointIds = ArgumentCaptor.forClass(String.class);
		verify(firebase, org.mockito.Mockito.times(2)).createEvidence(eq("sourceKeyPoints"), sourcePointIds.capture(),
				org.mockito.ArgumentMatchers.anyMap());
		assertTrue(sourcePointIds.getAllValues().contains(ValidationEventService.digest("job-1:source-a:0")));
		ArgumentCaptor<Map<String, Object>> lineage = ArgumentCaptor.forClass(Map.class);
		verify(firebase).createEvidence(eq("mergedKeyPointLineage"), anyString(), lineage.capture());
		assertEquals(1, ((List<?>) lineage.getValue().get("semanticDecisionIds")).size());
	}

	@Test
	void retryReusesCompletedSourceKeyPointCheckpoint() throws Exception {
		GeminiService gemini = groundedGemini();
		FirebaseService firebase = mock(FirebaseService.class);
		ValidationEventService events = mock(ValidationEventService.class);
		SemanticEvidenceService service = new SemanticEvidenceService(gemini, firebase, new ObjectMapper(), events, .80,
				"test-version", "summary-model-v1", "semantic-model-v1");
		MultiSourceJob job = new MultiSourceJob();
		job.setJobId("job-1");
		job.setOutputType("NOTES");
		job.setSourceFiles(List.of(source("source-a", "A"), source("source-b", "B")));
		when(firebase.getData("multiSourceStageCheckpoints",
				ValidationEventService.digest("job-1:source-key-point-checkpoint-v2")))
				.thenReturn(Map.of("pointsBySource",
						Map.of("source-a", List.of("shared claim"), "source-b", List.of("shared claim"))));
		when(firebase.queryCollection(eq("transcriptSegments"), eq("sourceFileId"), anyString())).thenReturn(List.of());

		service.evaluate(job, new Summary("summary-1", "job-1", "merged"));

		verify(gemini, never()).callSimpleTextAPI(anyString(), eq("job-1"),
				eq("multi-source.key-point-batch.generateContent"), anyMap());
	}

	private SourceFile source(String id, String label) {
		SourceFile source = new SourceFile();
		source.setSourceFileId(id);
		source.setSourceLabel(label);
		source.setTranscriptText("shared claim");
		return source;
	}

	private String status(List<SourceAttribution> attributions, String sourceFileId) {
		return attributions.stream().filter(a -> sourceFileId.equals(a.getSourceFileId())).findFirst().orElseThrow()
				.getAttributionStatus();
	}
}
