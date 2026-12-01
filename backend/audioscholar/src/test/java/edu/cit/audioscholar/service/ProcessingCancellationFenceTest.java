package edu.cit.audioscholar.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import com.google.api.core.ApiFutures;
import com.google.cloud.firestore.*;

class ProcessingCancellationFenceTest {
	private final Firestore firestore = mock(Firestore.class, RETURNS_DEEP_STUBS);
	private final Transaction tx = mock(Transaction.class);
	private final FirebaseService service = new FirebaseService("audioMetadata", "recommendations", null, null, null);
	private final DocumentSnapshot missing = mock(DocumentSnapshot.class);

	@BeforeEach
	void setup() throws Exception {
		ReflectionTestUtils.setField(service, "firestore", firestore);
		when(tx.get(any(DocumentReference.class))).thenReturn(ApiFutures.immediateFuture(missing));
		when(tx.getAll(any(DocumentReference[].class))).thenAnswer(call -> {
			java.util.List<DocumentSnapshot> snapshots = new java.util.ArrayList<>();
			for (Object argument : call.getArguments())
				snapshots.add(tx.get((DocumentReference) argument).get());
			return ApiFutures.immediateFuture(snapshots);
		});
		when(firestore.runTransaction(any())).thenAnswer(call -> {
			Transaction.Function<Object> function = call.getArgument(0);
			try {
				return ApiFutures.immediateFuture(function.updateCallback(tx));
			} catch (Exception failure) {
				return ApiFutures.immediateFailedFuture(failure);
			}
		});
	}

	private DocumentSnapshot document(String collection, String id, String owner, String status) throws Exception {
		DocumentSnapshot doc = mock(DocumentSnapshot.class);
		when(doc.exists()).thenReturn(true);
		when(doc.getString("userId")).thenReturn(owner);
		when(doc.getString("status")).thenReturn(status);
		when(tx.get(firestore.collection(collection).document(id))).thenReturn(ApiFutures.immediateFuture(doc));
		return doc;
	}

	@Test
	void refusesOtherOwnersAndAlreadyCompletedJobs() throws Exception {
		document("multiSourceJobs", "job", "owner", "COMPLETE");
		assertThrows(SecurityException.class,
				() -> service.markProcessingCancelled("multiSourceJobs", "job", "other", false, false));
		assertThrows(IllegalStateException.class,
				() -> service.markProcessingCancelled("multiSourceJobs", "job", "owner", false, false));
		verify(tx, never()).set(any(DocumentReference.class), any());
	}

	@Test
	void blocksLateWritesAndWorkerCheckpointsAfterCancellation() throws Exception {
		document("processingCancellations", "job", "owner", null);
		org.assertj.core.api.Assertions
				.assertThatThrownBy(() -> service.saveData("sourceFiles", "source", Map.of("jobId", "job")))
				.hasRootCauseInstanceOf(java.util.concurrent.CancellationException.class);
		org.assertj.core.api.Assertions
				.assertThatThrownBy(
						() -> service.saveDataBatch("transcriptSegments", Map.of("segment", Map.of("jobId", "job"))))
				.hasRootCauseInstanceOf(java.util.concurrent.CancellationException.class);
		assertFalse(service.saveJobIfNonterminal("multiSourceJobs", "job", Map.of("status", "PROCESSING")));
		assertFalse(service.claimQueuedJob("multiSourceJobs", "job"));
		verify(tx, never()).set(any(DocumentReference.class), any());
	}

	@Test
	void allowsUncancelledWrites() {
		assertDoesNotThrow(() -> service.saveData("sourceFiles", "source", Map.of("jobId", "job")));
		verify(tx).set(firestore.collection("sourceFiles").document("source"), (Object) Map.of("jobId", "job"));
	}

	@Test
	void retryAfterDeletionRetainsOwnershipChecks() throws Exception {
		document("processingCancellations", "job", "owner", null);
		assertDoesNotThrow(() -> service.markProcessingCancelled("multiSourceJobs", "job", "owner", false, false));
		assertThrows(SecurityException.class,
				() -> service.markProcessingCancelled("multiSourceJobs", "job", "other", false, false));
	}
}
