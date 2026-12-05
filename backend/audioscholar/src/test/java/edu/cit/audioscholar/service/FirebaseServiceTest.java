package edu.cit.audioscholar.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;

import com.google.cloud.firestore.DocumentSnapshot;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseAuthException;
import com.google.firebase.auth.UserRecord;

import edu.cit.audioscholar.model.AudioMetadata;

@ExtendWith(MockitoExtension.class)
public class FirebaseServiceTest {

	@Mock
	private FirebaseAuth firebaseAuth;

	@Mock
	private UserRecord userRecord;

	@Spy
	@InjectMocks
	private FirebaseService firebaseService;

	@Test
	public void testCreateCustomToken_Success() throws FirebaseAuthException {
		doReturn(firebaseAuth).when(firebaseService).getFirebaseAuth();
		String uid = "testUid";
		String expectedToken = "testToken";

		when(firebaseAuth.getUser(uid)).thenReturn(userRecord);
		when(firebaseAuth.createCustomToken(uid)).thenReturn(expectedToken);

		String actualToken = firebaseService.createCustomToken(uid);

		assertEquals(expectedToken, actualToken);
	}

	@Test
	public void testCreateCustomToken_BlankUid() {
		assertThrows(IllegalArgumentException.class, () -> {
			firebaseService.createCustomToken("");
		});
	}

	@Test
	public void testCreateCustomToken_UserNotFound() throws FirebaseAuthException {
		doReturn(firebaseAuth).when(firebaseService).getFirebaseAuth();
		String uid = "nonExistentUid";

		when(firebaseAuth.getUser(uid)).thenThrow(FirebaseAuthException.class);

		assertThrows(FirebaseAuthException.class, () -> {
			firebaseService.createCustomToken(uid);
		});
	}

	@Test
	void firestoreMapperPreservesValidationAttemptIdentity() {
		DocumentSnapshot document = mock(DocumentSnapshot.class);
		when(document.exists()).thenReturn(true);
		when(document.getId()).thenReturn("metadata-1");
		when(document.getData()).thenReturn(Map.of("recordingId", "recording-1", "clientSource", "WEB",
				"processingAttempt", 3, "attemptId", "recording-1:3", "studySessionId", "anonymous-session",
				"audioFingerprint", "fingerprint", "measurementIncomplete", true, "status", "FAILED"));

		AudioMetadata metadata = firebaseService.fromDocumentSnapshot(document);

		assertEquals("WEB", metadata.getClientSource());
		assertEquals(3, metadata.getProcessingAttempt());
		assertEquals("recording-1:3", metadata.getAttemptId());
		assertEquals("anonymous-session", metadata.getStudySessionId());
		assertEquals("fingerprint", metadata.getAudioFingerprint());
		assertEquals(true, metadata.isMeasurementIncomplete());
	}
	@Test
	void exportEventsApplyHalfOpenDateRangeAndClientBeforeBoundedRead() throws Exception {
		var db = mock(com.google.cloud.firestore.Firestore.class);
		var collection = mock(com.google.cloud.firestore.CollectionReference.class);
		var query = mock(com.google.cloud.firestore.Query.class, org.mockito.Mockito.RETURNS_SELF);
		var snapshot = mock(com.google.cloud.firestore.QuerySnapshot.class);
		org.springframework.test.util.ReflectionTestUtils.setField(firebaseService, "firestore", db);
		when(db.collection("validationEvents")).thenReturn(collection);
		when(collection.whereEqualTo("clientSource", "WEB")).thenReturn(query);
		when(query.get()).thenReturn(com.google.api.core.ApiFutures.immediateFuture(snapshot));
		when(snapshot.getDocuments()).thenReturn(java.util.List.of());
		var start = java.time.Instant.parse("2026-01-01T00:00:00Z");
		var end = start.plusSeconds(86400);
		assertEquals(java.util.List.of(), firebaseService.queryValidationExportEvents(start, end, "WEB", 5000));
		org.mockito.Mockito.verify(query).whereGreaterThanOrEqualTo("occurredAt",
				com.google.cloud.Timestamp.ofTimeSecondsAndNanos(start.getEpochSecond(), 0));
		org.mockito.Mockito.verify(query).whereLessThan("occurredAt",
				com.google.cloud.Timestamp.ofTimeSecondsAndNanos(end.getEpochSecond(), 0));
		org.mockito.Mockito.verify(query).limit(5001);
		var failure = io.grpc.Status.PERMISSION_DENIED.withDescription("test permission failure").asRuntimeException();
		when(query.get()).thenReturn(com.google.api.core.ApiFutures.immediateFailedFuture(failure));
		var error = assertThrows(edu.cit.audioscholar.exception.FirestoreInteractionException.class,
				() -> firebaseService.queryValidationExportEvents(start, end, "WEB", 5000));
		org.assertj.core.api.Assertions.assertThat(error).hasMessageContaining("collection=validationEvents")
				.hasMessageContaining("fields=[clientSource, occurredAt]").hasRootCause(failure);
		org.junit.jupiter.api.Assertions.assertFalse(Thread.currentThread().isInterrupted());
	}

	@Test
	void exportLinksBatchThirtyIdsAndRejectOverflowInsteadOfTruncating() throws Exception {
		var db = mock(com.google.cloud.firestore.Firestore.class);
		var collection = mock(com.google.cloud.firestore.CollectionReference.class);
		var query = mock(com.google.cloud.firestore.Query.class, org.mockito.Mockito.RETURNS_SELF);
		var snapshot = mock(com.google.cloud.firestore.QuerySnapshot.class);
		org.springframework.test.util.ReflectionTestUtils.setField(firebaseService, "firestore", db);
		when(db.collection("summaries")).thenReturn(collection);
		when(collection.whereIn(org.mockito.ArgumentMatchers.eq("recordingId"), org.mockito.ArgumentMatchers.anyList()))
				.thenReturn(query);
		when(query.get()).thenReturn(com.google.api.core.ApiFutures.immediateFuture(snapshot));
		when(snapshot.getDocuments()).thenReturn(java.util.List.of());
		var ids = java.util.stream.IntStream.range(0, 31).mapToObj(i -> "recording-" + i)
				.collect(java.util.stream.Collectors.toSet());
		assertEquals(java.util.List.of(),
				firebaseService.queryValidationExportEvidence("summaries", Map.of("recordingId", ids), 10000));
		org.mockito.Mockito.verify(collection, org.mockito.Mockito.times(2))
				.whereIn(org.mockito.ArgumentMatchers.eq("recordingId"), org.mockito.ArgumentMatchers.anyList());
		org.mockito.Mockito.verify(collection, org.mockito.Mockito.never()).get();
		var document = mock(com.google.cloud.firestore.QueryDocumentSnapshot.class);
		when(document.getData()).thenAnswer(invocation -> new java.util.HashMap<>(Map.of("summaryId", "s1")));
		when(document.getId()).thenReturn("s1");
		when(snapshot.getDocuments()).thenReturn(java.util.List.of(document));
		var error = assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> firebaseService
				.queryValidationExportEvidence("summaries", Map.of("recordingId", java.util.Set.of("r1")), 0));
		assertEquals(422, error.getStatusCode().value());
		var failure = io.grpc.Status.UNAVAILABLE.asRuntimeException();
		when(query.get()).thenReturn(com.google.api.core.ApiFutures.immediateFailedFuture(failure));
		var databaseError = assertThrows(edu.cit.audioscholar.exception.FirestoreInteractionException.class,
				() -> firebaseService.queryValidationExportEvidence("summaries",
						Map.of("recordingId", java.util.Set.of("private-recording-id")), 100));
		org.assertj.core.api.Assertions.assertThat(databaseError).hasMessageContaining("collection=summaries")
				.hasMessageContaining("fields=[recordingId]").hasMessageContaining("batch=1").hasRootCause(failure);
		org.assertj.core.api.Assertions.assertThat(databaseError.getMessage()).doesNotContain("private-recording-id");
	}

	@Test
	void exportMetadataSeparatesDocumentIdsFromRecordingIdsAndDeduplicatesMatches() throws Exception {
		var db = mock(com.google.cloud.firestore.Firestore.class);
		var collection = mock(com.google.cloud.firestore.CollectionReference.class);
		var query = mock(com.google.cloud.firestore.Query.class, org.mockito.Mockito.RETURNS_SELF);
		var snapshot = mock(com.google.cloud.firestore.QuerySnapshot.class);
		org.springframework.test.util.ReflectionTestUtils.setField(firebaseService, "firestore", db);
		when(db.collection("audio_metadata")).thenReturn(collection);
		when(collection.whereIn(org.mockito.ArgumentMatchers.eq(com.google.cloud.firestore.FieldPath.documentId()),
				org.mockito.ArgumentMatchers.anyList())).thenReturn(query);
		when(collection.whereIn(org.mockito.ArgumentMatchers.eq("recordingId"), org.mockito.ArgumentMatchers.anyList()))
				.thenReturn(query);
		when(query.get()).thenReturn(com.google.api.core.ApiFutures.immediateFuture(snapshot));
		var document = mock(com.google.cloud.firestore.QueryDocumentSnapshot.class);
		when(document.getId()).thenReturn("metadata-1");
		when(document.getData())
				.thenAnswer(invocation -> new java.util.HashMap<>(Map.of("recordingId", "recording-1")));
		when(snapshot.getDocuments()).thenReturn(java.util.List.of(document));
		var ids = java.util.stream.IntStream.range(0, 100).mapToObj(i -> "recording-" + i)
				.collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new));
		var links = new java.util.LinkedHashMap<String, java.util.Set<String>>();
		links.put("__name__", ids);
		links.put("recordingId", ids);
		var rows = firebaseService.queryValidationExportEvidence("audio_metadata", links, 100);
		assertEquals(1, rows.size());
		assertEquals("metadata-1", rows.get(0).get("id"));
		for (int offset = 0; offset < 100; offset += 30) {
			var batch = new java.util.ArrayList<>(ids).subList(offset, Math.min(offset + 30, 100));
			org.mockito.Mockito.verify(collection).whereIn(com.google.cloud.firestore.FieldPath.documentId(), batch);
			org.mockito.Mockito.verify(collection).whereIn("recordingId", batch);
		}
		org.mockito.Mockito.verify(collection, org.mockito.Mockito.never())
				.where(org.mockito.ArgumentMatchers.any(com.google.cloud.firestore.Filter.class));
		org.mockito.Mockito.verify(collection, org.mockito.Mockito.never()).get();
		org.mockito.Mockito.verify(query).limit(101);
		org.mockito.Mockito.verify(query).limit(94);
		org.mockito.Mockito.clearInvocations(db, collection, query);
		assertEquals(java.util.List.of(), firebaseService.queryValidationExportEvidence("audio_metadata",
				Map.of("__name__", java.util.Set.of()), 100));
		org.mockito.Mockito.verifyNoInteractions(db, collection, query);
	}

}
