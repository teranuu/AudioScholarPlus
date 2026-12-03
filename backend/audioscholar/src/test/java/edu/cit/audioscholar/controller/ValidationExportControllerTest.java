package edu.cit.audioscholar.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.security.access.prepost.PreAuthorize;

import com.fasterxml.jackson.databind.ObjectMapper;

import edu.cit.audioscholar.service.FirebaseService;

class ValidationExportControllerTest {
	@Test
	@org.junit.jupiter.api.extension.ExtendWith(org.springframework.boot.test.system.OutputCaptureExtension.class)
	void databaseFailuresLogCausesWithoutExposingServerDetails(
			org.springframework.boot.test.system.CapturedOutput output) {
		var controller = new ValidationExportController(mock(FirebaseService.class), new ObjectMapper());
		for (var status : List.of(io.grpc.Status.FAILED_PRECONDITION, io.grpc.Status.PERMISSION_DENIED,
				io.grpc.Status.UNAVAILABLE, io.grpc.Status.DEADLINE_EXCEEDED, io.grpc.Status.RESOURCE_EXHAUSTED)) {
			var response = controller
					.exportDatabaseError(new edu.cit.audioscholar.exception.FirestoreInteractionException(
							"Validation export query failed (collection=summaries, fields=[recordingId], batch=2)",
							new java.util.concurrent.ExecutionException(
									status.withDescription("server-only-detail").asRuntimeException())));
			assertThat(response.getStatusCode().value())
					.isEqualTo(status == io.grpc.Status.RESOURCE_EXHAUSTED ? 429 : 503);
			assertThat(response.getBody().toString()).doesNotContain("server-only-detail", "collection=summaries");
			assertThat(output.getAll()).contains("Validation export failed", "collection=summaries", "batch=2",
					"Caused by: io.grpc.StatusRuntimeException: " + status.getCode(), "server-only-detail");
		}
	}
	@Test
	void emptyRangeSkipsAllEvidenceQueriesAndInvalidObjectivesFailBeforeReads() throws Exception {
		FirebaseService firebase = mock(FirebaseService.class);
		var controller = new ValidationExportController(firebase, new ObjectMapper());
		controller.export("2026-01-01T00:00:00Z", "2026-01-02T00:00:00Z", List.of(1), "WEB", "zip", false);
		verify(firebase, never()).queryValidationExportEvidence(anyString(), anyMap(), anyInt());
		org.mockito.Mockito.clearInvocations(firebase);
		org.junit.jupiter.api.Assertions.assertThrows(org.springframework.web.server.ResponseStatusException.class,
				() -> controller.export("2026-01-01T00:00:00Z", "2026-01-02T00:00:00Z", List.of(15), "WEB", "jsonl",
						false));
		org.mockito.Mockito.verifyNoInteractions(firebase);
	}

	@Test
	void quotaFailureReturnsActionableResponse() {
		var controller = new ValidationExportController(mock(FirebaseService.class), new ObjectMapper());
		var response = controller.exportDatabaseError(new edu.cit.audioscholar.exception.FirestoreInteractionException(
				"query failed",
				new java.util.concurrent.ExecutionException(io.grpc.Status.RESOURCE_EXHAUSTED.asRuntimeException())));
		assertThat(response.getStatusCode().value()).isEqualTo(429);
		assertThat(response.getBody().get("message").toString()).contains("quota", "No export");
	}

	@Test
	void androidExportUsesAndroidWorkflowEvents() throws Exception {
		FirebaseService firebase = mock(FirebaseService.class);
		Date occurredAt = Date.from(Instant.parse("2026-01-01T12:00:00Z"));
		when(firebase.queryValidationExportEvents(any(), any(), anyString(), anyInt())).thenReturn(List.of(
				Map.of("eventId", "android-event", "workflowId", "android-1", "clientSource", "ANDROID", "eventType",
						"COMPLETE", "occurredAt", occurredAt, "objectiveCodes", List.of(7)),
				Map.of("eventId", "web-event", "workflowId", "web-1", "clientSource", "WEB", "eventType", "COMPLETE",
						"occurredAt", occurredAt, "objectiveCodes", List.of(7))));
		ValidationExportController controller = new ValidationExportController(firebase, new ObjectMapper());

		String body = new String(controller
				.export("2026-01-01T00:00:00Z", "2026-01-02T00:00:00Z", null, "ANDROID", "jsonl", false).getBody(),
				StandardCharsets.UTF_8);
		assertThat(body).contains("android-event").doesNotContain("web-event");
	}

	@Test
	void manifestAggregatesObjectiveCodesAndPublishesEveryModule2EvidenceStatus() throws Exception {
		FirebaseService firebase = mock(FirebaseService.class);
		Date occurredAt = Date.from(Instant.parse("2026-01-01T12:00:00Z"));
		when(firebase.queryValidationExportEvents(any(), any(), anyString(), anyInt())).thenReturn(List.of(
				Map.of("eventId", "e1", "workflowId", "r1", "clientSource", "WEB", "eventType", "PROCESSING_STARTED",
						"occurredAt", occurredAt, "objectiveCodes", List.of(3, 6)),
				Map.of("eventId", "e2", "workflowId", "r1", "clientSource", "WEB", "eventType",
						"WARNING_GENERATION_COMPLETED", "occurredAt", occurredAt, "objectiveCodes", List.of(7, 8))));
		ValidationExportController controller = new ValidationExportController(firebase, new ObjectMapper());

		String body = new String(controller
				.export("2026-01-01T00:00:00Z", "2026-01-02T00:00:00Z", null, "WEB", "jsonl", false).getBody(),
				StandardCharsets.UTF_8);
		var manifest = new ObjectMapper().readTree(body.lines().findFirst().orElseThrow()).path("data");

		assertThat(manifest.path("objectiveCodes").toString()).isEqualTo("[3,6,7,8]");
		for (int objective = 2; objective <= 8; objective++)
			assertThat(manifest.path("objectiveEvidenceStatus").has(String.valueOf(objective))).isTrue();
		assertThat(manifest.path("objectiveEvidenceStatus").has("1")).isTrue();
		assertThat(manifest.path("rawEvidenceCollectionsByObjective").size()).isEqualTo(14);
	}

	@Test
	void objectiveFilteredExportsContainManualReviewRawArtifacts() throws Exception {
		FirebaseService firebase = mock(FirebaseService.class);
		Date occurredAt = Date.from(Instant.parse("2026-01-01T12:00:00Z"));
		when(firebase.queryValidationExportEvents(any(), any(), anyString(), anyInt())).thenReturn(List.of(
				Map.of("eventId", "output", "workflowId", "job-1", "clientSource", "WEB", "eventType",
						"OUTPUT_GENERATED", "occurredAt", occurredAt, "objectiveCodes", List.of(1), "payload",
						Map.of("summaryId", "summary-1", "outputType", "NOTES")),
				Map.of("eventId", "alignment", "workflowId", "job-1", "clientSource", "WEB", "eventType",
						"ALIGNMENT_COMPLETED", "occurredAt", occurredAt, "objectiveCodes", List.of(14))));
		when(firebase.queryValidationExportEvidence(eq("summaries"), anyMap(), anyInt()))
				.thenReturn(List.of(Map.of("summaryId", "summary-1", "recordingId", "job-1", "outputType", "NOTES",
						"formattedSummaryText", "Reviewer-visible generated output")));
		when(firebase.queryValidationExportEvidence(eq("crossSourceAlignments"), anyMap(), anyInt())).thenReturn(
				List.of(Map.of("alignmentId", "alignment-1", "jobId", "job-1", "sourcePairId", "source-a:source-b",
						"sourceAStartMs", 0, "sourceAEndMs", 1000, "sourceBStartMs", 100, "sourceBEndMs", 1100)));
		ValidationExportController controller = new ValidationExportController(firebase, new ObjectMapper());

		String objective1 = new String(controller
				.export("2026-01-01T00:00:00Z", "2026-01-02T00:00:00Z", List.of(1), "WEB", "jsonl", true).getBody(),
				StandardCharsets.UTF_8);
		String objective14 = new String(controller
				.export("2026-01-01T00:00:00Z", "2026-01-02T00:00:00Z", List.of(14), "WEB", "jsonl", false).getBody(),
				StandardCharsets.UTF_8);

		assertThat(objective1).contains("Reviewer-visible generated output", "REVIEWER_EVIDENCE_REQUIRED");
		assertThat(objective14).contains("alignment-1", "source-a:source-b");
		assertThat(objective14).doesNotContain("Reviewer-visible generated output");
		verify(firebase, never()).getAllData(anyString());
		verify(firebase, never()).queryValidationExportEvidence(eq("warningCandidates"), anyMap(), anyInt());
		verify(firebase, never()).queryValidationExportEvidence(eq("warningMappings"), anyMap(), anyInt());
	}

	@Test
	void objective10ExportContainsReviewerUnionAndCompleteWorkflowContext() throws Exception {
		FirebaseService firebase = mock(FirebaseService.class);
		Date occurredAt = Date.from(Instant.parse("2026-01-01T12:00:00Z"));
		List<Map<String, Object>> events = new java.util.ArrayList<>(lifecycleEvents("job-1", occurredAt));
		events.add(Map.of("eventId", "dedup", "workflowId", "job-1", "workflowType", "MULTI_SOURCE", "clientSource",
				"WEB", "eventType", "DEDUPLICATION_COMPLETED", "occurredAt", occurredAt, "objectiveCodes",
				List.of(10, 11)));
		when(firebase.queryValidationExportEvents(any(), any(), anyString(), anyInt())).thenReturn(events);
		when(firebase.queryValidationExportEvidence(eq("multiSourceJobs"), anyMap(), anyInt()))
				.thenReturn(List.of(Map.of("jobId", "job-1", "status", "COMPLETE", "sourceCount", 2,
						"finalTranscriptionCompletedAt", occurredAt, "mergeStartedAt", occurredAt,
						"mergedSummaryAvailableAt", occurredAt, "mergeLatencyMs", 0)));
		when(firebase.queryValidationExportEvidence(eq("sourceFiles"), anyMap(), anyInt())).thenReturn(
				List.of(Map.of("jobId", "job-1", "sourceFileId", "source-a", "transcriptionCompletedAt", occurredAt),
						Map.of("jobId", "job-1", "sourceFileId", "source-b", "transcriptionCompletedAt", occurredAt)));
		when(firebase.queryValidationExportEvidence(eq("sourceKeyPoints"), anyMap(), anyInt()))
				.thenReturn(List.of(Map.of("keyPointId", "source-point-1", "jobId", "job-1", "sourceFileId", "source-a",
						"text", "Reviewer source point")));
		when(firebase.queryValidationExportEvidence(eq("mergedKeyPointLineage"), anyMap(), anyInt())).thenReturn(
				List.of(Map.of("lineageId", "lineage-1", "jobId", "job-1", "mergedKeyPointId", "merged-point-1",
						"sourceKeyPointIds", List.of("source-point-1"), "semanticDecisionIds", List.of())));
		when(firebase.queryValidationExportEvidence(eq("sourceAttributions"), anyMap(), anyInt()))
				.thenReturn(List.of(Map.of("attributionId", "attribution-1", "jobId", "job-1", "keyPointId",
						"merged-point-1", "sourceFileId", "source-a", "sourceLabel", "Source A", "attributionStatus",
						"RESOLVED", "attributionType", "SINGLE_SOURCE")));
		when(firebase.queryValidationExportEvidence(eq("summaries"), anyMap(), anyInt()))
				.thenReturn(List.of(Map.of("summaryId", "summary-1", "recordingId", "job-1", "formattedSummaryText",
						"Reviewer merged output", "summaryKeyPoints",
						List.of(Map.of("keyPointId", "merged-point-1", "text", "Reviewer merged point")))));
		when(firebase.queryValidationExportEvidence(eq("multiSourceStageRuns"), anyMap(), anyInt()))
				.thenReturn(List.of(run("SOURCE_KEY_POINT_EXTRACTION", 1, 1), run("DEDUPLICATION", 1, 1),
						run("ATTRIBUTION", 1, 1), zeroRun("ALIGNMENT")));
		ValidationExportController controller = new ValidationExportController(firebase, new ObjectMapper());

		String body = new String(controller
				.export("2026-01-01T00:00:00Z", "2026-01-02T00:00:00Z", List.of(10), "WEB", "jsonl", true).getBody(),
				StandardCharsets.UTF_8);

		assertThat(body).contains("Reviewer source point", "Reviewer merged output", "Reviewer merged point",
				"BATCH_VALIDATED", "DEDUPLICATION_COMPLETED", "REVIEWER_EVIDENCE_REQUIRED");
	}

	@Test
	void defaultExportRedactsNestedContentAndRequiresAdmin() throws Exception {
		FirebaseService firebase = mock(FirebaseService.class);
		when(firebase.queryValidationExportEvents(any(), any(), anyString(), anyInt()))
				.thenReturn(List.of(Map.of("eventId", "e1", "workflowId", "r1", "clientSource", "WEB", "eventType",
						"CONFIG_CONFIRMED", "occurredAt", Date.from(Instant.parse("2026-01-01T12:00:00Z")),
						"objectiveCodes", List.of(2), "payload", Map.of("outputType", "NOTES"))));
		when(firebase.queryValidationExportEvidence(eq("audio_metadata"), anyMap(), anyInt()))
				.thenReturn(List.of(Map.of("id", "r1", "user", Map.of("userId", "secret-user"), "segments",
						List.of(Map.of("segmentId", "s1", "startMs", 0, "endMs", 10, "text", "secret text")))));
		ValidationExportController controller = new ValidationExportController(firebase, new ObjectMapper());
		String body = new String(controller
				.export("2026-01-01T00:00:00Z", "2026-01-02T00:00:00Z", null, "WEB", "jsonl", false).getBody(),
				StandardCharsets.UTF_8);
		assertThat(body).doesNotContain("secret-user", "secret text", "userId").contains("segmentId", "sha256");
		PreAuthorize authorization = ValidationExportController.class.getAnnotation(PreAuthorize.class);
		assertThat(authorization).isNotNull();
		assertThat(authorization.value()).isEqualTo("hasRole('ADMIN')");
	}

	@Test
	void module3ZeroResultRunsAreExplicitlyNoApplicableRatherThanIncomplete() throws Exception {
		FirebaseService firebase = mock(FirebaseService.class);
		Date occurredAt = Date.from(Instant.parse("2026-01-01T12:00:00Z"));
		when(firebase.queryValidationExportEvents(any(), any(), anyString(), anyInt()))
				.thenReturn(lifecycleEvents("job-1", occurredAt));
		when(firebase.queryValidationExportEvidence(eq("multiSourceJobs"), anyMap(), anyInt()))
				.thenReturn(List.of(Map.of("jobId", "job-1", "status", "COMPLETE", "sourceCount", 2,
						"finalTranscriptionCompletedAt", occurredAt, "mergeStartedAt", occurredAt,
						"mergedSummaryAvailableAt", occurredAt, "mergeLatencyMs", 0)));
		when(firebase.queryValidationExportEvidence(eq("sourceFiles"), anyMap(), anyInt())).thenReturn(
				List.of(Map.of("jobId", "job-1", "sourceFileId", "source-a", "transcriptionCompletedAt", occurredAt),
						Map.of("jobId", "job-1", "sourceFileId", "source-b", "transcriptionCompletedAt", occurredAt)));
		when(firebase.queryValidationExportEvidence(eq("multiSourceStageRuns"), anyMap(), anyInt()))
				.thenReturn(List.of(zeroRun("SOURCE_KEY_POINT_EXTRACTION"), zeroRun("DEDUPLICATION"),
						zeroRun("ATTRIBUTION"), zeroRun("ALIGNMENT")));
		ValidationExportController controller = new ValidationExportController(firebase, new ObjectMapper());

		String body = new String(controller
				.export("2026-01-01T00:00:00Z", "2026-01-02T00:00:00Z", null, "WEB", "jsonl", false).getBody(),
				StandardCharsets.UTF_8);
		var manifest = new ObjectMapper().readTree(body.lines().findFirst().orElseThrow()).path("data");

		assertThat(manifest.path("integrityIssues")).isEmpty();
		assertThat(manifest.path("objectiveEvidenceStatus").path("10").asText()).isEqualTo("NO_APPLICABLE_RECORDS");
		assertThat(manifest.path("objectiveEvidenceStatus").path("11").asText()).isEqualTo("NO_APPLICABLE_RECORDS");
		assertThat(manifest.path("objectiveEvidenceStatus").path("13").asText()).isEqualTo("NO_APPLICABLE_RECORDS");
		assertThat(manifest.path("objectiveEvidenceStatus").has("14")).isFalse();
		assertThat(manifest.path("module3OutcomeMetrics").path("numeratorCompleted").asInt()).isEqualTo(1);
		assertThat(manifest.path("module3OutcomeMetrics").path("denominatorValid").asInt()).isEqualTo(1);
		assertThat(manifest.path("module3MergeLatencyMetrics").path("assessment").asText())
				.isEqualTo("DESCRIPTIVE_ONLY");
	}

	@Test
	void admissionStatusIgnoresUnrelatedReviewerEvidenceGaps() throws Exception {
		FirebaseService firebase = mock(FirebaseService.class);
		Date occurredAt = Date.from(Instant.parse("2026-01-01T12:00:00Z"));
		when(firebase.queryValidationExportEvents(any(), any(), anyString(), anyInt()))
				.thenReturn(lifecycleEvents("job-1", occurredAt));
		when(firebase.queryValidationExportEvidence(eq("multiSourceJobs"), anyMap(), anyInt()))
				.thenReturn(List.of(Map.of("jobId", "job-1", "status", "COMPLETE", "sourceCount", 2,
						"finalTranscriptionCompletedAt", occurredAt, "mergeStartedAt", occurredAt,
						"mergedSummaryAvailableAt", occurredAt, "mergeLatencyMs", 0)));
		when(firebase.queryValidationExportEvidence(eq("sourceFiles"), anyMap(), anyInt())).thenReturn(
				List.of(Map.of("jobId", "job-1", "sourceFileId", "source-a", "transcriptionCompletedAt", occurredAt),
						Map.of("jobId", "job-1", "sourceFileId", "source-b", "transcriptionCompletedAt", occurredAt)));
		ValidationExportController controller = new ValidationExportController(firebase, new ObjectMapper());

		String body = new String(controller
				.export("2026-01-01T00:00:00Z", "2026-01-02T00:00:00Z", null, "WEB", "jsonl", false).getBody(),
				StandardCharsets.UTF_8);
		var manifest = new ObjectMapper().readTree(body.lines().findFirst().orElseThrow()).path("data");

		assertThat(manifest.path("integrityIssues").toString()).contains("missing-stage-run");
		assertThat(manifest.path("objectiveEvidenceStatus").path("9").asText()).isEqualTo("COMPLETE");
		assertThat(manifest.path("objectiveEvidenceStatus").has("12")).isFalse();
	}

	@Test
	void integrityUsesPersistedMergedPointsRatherThanTreatingLineageAsItsOwnProof() throws Exception {
		FirebaseService firebase = mock(FirebaseService.class);
		Date occurredAt = Date.from(Instant.parse("2026-01-01T12:00:00Z"));
		when(firebase.queryValidationExportEvents(any(), any(), anyString(), anyInt()))
				.thenReturn(List.of(Map.of("eventId", "e1", "workflowId", "job-1", "clientSource", "WEB", "eventType",
						"JOB_COMPLETED", "occurredAt", occurredAt, "objectiveCodes", List.of(9))));
		when(firebase.queryValidationExportEvidence(eq("multiSourceJobs"), anyMap(), anyInt()))
				.thenReturn(List.of(Map.of("jobId", "job-1", "status", "COMPLETE", "sourceCount", 2,
						"finalTranscriptionCompletedAt", occurredAt, "mergeStartedAt", occurredAt,
						"mergedSummaryAvailableAt", occurredAt, "mergeLatencyMs", 10)));
		when(firebase.queryValidationExportEvidence(eq("summaries"), anyMap(), anyInt()))
				.thenReturn(List.of(Map.of("summaryId", "summary-1", "recordingId", "job-1", "summaryKeyPoints",
						List.of(Map.of("keyPointId", "merged-point-1", "sourceFileId", "source-a")))));
		when(firebase.queryValidationExportEvidence(eq("sourceFiles"), anyMap(), anyInt()))
				.thenReturn(List.of(Map.of("jobId", "job-1", "sourceFileId", "source-a"),
						Map.of("jobId", "job-1", "sourceFileId", "source-b")));
		when(firebase.queryValidationExportEvidence(eq("sourceKeyPoints"), anyMap(), anyInt())).thenReturn(
				List.of(Map.of("jobId", "job-1", "sourceFileId", "source-a", "keyPointId", "source-point-1")));
		when(firebase.queryValidationExportEvidence(eq("multiSourceStageRuns"), anyMap(), anyInt()))
				.thenReturn(List.of(run("SOURCE_KEY_POINT_EXTRACTION", 1, 1), run("DEDUPLICATION", 0, 1),
						run("ATTRIBUTION", 1, 1), zeroRun("ALIGNMENT")));
		ValidationExportController controller = new ValidationExportController(firebase, new ObjectMapper());

		String body = new String(controller
				.export("2026-01-01T00:00:00Z", "2026-01-02T00:00:00Z", null, "WEB", "jsonl", false).getBody(),
				StandardCharsets.UTF_8);
		var manifest = new ObjectMapper().readTree(body.lines().findFirst().orElseThrow()).path("data");

		assertThat(manifest.path("integrityIssues").toString())
				.contains("mergedKeyPoint:merged-point-1:missing-lineage-or-attribution");
	}

	@Test
	void mergeLatencyIsDescriptiveAtExactlyTwoMinutes() throws Exception {
		FirebaseService firebase = mock(FirebaseService.class);
		Date occurredAt = Date.from(Instant.parse("2026-01-01T12:00:00Z"));
		when(firebase.queryValidationExportEvents(any(), any(), anyString(), anyInt()))
				.thenReturn(List.of(Map.of("eventId", "e1", "workflowId", "job-1", "clientSource", "WEB", "eventType",
						"BATCH_VALIDATED", "occurredAt", occurredAt, "objectiveCodes", List.of(9, 12))));
		when(firebase.queryValidationExportEvidence(eq("multiSourceJobs"), anyMap(), anyInt()))
				.thenReturn(List.of(Map.of("jobId", "job-1", "status", "COMPLETE", "sourceCount", 2,
						"finalTranscriptionCompletedAt", occurredAt, "mergeStartedAt", occurredAt,
						"mergedSummaryAvailableAt", occurredAt, "mergeLatencyMs", 120_000)));
		when(firebase.queryValidationExportEvidence(eq("sourceFiles"), anyMap(), anyInt()))
				.thenReturn(List.of(Map.of("jobId", "job-1", "sourceFileId", "media-1", "sourceKind", "MEDIA"),
						Map.of("jobId", "job-1", "sourceFileId", "media-2", "sourceKind", "MEDIA")));
		ValidationExportController controller = new ValidationExportController(firebase, new ObjectMapper());

		String body = new String(controller
				.export("2026-01-01T00:00:00Z", "2026-01-02T00:00:00Z", null, "WEB", "jsonl", false).getBody(),
				StandardCharsets.UTF_8);
		var latency = new ObjectMapper().readTree(body.lines().findFirst().orElseThrow()).path("data")
				.path("module3MergeLatencyMetrics");

		assertThat(latency.path("media").path("medianMs").asLong()).isEqualTo(120_000);
		assertThat(latency.path("assessment").asText()).isEqualTo("DESCRIPTIVE_ONLY");
		assertThat(latency.has("targetMsExclusive")).isFalse();
	}

	@Test
	void descriptiveLatencyUsesSeparateMediaAndDocumentClocks() throws Exception {
		FirebaseService firebase = mock(FirebaseService.class);
		Date occurredAt = Date.from(Instant.parse("2026-01-01T12:00:00Z"));
		when(firebase.queryValidationExportEvents(any(), any(), anyString(), anyInt())).thenReturn(List.of(
				Map.of("workflowId", "media", "clientSource", "WEB", "eventType", "BATCH_VALIDATED", "occurredAt",
						occurredAt),
				Map.of("workflowId", "docs", "clientSource", "WEB", "eventType", "BATCH_VALIDATED", "occurredAt",
						occurredAt)));
		when(firebase.queryValidationExportEvidence(eq("multiSourceJobs"), anyMap(), anyInt())).thenReturn(List.of(
				Map.of("jobId", "media", "status", "COMPLETE", "sourceCount", 2, "mergeLatencyMs", 180_000),
				Map.of("jobId", "docs", "status", "COMPLETE", "sourceCount", 2, "documentMergeLatencyMs", 45_000)));
		when(firebase.queryValidationExportEvidence(eq("sourceFiles"), anyMap(), anyInt()))
				.thenReturn(List.of(Map.of("jobId", "media", "sourceFileId", "media-1", "sourceKind", "MEDIA"),
						Map.of("jobId", "docs", "sourceFileId", "doc-1", "sourceKind", "DOCUMENT")));
		ValidationExportController controller = new ValidationExportController(firebase, new ObjectMapper());
		String body = new String(controller
				.export("2026-01-01T00:00:00Z", "2026-01-02T00:00:00Z", null, "WEB", "jsonl", false).getBody(),
				StandardCharsets.UTF_8);
		var latency = new ObjectMapper().readTree(body.lines().findFirst().orElseThrow()).path("data")
				.path("module3MergeLatencyMetrics");
		assertThat(latency.path("media").path("medianMs").asLong()).isEqualTo(180_000);
		assertThat(latency.path("documentOnly").path("medianMs").asLong()).isEqualTo(45_000);
		assertThat(latency.path("media").path("startEvent").asText()).isEqualTo("FINAL_MEDIA_TRANSCRIPTION_COMPLETED");
		assertThat(latency.path("documentOnly").path("startEvent").asText()).isEqualTo("DOCUMENT_EXTRACTION_STARTED");
	}

	@Test
	void manifestRequiresQualityReportsForMultiSourceMediaButNotDocuments() throws Exception {
		FirebaseService firebase = mock(FirebaseService.class);
		Date occurredAt = Date.from(Instant.parse("2026-01-01T12:00:00Z"));
		when(firebase.queryValidationExportEvents(any(), any(), anyString(), anyInt())).thenReturn(List.of(
				Map.of("eventId", "e1", "workflowId", "job-1", "workflowType", "MULTI_SOURCE", "clientSource", "WEB",
						"eventType", "PROCESSING_STARTED", "occurredAt", occurredAt, "objectiveCodes", List.of(6))));
		when(firebase.queryValidationExportEvidence(eq("sourceFiles"), anyMap(), anyInt()))
				.thenReturn(List.of(Map.of("jobId", "job-1", "sourceFileId", "media-1", "sourceKind", "MEDIA"),
						Map.of("jobId", "job-1", "sourceFileId", "doc-1", "sourceKind", "DOCUMENT")));
		ValidationExportController controller = new ValidationExportController(firebase, new ObjectMapper());

		String body = new String(controller
				.export("2026-01-01T00:00:00Z", "2026-01-02T00:00:00Z", null, "WEB", "jsonl", false).getBody(),
				StandardCharsets.UTF_8);
		var manifest = new ObjectMapper().readTree(body.lines().findFirst().orElseThrow()).path("data");

		assertThat(manifest.path("objectiveEvidenceStatus").path("6").asText()).isEqualTo("NOT_EVALUABLE");
		assertThat(manifest.path("objectiveIncompleteReasons").path("6").toString()).contains("MULTI_SOURCE:media-1")
				.doesNotContain("doc-1");
	}

	private Map<String, Object> zeroRun(String stage) {
		return run(stage, 0, 0);
	}

	private Map<String, Object> run(String stage, int candidateCount, int outputCount) {
		return Map.of("stageRunId", stage, "jobId", "job-1", "stage", stage, "status", "COMPLETED", "candidateCount",
				candidateCount, "outputCount", outputCount, "algorithmVersion", "test-v1", "completedAt",
				"2026-01-01T12:00:00Z");
	}

	private List<Map<String, Object>> lifecycleEvents(String jobId, Date occurredAt) {
		return java.util.stream.IntStream.range(0, 6)
				.mapToObj(index -> Map.<String, Object>of("eventId", "e" + index, "workflowId", jobId, "workflowType",
						"MULTI_SOURCE", "clientSource", "WEB", "eventType",
						List.of("BATCH_VALIDATED", "JOB_ACCEPTED", "ALL_SOURCES_UPLOADED", "JOB_QUEUED",
								"PROCESSING_STARTED", "JOB_COMPLETED").get(index),
						"occurredAt", occurredAt, "objectiveCodes", List.of(9)))
				.toList();
	}
}
