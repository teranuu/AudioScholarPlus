package edu.cit.audioscholar.controller;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.cloud.Timestamp;

import edu.cit.audioscholar.service.FirebaseService;
import edu.cit.audioscholar.service.ValidationEventService;

@RestController
@RequestMapping("/api/admin/validation")
@PreAuthorize("hasRole('ADMIN')")
@ConditionalOnProperty(name = "validation.export.enabled", havingValue = "true", matchIfMissing = false)
public class ValidationExportController {
	private static final Logger log = LoggerFactory.getLogger(ValidationExportController.class);
	private static final Set<String> VALID_OUTPUT_TYPES = Set.of("NOTES", "STUDY_MATERIAL", "REVIEW_MATERIAL");
	private static final Set<String> ALWAYS_REDACT = Set.of("userid", "email", "filename", "fileurl", "storageurl",
			"transcripttext", "transcriptcontent", "tempaudiofilepath", "tempfilepath", "temppptxfilepath",
			"mergedsummary", "sourcefiles", "qualityreport");
	private static final Set<String> TEXT_REDACT = Set.of("text", "content", "formattedsummarytext", "summarytext",
			"front", "back", "title", "description");
	private static final List<String> COLLECTIONS = List.of("audio_metadata", "multiSourceJobs", "sourceFiles",
			"sourceKeyPoints", "summaries", "mergedSummaries", "transcriptSegments", "summaryKeyPoints",
			"qualityReports", "warningMappings", "warningCandidates", "warningIndicators", "warningDisplayReceipts",
			"semanticDecisions", "sourceAttributions", "crossSourceAlignments", "mergedKeyPointLineage",
			"multiSourceStageRuns", "multiSourceGroupCoverage", "multiSourceStageTimings");
	private final FirebaseService firebase;
	private final ObjectMapper json;
	public ValidationExportController(FirebaseService firebase, @Qualifier("objectMapper") ObjectMapper json) {
		this.firebase = firebase;
		this.json = json;
	}

	@GetMapping("/export")
	public ResponseEntity<byte[]> export(@RequestParam String from, @RequestParam String to,
			@RequestParam(required = false) List<Integer> objectiveCodes,
			@RequestParam(defaultValue = "WEB") String clientSource,
			@RequestParam(defaultValue = "jsonl") String format,
			@RequestParam(defaultValue = "false") boolean includeText) throws Exception {
		Instant start = Instant.parse(from), end = Instant.parse(to);
		if (!start.isBefore(end) || !Set.of("WEB", "ANDROID").contains(clientSource))
			throw new IllegalArgumentException("Use an increasing UTC range and clientSource=WEB or ANDROID");
		if (!Set.of("jsonl", "zip").contains(format))
			throw new IllegalArgumentException("format must be jsonl or zip");
		Set<Integer> requested = objectiveCodes == null || objectiveCodes.isEmpty()
				? rawEvidenceCollectionsByObjective().keySet()
				: new LinkedHashSet<>(objectiveCodes);
		if (!rawEvidenceCollectionsByObjective().keySet().containsAll(requested))
			throw new org.springframework.web.server.ResponseStatusException(
					org.springframework.http.HttpStatus.BAD_REQUEST,
					"objectiveCodes must contain historical codes 1-14");
		List<Map<String, Object>> rangeEvents = firebase.queryValidationExportEvents(start, end, clientSource, 5000)
				.stream().filter(e -> clientSource.equals(e.get("clientSource"))).filter(e -> {
					Instant at = instant(e.get("occurredAt"));
					return at != null && !at.isBefore(start) && at.isBefore(end);
				}).sorted(Comparator.comparing(e -> instant(e.get("occurredAt")))).toList();
		Set<String> workflowIds = rangeEvents.stream()
				.filter(e -> objectiveCodes == null || objectiveCodes.isEmpty()
						|| ((List<?>) e.getOrDefault("objectiveCodes", List.of())).stream()
								.anyMatch(c -> c instanceof Number n && requested.contains(n.intValue())))
				.map(e -> (String) e.get("workflowId")).filter(java.util.Objects::nonNull)
				.collect(Collectors.toCollection(LinkedHashSet::new));
		// Lifecycle and failure events are required even when their tags differ from
		// the requested objective.
		List<Map<String, Object>> events = rangeEvents.stream()
				.filter(event -> workflowIds.contains(event.get("workflowId"))).toList();
		Set<String> selected = new LinkedHashSet<>(List.of("events", "audio_metadata", "multiSourceJobs"));
		requested.forEach(code -> selected.addAll(rawEvidenceCollectionsByObjective().get(code)));
		Map<String, List<Map<String, Object>>> datasets = new LinkedHashMap<>();
		datasets.put("events", events.stream().map(e -> sanitize(e, false)).toList());
		COLLECTIONS.forEach(collection -> datasets.put(collection, List.of()));
		Set<String> sourceIds = new LinkedHashSet<>(), summaryIds = new LinkedHashSet<>();
		int remaining = 10000;
		// Parent collections precede children, so each collection is fetched only once.
		for (String collection : COLLECTIONS) {
			if (!selected.contains(collection) || workflowIds.isEmpty())
				continue;
			Map<String, Set<String>> links = new LinkedHashMap<>();
			Set<String> recordingIds = new LinkedHashSet<>(workflowIds);
			recordingIds.addAll(sourceIds);
			switch (collection) {
				case "audio_metadata" -> {
					links.put("__name__", workflowIds);
					links.put("recordingId", workflowIds);
				}
				case "summaries", "qualityReports" -> links.put("recordingId", recordingIds);
				case "summaryKeyPoints", "warningIndicators" -> links.put("summaryId", summaryIds);
				case "warningMappings", "warningCandidates", "warningDisplayReceipts" ->
					links.put("recordingId", recordingIds);
				case "transcriptSegments" -> {
					links.put("recordingId", recordingIds);
					links.put("sourceFileId", sourceIds);
				}
				default -> links.put("jobId", workflowIds);
			}
			List<Map<String, Object>> rows = firebase.queryValidationExportEvidence(collection, links, remaining);
			remaining -= rows.size();
			if (collection.equals("sourceFiles"))
				collectIds(rows, "sourceFileId", sourceIds);
			if (collection.equals("summaries"))
				collectIds(rows, "summaryId", summaryIds);
			datasets.put(collection, rows.stream().map(row -> {
				Map<String, Object> clean = sanitize(row, includeText);
				if (!requested.contains(14))
					clean.remove("transcriptSegments");
				return clean;
			}).toList());
		}
		List<Map<String, Object>> issues = new ArrayList<>();
		for (Map<String, Object> report : datasets.get("qualityReports"))
			if (report.get("issues") instanceof List<?> raw)
				for (Object item : raw)
					if (item instanceof Map<?, ?> map) {
						Map<String, Object> row = new LinkedHashMap<>();
						map.forEach((k, v) -> row.put(String.valueOf(k), v));
						row.put("recordingId", report.get("recordingId"));
						row.put("attemptId", report.get("attemptId"));
						row.put("reportId", report.get("reportId"));
						issues.add(sanitize(row, includeText));
					}
		datasets.put("qualityIssues", issues);
		Map<String, Object> manifest = new LinkedHashMap<>();
		manifest.put("schemaVersion", 2);
		manifest.put("exportedCollections", selected);
		manifest.put("eventLimit", 5000);
		manifest.put("evidenceRowLimit", 10000);
		manifest.put("from", from);
		manifest.put("to", to);
		manifest.put("clientSource", clientSource);
		manifest.put("requestedObjectiveCodes", objectiveCodes == null ? List.of() : objectiveCodes);
		manifest.put("includesReviewerText", includeText);
		Set<Integer> exportedObjectives = new java.util.TreeSet<>();
		for (Map<String, Object> event : events)
			if (event.get("objectiveCodes") instanceof List<?> codes)
				for (Object code : codes)
					if (code instanceof Number n)
						exportedObjectives.add(n.intValue());
		manifest.put("objectiveCodes", exportedObjectives);
		// Numeric event tags are retained for historical exports. The SRS v1.1
		// outcome IDs below are the current acceptance contract.
		manifest.put("validationPlanVersion", "srs-v1.1");
		manifest.put("researchOutcomes", List.of("R1", "R2", "R3", "R4", "R5", "R6", "R7", "R8", "R9", "R10", "R11"));
		manifest.put("functionalUatChecks", List.of("UAT1", "UAT2", "UAT3", "UAT4", "UAT5"));
		manifest.put("descriptivePerformanceRecords", List.of("DP"));
		manifest.put("legacyEventCodeCrosswalk",
				Map.ofEntries(Map.entry(1, "R1"), Map.entry(2, "UAT1"), Map.entry(3, "R3"), Map.entry(4, "R4"),
						Map.entry(5, "R5"), Map.entry(6, "UAT2"), Map.entry(7, "UAT3"), Map.entry(8, "UAT4"),
						Map.entry(9, "UAT5"), Map.entry(10, "R8"), Map.entry(11, "R9"), Map.entry(12, "DP"),
						Map.entry(13, "R11"), Map.entry(14, "SOURCE_EVIDENCE_ONLY")));
		manifest.put("module1ObjectiveCodes", List.of(1));
		manifest.put("module3ObjectiveCodes", List.of(9, 10, 11, 13));
		manifest.put("manualReviewObjectiveCodes", List.of(1, 3, 4, 5, 8, 10, 11, 13));
		manifest.put("reviewerTextObjectiveCodes", List.of(1, 10));
		manifest.put("reviewerTextIncluded", includeText);
		manifest.put("rawEvidenceCollectionsByObjective", rawEvidenceCollectionsByObjective());
		manifest.put("schemaVersions", Map.of("validationEvents", 1, "groundTruth", 2, "metrics", 2));
		manifest.put("applicationVersions", distinct(datasets, "applicationVersion"));
		manifest.put("modelVersions", distinct(datasets, "modelVersion"));
		manifest.put("promptVersions", distinct(datasets, "promptVersion"));
		manifest.put("detectorVersions", distinct(datasets, "detectorVersion"));
		manifest.put("thresholdVersions", distinct(datasets, "thresholdVersion"));
		manifest.put("warningTemplateVersions", distinct(datasets, "templateVersion"));
		manifest.put("conformanceRuleVersions", distinct(datasets, "conformanceRuleVersion"));
		manifest.put("evaluatorVersions", List.of("module2-evaluator-v2"));
		manifest.put("algorithmVersions", distinct(datasets, "algorithmVersion"));
		manifest.put("counts", datasets.entrySet().stream().filter(e -> selected.contains(e.getKey())).collect(
				Collectors.toMap(Map.Entry::getKey, e -> e.getValue().size(), (a, b) -> a, LinkedHashMap::new)));
		manifest.put("eventCounts", events.stream().collect(Collectors
				.groupingBy(e -> String.valueOf(e.get("eventType")), LinkedHashMap::new, Collectors.counting())));
		if (requested.contains(9))
			manifest.put("module3OutcomeMetrics", module3OutcomeMetrics(datasets));
		if (requested.contains(12))
			manifest.put("module3MergeLatencyMetrics", module3MergeLatencyMetrics(datasets));
		Map<String, String> hashes = new LinkedHashMap<>();
		for (var d : datasets.entrySet())
			if (selected.contains(d.getKey()))
				hashes.put(d.getKey(), ValidationEventService.digest(json.writeValueAsString(normalize(d.getValue()))));
		manifest.put("sha256", hashes);
		manifest.put("exportBindingHash", ValidationEventService.digest(json.writeValueAsString(hashes)));
		List<String> incomplete = new ArrayList<>(incompleteWorkflowIds(datasets));
		manifest.put("measurementIncompleteWorkflows", incomplete);
		manifest.put("missingEvidence", Map.of("incompleteWorkflows", incomplete.size(), "unmappableWarnings",
				datasets.get("warningMappings").stream().filter(r -> "UNMAPPABLE".equals(r.get("decision"))).count(),
				"unresolvedAttributions",
				datasets.get("sourceAttributions").stream().filter(r -> "UNRESOLVED".equals(r.get("attributionStatus"))
						|| "UNRESOLVED".equals(r.get("attributionType"))).count()));
		Map<Integer, String> statuses = module1Statuses(datasets);
		statuses.putAll(module2Statuses(datasets));
		statuses.putAll(module3Statuses(datasets));
		statuses.keySet().retainAll(requested);
		manifest.put("objectiveEvidenceStatus", statuses);
		Map<String, String> researchStatuses = new LinkedHashMap<>();
		for (var entry : Map.of("R1", 1, "R3", 3, "R4", 4, "R5", 5, "R8", 10, "R9", 11, "R11", 13).entrySet())
			researchStatuses.put(entry.getKey(), statuses.getOrDefault(entry.getValue(), "NOT_REQUESTED"));
		for (String id : List.of("R2", "R6", "R7", "R10"))
			researchStatuses.put(id, "PARTICIPANT_EVIDENCE_REQUIRED");
		if ("REVIEWER_EVIDENCE_REQUIRED".equals(researchStatuses.get("R11")))
			researchStatuses.put("R11", "REVIEWER_AND_PARTICIPANT_EVIDENCE_REQUIRED");
		manifest.put("retainedOutcomeEvidenceStatus", researchStatuses);
		Map<String, String> uatStatuses = new LinkedHashMap<>();
		for (var entry : Map.of("UAT1", 2, "UAT2", 6, "UAT3", 7, "UAT4", 8, "UAT5", 9).entrySet())
			uatStatuses.put(entry.getKey(), statuses.getOrDefault(entry.getValue(), "NOT_REQUESTED"));
		manifest.put("functionalUatEvidenceStatus", uatStatuses);
		Map<Integer, List<Map<String, Object>>> reasons = objectiveIncompleteReasons(datasets);
		reasons.keySet().retainAll(requested);
		manifest.put("objectiveIncompleteReasons", reasons);
		manifest.put("integrityIssues",
				integrityIssues(datasets, requested.stream().anyMatch(List.of(10, 11, 13)::contains)));
		datasets.keySet().removeIf(name -> !selected.contains(name));
		if ("jsonl".equals(format)) {
			StringBuilder out = new StringBuilder(
					json.writeValueAsString(Map.of("dataset", "manifest", "data", manifest))).append('\n');
			for (var d : datasets.entrySet())
				for (Map<String, Object> row : d.getValue())
					out.append(json.writeValueAsString(Map.of("dataset", d.getKey(), "data", normalize(row))))
							.append('\n');
			return ResponseEntity.ok()
					.header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=validation-export.jsonl")
					.contentType(MediaType.parseMediaType("application/x-ndjson"))
					.body(out.toString().getBytes(StandardCharsets.UTF_8));
		}
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
			write(zip, "manifest.json", json.writeValueAsString(manifest));
			for (var d : datasets.entrySet())
				write(zip, d.getKey() + ".csv", csv(d.getValue()));
		}
		return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=validation-export.zip")
				.contentType(MediaType.parseMediaType("application/zip")).body(bytes.toByteArray());
	}
	private void collectIds(List<Map<String, Object>> rows, String field, Set<String> target) {
		rows.stream().map(row -> row.get(field)).filter(String.class::isInstance).map(String.class::cast)
				.forEach(target::add);
	}

	@org.springframework.web.bind.annotation.ExceptionHandler(org.springframework.web.server.ResponseStatusException.class)
	public ResponseEntity<Map<String, Object>> exportRequestError(
			org.springframework.web.server.ResponseStatusException ex) {
		return ResponseEntity.status(ex.getStatusCode()).body(Map.of("message", ex.getReason()));
	}

	@org.springframework.web.bind.annotation.ExceptionHandler(edu.cit.audioscholar.exception.FirestoreInteractionException.class)
	public ResponseEntity<Map<String, Object>> exportDatabaseError(
			edu.cit.audioscholar.exception.FirestoreInteractionException ex) {
		log.error("Validation export failed: {}", ex.getMessage(), ex);
		boolean quota = false;
		for (Throwable cause = ex; cause != null; cause = cause.getCause())
			quota |= cause instanceof com.google.api.gax.rpc.ResourceExhaustedException
					|| io.grpc.Status.fromThrowable(cause).getCode() == io.grpc.Status.Code.RESOURCE_EXHAUSTED;
		return ResponseEntity.status(quota ? 429 : 503).body(Map.of("message", quota
				? "Firestore quota exhausted. Check project usage and retry when quota is available. No export was produced."
				: "Firestore export query failed. Check database availability and required indexes. No export was produced."));
	}

	private Map<String, Object> sanitize(Map<?, ?> source, boolean includeText) {
		Map<String, Object> row = new LinkedHashMap<>();
		for (var e : source.entrySet()) {
			String key = String.valueOf(e.getKey()), lower = key.toLowerCase(java.util.Locale.ROOT);
			if (!ALWAYS_REDACT.contains(lower) && (includeText || !TEXT_REDACT.contains(lower)))
				row.put(key, sanitizeValue(e.getValue(), includeText));
		}
		return row;
	}

	private Map<Integer, List<String>> rawEvidenceCollectionsByObjective() {
		Map<Integer, List<String>> result = new LinkedHashMap<>();
		result.put(1, List.of("events", "summaries", "summaryKeyPoints", "mergedSummaries"));
		result.put(2, List.of("events", "audio_metadata", "multiSourceJobs"));
		for (int code = 3; code <= 5; code++)
			result.put(code, List.of("events", "qualityReports", "qualityIssues"));
		result.put(6, List.of("events", "qualityReports", "sourceFiles"));
		result.put(7, List.of("events", "warningMappings", "warningIndicators", "warningDisplayReceipts"));
		result.put(8, List.of("events", "warningCandidates", "warningIndicators"));
		result.put(9, List.of("events", "multiSourceJobs", "sourceFiles"));
		result.put(10, List.of("events", "sourceKeyPoints", "mergedKeyPointLineage", "summaries", "summaryKeyPoints"));
		result.put(11, List.of("events", "semanticDecisions", "sourceKeyPoints", "multiSourceGroupCoverage",
				"mergedKeyPointLineage"));
		result.put(12, List.of("events", "multiSourceJobs", "sourceFiles", "multiSourceStageTimings")); // DP:
																										// historical
																										// event tag
		result.put(13, List.of("events", "sourceAttributions", "sourceKeyPoints", "summaries", "summaryKeyPoints"));
		result.put(14, List.of("events", "crossSourceAlignments", "transcriptSegments")); // source evidence only
		for (int code : List.of(3, 4, 5, 6, 7, 8, 14)) {
			Set<String> collections = new LinkedHashSet<>(result.get(code));
			collections.add("sourceFiles");
			if (code == 7 || code == 8)
				collections.addAll(List.of("qualityReports", "qualityIssues", "summaries"));
			result.put(code, List.copyOf(collections));
		}
		for (int code : List.of(10, 11, 13)) {
			Set<String> collections = new LinkedHashSet<>(result.get(code));
			collections.addAll(List.of("sourceFiles", "summaries", "summaryKeyPoints", "mergedSummaries",
					"sourceKeyPoints", "semanticDecisions", "mergedKeyPointLineage", "sourceAttributions",
					"multiSourceStageRuns", "multiSourceGroupCoverage"));
			result.put(code, List.copyOf(collections));
		}
		return result;
	}

	private Map<Integer, String> module1Statuses(Map<String, List<Map<String, Object>>> datasets) {
		Map<Integer, String> result = new LinkedHashMap<>();
		List<Map<String, Object>> generated = datasets.get("events").stream()
				.filter(event -> "OUTPUT_GENERATED".equals(event.get("eventType"))).toList();
		if (generated.isEmpty()) {
			result.put(1, "NO_APPLICABLE_RECORDS");
			return result;
		}
		Set<String> incomplete = incompleteWorkflowIds(datasets);
		boolean missingOutput = generated.stream().anyMatch(event -> {
			Map<?, ?> payload = event.get("payload") instanceof Map<?, ?> map ? map : Map.of();
			String workflowId = String.valueOf(event.get("workflowId"));
			String summaryId = String.valueOf(payload.get("summaryId"));
			String outputType = String.valueOf(payload.get("outputType"));
			return summaryId.isBlank() || !VALID_OUTPUT_TYPES.contains(outputType)
					|| datasets.get("summaries").stream()
							.noneMatch(summary -> summaryId.equals(summary.get("summaryId"))
									&& workflowId.equals(summary.get("recordingId"))
									&& outputType.equals(summary.get("outputType")));
		});
		boolean measurementIncomplete = generated.stream()
				.anyMatch(event -> incomplete.contains(String.valueOf(event.get("workflowId"))));
		result.put(1, missingOutput || measurementIncomplete ? "EXPORT_INCOMPLETE" : "REVIEWER_EVIDENCE_REQUIRED");
		return result;
	}
	private Map<Integer, String> module3Statuses(Map<String, List<Map<String, Object>>> datasets) {
		Map<Integer, String> result = new LinkedHashMap<>();
		Set<String> validJobIds = validBatchIds(datasets);
		List<Map<String, Object>> jobs = datasets.get("multiSourceJobs").stream()
				.filter(job -> validJobIds.contains(String.valueOf(job.get("jobId")))).toList();
		if (jobs.isEmpty()) {
			for (int code : List.of(9, 10, 11, 13))
				result.put(code, "NO_APPLICABLE_RECORDS");
			return result;
		}
		boolean processingFailed = jobs.stream().anyMatch(j -> "FAILED".equals(j.get("status")));
		boolean reviewerEvidenceIncomplete = integrityIssues(datasets).stream()
				.anyMatch(issue -> !issue.startsWith("qualityReport:") && !issue.startsWith("warningMapping:")
						&& !issue.startsWith("warningCandidate:"));
		boolean admissionIncomplete = jobs.stream().anyMatch(job -> {
			String id = String.valueOf(job.get("jobId"));
			return !validSourceCount(job) || !hasOrderedAdmissionLifecycle(datasets, id);
		});
		result.put(9, admissionIncomplete ? "EXPORT_INCOMPLETE" : "COMPLETE");
		result.put(10,
				reviewerStatus(processingFailed, reviewerEvidenceIncomplete,
						datasets.get("sourceKeyPoints").isEmpty() && datasets.get("mergedKeyPointLineage").isEmpty()
								&& completedRunWithCount(datasets, "SOURCE_KEY_POINT_EXTRACTION", "outputCount", 0)
								&& completedRunWithCount(datasets, "DEDUPLICATION", "outputCount", 0)));
		result.put(11,
				reviewerStatus(processingFailed, reviewerEvidenceIncomplete,
						datasets.get("semanticDecisions").isEmpty()
								&& datasets.get("multiSourceGroupCoverage").isEmpty()
								&& completedRunWithCount(datasets, "DEDUPLICATION", "candidateCount", 0)));
		result.put(13,
				reviewerStatus(processingFailed, reviewerEvidenceIncomplete,
						datasets.get("sourceAttributions").isEmpty()
								&& completedRunWithCount(datasets, "ATTRIBUTION", "outputCount", 0)));
		return result;
	}

	private Map<Integer, String> module2Statuses(Map<String, List<Map<String, Object>>> datasets) {
		Map<Integer, String> result = new LinkedHashMap<>();
		Map<String, List<Map<String, Object>>> configurationEvents = configurationEvents(datasets.get("events"));
		if (configurationEvents.isEmpty())
			result.put(2, "NO_APPLICABLE_RECORDS");
		else {
			Set<String> incomplete = incompleteWorkflowIds(datasets);
			boolean complete = configurationEvents.entrySet().stream()
					.allMatch(entry -> validConfiguration(entry.getValue()));
			result.put(2,
					configurationEvents.keySet().stream().anyMatch(incomplete::contains)
							? "EXPORT_INCOMPLETE"
							: complete ? "COMPLETE" : "NOT_EVALUABLE");
		}
		List<Map<String, Object>> reports = datasets.get("qualityReports");
		boolean hasReviewedEligibleReport = reports.stream()
				.anyMatch(r -> r.get("reportId") != null && r.get("attemptId") != null
						&& "COMPLETED".equals(r.get("analysisStatus")) && "FULL_PCM".equals(r.get("analysisMode")));
		for (int code = 3; code <= 5; code++)
			result.put(code, hasReviewedEligibleReport ? "REVIEWER_EVIDENCE_REQUIRED" : "NOT_EVALUABLE");
		Set<String> expectedDeliveries = expectedQualityDeliveries(datasets);
		Set<String> deliveredAttempts = deliveredQualityDeliveries(reports);
		result.put(6,
				expectedDeliveries.isEmpty()
						? "NO_APPLICABLE_RECORDS"
						: deliveredAttempts.containsAll(expectedDeliveries) ? "COMPLETE" : "NOT_EVALUABLE");
		boolean stale = datasets.get("summaries").stream()
				.anyMatch(s -> Boolean.TRUE.equals(s.get("warningEvidenceStale")));
		List<Map<String, Object>> coverageMappings = datasets.get("warningMappings").stream()
				.filter(m -> !Boolean.TRUE.equals(m.get("stale")))
				.filter(m -> !"LEGACY_READ_BACKFILL".equals(m.get("evidenceSource")))
				.filter(m -> Set.of("OVERLAP", "UNMAPPABLE").contains(String.valueOf(m.get("decision")))).toList();
		boolean malformedCoverageMapping = coverageMappings.stream()
				.anyMatch(m -> m.get("issueId") == null || String.valueOf(m.get("issueId")).isBlank());
		result.put(7,
				coverageMappings.isEmpty()
						? "NO_APPLICABLE_RECORDS"
						: stale || malformedCoverageMapping ? "NOT_EVALUABLE" : "COMPLETE");
		boolean candidates = datasets.get("warningCandidates").stream().anyMatch(
				c -> !Boolean.TRUE.equals(c.get("stale")) && !"LEGACY_READ_BACKFILL".equals(c.get("evidenceSource")));
		result.put(8, candidates ? "EXPERT_REVIEW_REQUIRED" : "NOT_EVALUABLE");
		return result;
	}

	private Map<Integer, List<Map<String, Object>>> objectiveIncompleteReasons(
			Map<String, List<Map<String, Object>>> datasets) {
		Map<Integer, List<Map<String, Object>>> result = new LinkedHashMap<>();
		for (int code : List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 13))
			result.put(code, new ArrayList<>());
		Set<String> incomplete = incompleteWorkflowIds(datasets);
		for (Map<String, Object> event : datasets.get("events"))
			if ("OUTPUT_GENERATED".equals(event.get("eventType"))) {
				Map<?, ?> payload = event.get("payload") instanceof Map<?, ?> map ? map : Map.of();
				String workflowId = String.valueOf(event.get("workflowId"));
				String summaryId = String.valueOf(payload.get("summaryId"));
				String outputType = String.valueOf(payload.get("outputType"));
				if (incomplete.contains(workflowId))
					result.get(1).add(Map.of("workflowId", workflowId, "reason", "MEASUREMENT_INCOMPLETE"));
				else if (summaryId.isBlank() || !VALID_OUTPUT_TYPES.contains(outputType) || datasets.get("summaries")
						.stream().noneMatch(summary -> summaryId.equals(summary.get("summaryId"))))
					result.get(1).add(Map.of("workflowId", workflowId, "reason", "GENERATED_OUTPUT_MISSING"));
			}
		for (var entry : configurationEvents(datasets.get("events")).entrySet()) {
			String workflowId = entry.getKey();
			if (incomplete.contains(workflowId))
				result.get(2).add(Map.of("workflowId", workflowId, "reason", "MEASUREMENT_INCOMPLETE"));
			else if (!validConfiguration(entry.getValue()))
				result.get(2)
						.add(Map.of("workflowId", workflowId, "reason", configurationFailureReason(entry.getValue())));
		}
		for (Map<String, Object> report : datasets.get("qualityReports")) {
			if (!"COMPLETED".equals(report.get("analysisStatus")) || !"FULL_PCM".equals(report.get("analysisMode")))
				for (int code = 3; code <= 5; code++)
					result.get(code).add(Map.of("attemptId", String.valueOf(report.get("attemptId")), "reason",
							"QUALITY_ANALYSIS_NOT_FULL_PCM"));
		}
		Set<String> validReportAttempts = deliveredQualityDeliveries(datasets.get("qualityReports"));
		for (String delivery : expectedQualityDeliveries(datasets))
			if (!validReportAttempts.contains(delivery))
				result.get(6).add(Map.of("deliveryId", delivery, "reason", "VALID_QUALITY_REPORT_MISSING"));
		for (Map<String, Object> summary : datasets.get("summaries"))
			if (Boolean.TRUE.equals(summary.get("warningEvidenceStale")))
				for (int code : List.of(7, 8))
					result.get(code).add(Map.of("recordingId", String.valueOf(summary.get("recordingId")), "reason",
							"WARNING_EVIDENCE_STALE"));
		return result;
	}

	private Set<String> validBatchIds(Map<String, List<Map<String, Object>>> datasets) {
		return datasets.get("events").stream().filter(event -> "BATCH_VALIDATED".equals(event.get("eventType")))
				.map(event -> String.valueOf(event.get("workflowId"))).filter(id -> !id.isBlank())
				.collect(Collectors.toCollection(LinkedHashSet::new));
	}

	private boolean validSourceCount(Map<String, Object> job) {
		return job.get("sourceCount") instanceof Number count && count.longValue() >= 2 && count.longValue() <= 5;
	}

	private boolean hasOrderedAdmissionLifecycle(Map<String, List<Map<String, Object>>> datasets, String jobId) {
		Instant previous = null;
		for (String type : List.of("BATCH_VALIDATED", "JOB_ACCEPTED", "ALL_SOURCES_UPLOADED", "JOB_QUEUED")) {
			Instant occurredAt = datasets.get("events").stream()
					.filter(event -> jobId.equals(String.valueOf(event.get("workflowId")))
							&& type.equals(event.get("eventType")))
					.map(event -> instant(event.get("occurredAt"))).filter(java.util.Objects::nonNull)
					.min(Instant::compareTo).orElse(null);
			if (occurredAt == null || previous != null && occurredAt.isBefore(previous))
				return false;
			previous = occurredAt;
		}
		return true;
	}

	private String attemptId(Map<String, Object> event) {
		Object direct = event.get("attemptId");
		if (direct != null)
			return String.valueOf(direct);
		if (event.get("payload") instanceof Map<?, ?> payload && payload.get("attemptId") != null)
			return String.valueOf(payload.get("attemptId"));
		return "";
	}

	private boolean validDeliveredReport(Map<String, Object> report) {
		String status = String.valueOf(report.getOrDefault("status", ""));
		if (report.get("reportId") == null || report.get("attemptId") == null
				|| !Set.of("ALL_CLEAR", "ISSUES_DETECTED").contains(status))
			return false;
		return !"ALL_CLEAR".equals(status)
				|| "COMPLETED".equals(report.get("analysisStatus")) && "FULL_PCM".equals(report.get("analysisMode"));
	}

	private Map<String, List<Map<String, Object>>> configurationEvents(List<Map<String, Object>> events) {
		return events.stream()
				.filter(event -> Set.of("JOB_ACCEPTED", "CONFIG_CONFIRMED", "PROCESSING_STARTED")
						.contains(event.get("eventType")))
				.filter(event -> event.get("workflowId") != null).collect(Collectors.groupingBy(
						event -> String.valueOf(event.get("workflowId")), LinkedHashMap::new, Collectors.toList()));
	}

	private boolean validConfiguration(List<Map<String, Object>> events) {
		Instant processingStarted = events.stream().filter(event -> "PROCESSING_STARTED".equals(event.get("eventType")))
				.map(event -> instant(event.get("occurredAt"))).filter(java.util.Objects::nonNull)
				.min(Instant::compareTo).orElse(null);
		return events.stream().filter(event -> "CONFIG_CONFIRMED".equals(event.get("eventType")))
				.filter(event -> event.get("payload") instanceof Map<?, ?> payload
						&& VALID_OUTPUT_TYPES.contains(String.valueOf(payload.get("outputType"))))
				.map(event -> instant(event.get("occurredAt"))).filter(java.util.Objects::nonNull)
				.anyMatch(configuredAt -> processingStarted == null || configuredAt.isBefore(processingStarted));
	}

	private String configurationFailureReason(List<Map<String, Object>> events) {
		List<Map<String, Object>> confirmations = events.stream()
				.filter(event -> "CONFIG_CONFIRMED".equals(event.get("eventType"))).toList();
		if (confirmations.isEmpty())
			return "CONFIG_CONFIRMED_MISSING";
		if (confirmations.stream().noneMatch(event -> event.get("payload") instanceof Map<?, ?> payload
				&& VALID_OUTPUT_TYPES.contains(String.valueOf(payload.get("outputType")))))
			return "OUTPUT_TYPE_INVALID_OR_MISSING";
		return "CONFIG_NOT_BEFORE_PROCESSING";
	}

	private Set<String> incompleteWorkflowIds(Map<String, List<Map<String, Object>>> datasets) {
		Set<String> result = new LinkedHashSet<>();
		for (Map<String, Object> job : datasets.get("multiSourceJobs"))
			if (Boolean.TRUE.equals(job.get("measurementIncomplete")))
				result.add(String.valueOf(job.get("jobId")));
		for (Map<String, Object> metadata : datasets.get("audio_metadata"))
			if (Boolean.TRUE.equals(metadata.get("measurementIncomplete")))
				result.add(String.valueOf(metadata.getOrDefault("id", metadata.get("recordingId"))));
		for (Map<String, Object> event : datasets.get("events"))
			if ("EVIDENCE_WRITE_FAILED".equals(event.get("eventType")) && event.get("workflowId") != null)
				result.add(String.valueOf(event.get("workflowId")));
		return result;
	}

	private Set<String> expectedQualityDeliveries(Map<String, List<Map<String, Object>>> datasets) {
		Set<String> result = new LinkedHashSet<>();
		Set<String> multiSourceWorkflows = new LinkedHashSet<>();
		for (Map<String, Object> event : datasets.get("events"))
			if ("PROCESSING_STARTED".equals(event.get("eventType"))) {
				if ("SINGLE_SOURCE".equals(event.get("workflowType")))
					result.add("SINGLE_SOURCE:" + attemptId(event));
				else if ("MULTI_SOURCE".equals(event.get("workflowType")))
					multiSourceWorkflows.add(String.valueOf(event.get("workflowId")));
			}
		for (Map<String, Object> source : datasets.get("sourceFiles"))
			if (multiSourceWorkflows.contains(String.valueOf(source.get("jobId")))
					&& "MEDIA".equals(source.get("sourceKind")))
				result.add("MULTI_SOURCE:" + source.getOrDefault("sourceFileId", ""));
		result.removeIf(value -> value.endsWith(":"));
		return result;
	}

	private Set<String> deliveredQualityDeliveries(List<Map<String, Object>> reports) {
		Set<String> result = new LinkedHashSet<>();
		for (Map<String, Object> report : reports)
			if (validDeliveredReport(report)) {
				result.add("SINGLE_SOURCE:" + report.getOrDefault("attemptId", ""));
				result.add("MULTI_SOURCE:" + report.getOrDefault("recordingId", ""));
			}
		result.removeIf(value -> value.endsWith(":"));
		return result;
	}

	private String reviewerStatus(boolean processingFailed, boolean incomplete, boolean noApplicableRecords) {
		if (processingFailed)
			return "PROCESSING_FAILED";
		if (incomplete)
			return "EXPORT_INCOMPLETE";
		return noApplicableRecords ? "NO_APPLICABLE_RECORDS" : "REVIEWER_EVIDENCE_REQUIRED";
	}

	private boolean completedRunWithCount(Map<String, List<Map<String, Object>>> datasets, String stage, String field,
			long expected) {
		return datasets.get("multiSourceStageRuns").stream()
				.anyMatch(run -> stage.equals(run.get("stage")) && "COMPLETED".equals(run.get("status"))
						&& run.get(field) instanceof Number count && count.longValue() == expected);
	}

	private List<String> integrityIssues(Map<String, List<Map<String, Object>>> datasets) {
		return integrityIssues(datasets, true);
	}

	private List<String> integrityIssues(Map<String, List<Map<String, Object>>> datasets, boolean reviewMerge) {
		List<String> issues = new ArrayList<>();
		Set<Object> qualityReportIds = datasets.get("qualityReports").stream().map(r -> r.get("reportId"))
				.collect(Collectors.toSet());
		Set<Object> qualityIssueIds = datasets.get("qualityIssues").stream().map(r -> r.get("issueId"))
				.collect(Collectors.toSet());
		for (Map<String, Object> report : datasets.get("qualityReports"))
			if (report.get("reportId") == null || report.get("attemptId") == null)
				issues.add("qualityReport:" + report.get("id") + ":missing-report-or-attempt-id");
		for (Map<String, Object> mapping : datasets.get("warningMappings"))
			if (!qualityIssueIds.contains(mapping.get("issueId")))
				issues.add("warningMapping:" + mapping.get("mappingId") + ":missing-quality-issue");
		for (Map<String, Object> candidate : datasets.get("warningCandidates"))
			if (!qualityReportIds.contains(candidate.get("reportId"))
					|| !qualityIssueIds.contains(candidate.get("issueId")))
				issues.add("warningCandidate:" + candidate.get("warningId") + ":invalid-quality-reference");
		Set<Object> sourceIds = datasets.get("sourceFiles").stream().map(r -> r.get("sourceFileId"))
				.collect(Collectors.toSet());
		Set<Object> pointIds = datasets.get("sourceKeyPoints").stream().map(r -> r.get("keyPointId"))
				.collect(Collectors.toSet());
		Set<Object> decisionIds = datasets.get("semanticDecisions").stream().map(r -> r.get("decisionId"))
				.collect(Collectors.toSet());
		for (Map<String, Object> lineage : datasets.get("mergedKeyPointLineage"))
			if (!(lineage.get("sourceKeyPointIds") instanceof List<?> ids) || ids.isEmpty()
					|| ids.stream().anyMatch(id -> !pointIds.contains(id)))
				issues.add("lineage:" + lineage.get("lineageId") + ":missing-source-point");
			else if (lineage.get("semanticDecisionIds") instanceof List<?> lineageDecisions
					&& lineageDecisions.stream().anyMatch(id -> !decisionIds.contains(id)))
				issues.add("lineage:" + lineage.get("lineageId") + ":missing-semantic-decision");
		for (Map<String, Object> decision : datasets.get("semanticDecisions"))
			if (!pointIds.contains(decision.get("leftKeyPointId"))
					|| !pointIds.contains(decision.get("rightKeyPointId")))
				issues.add("semanticDecision:" + decision.get("decisionId") + ":missing-source-point");
		for (Map<String, Object> alignment : datasets.get("crossSourceAlignments"))
			if (!sourceIds.contains(alignment.get("sourceAFileId"))
					|| !sourceIds.contains(alignment.get("sourceBFileId")))
				issues.add("alignment:" + alignment.get("alignmentId") + ":invalid-source");
		for (Map<String, Object> attribution : datasets.get("sourceAttributions"))
			if (!(attribution.get("attributionStatus") instanceof String status)
					|| !Set.of("RESOLVED", "UNRESOLVED", "MULTI_SOURCE").contains(status))
				issues.add("attribution:" + attribution.get("attributionId") + ":missing-status");
			else if (!sourceIds.contains(attribution.get("sourceFileId")))
				issues.add("attribution:" + attribution.get("attributionId") + ":invalid-source");
		if (!reviewMerge)
			return issues;
		for (Map<String, Object> job : datasets.get("multiSourceJobs")) {
			if (!"COMPLETE".equals(job.get("status")))
				continue;
			String jobId = String.valueOf(job.get("jobId"));
			boolean grounded = "grounded-merge-v1".equals(job.get("pipelineVersion"));
			boolean hasMedia = hasMediaClock(datasets, job);
			for (String timestamp : hasMedia
					? List.of("finalTranscriptionCompletedAt", "mergeStartedAt", "mergedSummaryAvailableAt",
							"mergeLatencyMs")
					: List.of("documentExtractionStartedAt", "mergeStartedAt", "mergedSummaryAvailableAt",
							"documentMergeLatencyMs"))
				if (job.get(timestamp) == null)
					issues.add("job:" + jobId + ":missing-" + timestamp);
			for (String stage : grounded
					? List.of("GROUNDED_EXTRACTION", "GROUNDED_GROUPING")
					: List.of("SOURCE_KEY_POINT_EXTRACTION", "DEDUPLICATION", "ATTRIBUTION", "ALIGNMENT"))
				if (datasets.get("multiSourceStageRuns").stream().noneMatch(r -> jobId.equals(r.get("jobId"))
						&& stage.equals(r.get("stage")) && "COMPLETED".equals(r.get("status"))))
					issues.add("job:" + jobId + ":missing-stage-run-" + stage.toLowerCase(java.util.Locale.ROOT));
			Set<Object> mergedForJob = mergedPointIds(datasets, jobId);
			if (grounded
					&& datasets.get("multiSourceGroupCoverage").stream().noneMatch(r -> jobId.equals(r.get("jobId"))))
				issues.add("job:" + jobId + ":missing-group-coverage");
			boolean explainedEmpty = datasets.get("multiSourceStageRuns").stream()
					.anyMatch(run -> jobId.equals(run.get("jobId")) && "DEDUPLICATION".equals(run.get("stage"))
							&& "COMPLETED".equals(run.get("status")) && run.get("outputCount") instanceof Number count
							&& count.longValue() == 0);
			if (mergedForJob.isEmpty() && !explainedEmpty)
				issues.add("job:" + jobId + ":unexplained-empty-merged-evidence");
			for (Object point : mergedForJob) {
				boolean hasLineage = datasets.get("mergedKeyPointLineage").stream()
						.anyMatch(r -> jobId.equals(r.get("jobId")) && point.equals(r.get("mergedKeyPointId")));
				boolean hasAttribution = datasets.get("sourceAttributions").stream()
						.anyMatch(r -> jobId.equals(r.get("jobId")) && point.equals(r.get("keyPointId")));
				if (!hasLineage || !hasAttribution)
					issues.add("mergedKeyPoint:" + point + ":missing-lineage-or-attribution");
			}
		}
		return issues;
	}

	private Set<Object> mergedPointIds(Map<String, List<Map<String, Object>>> datasets, String jobId) {
		Set<Object> result = new LinkedHashSet<>();
		for (Map<String, Object> summary : datasets.get("summaries")) {
			if (!jobId.equals(summary.get("recordingId"))
					|| !(summary.get("summaryKeyPoints") instanceof List<?> points))
				continue;
			for (Object point : points)
				if (point instanceof Map<?, ?> map && map.get("keyPointId") != null)
					result.add(map.get("keyPointId"));
		}
		return result;
	}

	private Map<String, Object> module3OutcomeMetrics(Map<String, List<Map<String, Object>>> datasets) {
		List<Map<String, Object>> jobs = datasets.get("multiSourceJobs");
		Set<String> validJobIds = validBatchIds(datasets);
		List<Map<String, Object>> validJobs = jobs.stream()
				.filter(job -> validJobIds.contains(String.valueOf(job.get("jobId")))).toList();
		long completed = validJobs.stream().filter(j -> "COMPLETE".equals(j.get("status"))).count();
		Map<String, Long> failures = validJobs.stream().filter(j -> "FAILED".equals(j.get("status")))
				.collect(Collectors.groupingBy(j -> String.valueOf(j.getOrDefault("failureCode", "UNKNOWN")),
						LinkedHashMap::new, Collectors.counting()));
		Map<String, Object> result = new LinkedHashMap<>();
		result.put("submittedJobs", jobs.size());
		result.put("validJobs", validJobs.size());
		long admittedAndQueued = validJobs.stream()
				.filter(job -> hasOrderedAdmissionLifecycle(datasets, String.valueOf(job.get("jobId")))).count();
		result.put("acceptedJobs", admittedAndQueued);
		result.put("admittedAndQueuedJobs", admittedAndQueued);
		result.put("numeratorCompleted", completed);
		result.put("denominatorValid", validJobs.size());
		result.put("excludedBeforeValidation", Math.max(0, jobs.size() - validJobs.size()));
		result.put("failureReasons", failures);
		return result;
	}

	private Map<String, Object> module3MergeLatencyMetrics(Map<String, List<Map<String, Object>>> datasets) {
		Set<String> validJobIds = validBatchIds(datasets);
		Map<String, Object> result = new LinkedHashMap<>();
		List<Map<String, Object>> jobs = datasets.get("multiSourceJobs").stream()
				.filter(job -> validJobIds.contains(String.valueOf(job.get("jobId")))).toList();
		result.put("eligibleJobs", jobs.size());
		result.put("completedJobs", jobs.stream().filter(job -> "COMPLETE".equals(job.get("status"))).count());
		result.put("failedOrIncompleteJobs",
				jobs.stream().filter(job -> !"COMPLETE".equals(job.get("status"))).count());
		result.put("recordedGeminiPacingWaitMs", jobs.stream().map(job -> job.get("geminiPacingWaitMs"))
				.filter(Number.class::isInstance).mapToLong(value -> ((Number) value).longValue()).sum());
		result.put("jobsWithQuotaDeferral",
				datasets.get("events").stream().filter(event -> "JOB_QUOTA_DEFERRED".equals(event.get("eventType")))
						.map(event -> String.valueOf(event.get("workflowId"))).distinct().filter(validJobIds::contains)
						.count());
		result.put("media", latencySummary(jobs, datasets, true));
		result.put("documentOnly", latencySummary(jobs, datasets, false));
		result.put("assessment", "DESCRIPTIVE_ONLY");
		return result;
	}

	private Map<String, Object> latencySummary(List<Map<String, Object>> jobs,
			Map<String, List<Map<String, Object>>> datasets, boolean media) {
		List<Map<String, Object>> cohort = jobs.stream().filter(job -> hasMediaClock(datasets, job) == media).toList();
		String field = media ? "mergeLatencyMs" : "documentMergeLatencyMs";
		long[] values = cohort.stream().filter(job -> "COMPLETE".equals(job.get("status"))).map(job -> job.get(field))
				.filter(Number.class::isInstance).mapToLong(value -> ((Number) value).longValue())
				.filter(value -> value >= 0).sorted().toArray();
		Map<String, Object> summary = new LinkedHashMap<>();
		summary.put("eligibleJobs", cohort.size());
		summary.put("completedJobs", cohort.stream().filter(job -> "COMPLETE".equals(job.get("status"))).count());
		summary.put("measuredJobs", values.length);
		summary.put("medianMs", percentile(values, .50));
		summary.put("p95Ms", percentile(values, .95));
		summary.put("maxMs", values.length == 0 ? null : values[values.length - 1]);
		summary.put("startEvent", media ? "FINAL_MEDIA_TRANSCRIPTION_COMPLETED" : "DOCUMENT_EXTRACTION_STARTED");
		summary.put("endEvent", "COMPLETE_MERGED_OUTPUT_AVAILABLE");
		return summary;
	}

	private boolean hasMediaClock(Map<String, List<Map<String, Object>>> datasets, Map<String, Object> job) {
		String id = String.valueOf(job.get("jobId"));
		List<Map<String, Object>> sources = datasets.get("sourceFiles").stream()
				.filter(source -> id.equals(source.get("jobId"))).toList();
		if (sources.stream().anyMatch(source -> "MEDIA".equals(source.get("sourceKind"))))
			return true;
		if (sources.stream().anyMatch(source -> "DOCUMENT".equals(source.get("sourceKind"))))
			return false;
		return job.get("mergeLatencyMs") != null;
	}

	private Long percentile(long[] values, double percentile) {
		if (values.length == 0)
			return null;
		int index = (int) Math.ceil(percentile * values.length) - 1;
		return values[Math.max(0, Math.min(index, values.length - 1))];
	}
	private Object sanitizeValue(Object value, boolean includeText) {
		if (value instanceof Map<?, ?> map)
			return sanitize(map, includeText);
		if (value instanceof Collection<?> c)
			return c.stream().map(v -> sanitizeValue(v, includeText)).toList();
		return value;
	}
	private List<Object> distinct(Map<String, List<Map<String, Object>>> datasets, String field) {
		Set<Object> values = new LinkedHashSet<>();
		datasets.values().forEach(rows -> rows.forEach(r -> collect(r, field, values)));
		return new ArrayList<>(values);
	}
	private void collect(Object value, String field, Set<Object> values) {
		if (value instanceof Map<?, ?> map)
			map.forEach((k, v) -> {
				if (field.equals(String.valueOf(k)) && v != null)
					values.add(v);
				collect(v, field, values);
			});
		else if (value instanceof Collection<?> c)
			c.forEach(v -> collect(v, field, values));
	}
	private String csv(List<Map<String, Object>> rows) throws Exception {
		Set<String> columns = new LinkedHashSet<>();
		List<Map<String, Object>> flatRows = new ArrayList<>();
		for (Map<String, Object> row : rows) {
			Map<String, Object> flat = new LinkedHashMap<>();
			flatten("", normalize(row), flat);
			flatRows.add(flat);
			columns.addAll(flat.keySet());
		}
		StringBuilder out = new StringBuilder(columns.stream().map(this::cell).collect(Collectors.joining(",")))
				.append('\n');
		for (Map<String, Object> row : flatRows)
			out.append(columns.stream().map(c -> cell(row.get(c))).collect(Collectors.joining(","))).append('\n');
		return out.toString();
	}
	private void flatten(String prefix, Object value, Map<String, Object> target) {
		if (value instanceof Map<?, ?> map)
			map.forEach((k, v) -> flatten(prefix.isEmpty() ? String.valueOf(k) : prefix + "." + k, v, target));
		else
			target.put(prefix, value);
	}
	private String cell(Object value) {
		if (value == null)
			return "";
		String text;
		try {
			text = value instanceof String s ? s : json.writeValueAsString(value);
		} catch (Exception e) {
			text = String.valueOf(value);
		}
		return "\"" + text.replace("\"", "\"\"") + "\"";
	}
	private void write(ZipOutputStream zip, String name, String content) throws Exception {
		zip.putNextEntry(new ZipEntry(name));
		zip.write(content.getBytes(StandardCharsets.UTF_8));
		zip.closeEntry();
	}
	private Object normalize(Object value) {
		if (value instanceof Timestamp t)
			return t.toDate().toInstant().toString();
		if (value instanceof java.util.Date d)
			return d.toInstant().toString();
		if (value instanceof Map<?, ?> map) {
			Map<String, Object> result = new LinkedHashMap<>();
			map.forEach((k, v) -> result.put(String.valueOf(k), normalize(v)));
			return result;
		}
		if (value instanceof Collection<?> c)
			return c.stream().map(this::normalize).toList();
		return value;
	}
	private Instant instant(Object value) {
		if (value instanceof Timestamp t)
			return t.toDate().toInstant();
		if (value instanceof java.util.Date d)
			return d.toInstant();
		if (value instanceof String s)
			try {
				return Instant.parse(s);
			} catch (Exception ignored) {
			}
		return null;
	}
}
