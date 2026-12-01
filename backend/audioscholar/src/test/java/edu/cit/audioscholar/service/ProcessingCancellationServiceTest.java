package edu.cit.audioscholar.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import edu.cit.audioscholar.model.AudioMetadata;

class ProcessingCancellationServiceTest {
	private final FirebaseService firebase = mock(FirebaseService.class);
	private final AudioProcessingService audio = mock(AudioProcessingService.class);
	private final SourceFileService sources = mock(SourceFileService.class);
	private final ProcessingCancellationService service = new ProcessingCancellationService(firebase, audio, sources);

	@Test
	void uploadKeysAreScopedToOwnerAndKind() {
		String id = UploadIdentity.id("multi-source", "user", "key");
		assertEquals(id, UploadIdentity.id("multi-source", "user", "key"));
		assertNotEquals(id, UploadIdentity.id("multi-source", "other", "key"));
		assertNotEquals(id, UploadIdentity.id("single-source", "user", "key"));
		assertThrows(IllegalArgumentException.class, () -> UploadIdentity.id("bad", "user", "key"));
		assertThrows(IllegalArgumentException.class, () -> UploadIdentity.id("single-source", "user", ""));
	}

	@Test
	void cancelsBeforeAdmissionAndReusesSingleSourceCleanup() {
		when(firebase.getAudioMetadataCollectionName()).thenReturn("audioMetadata");
		String id = UploadIdentity.id("single-source", "user", "key");
		when(audio.getAudioMetadataById(id)).thenReturn(new AudioMetadata());
		when(audio.deleteAudioMetadata(id)).thenReturn(true);
		service.cancelUpload("single-source", "key", "user");
		var order = inOrder(firebase, audio);
		order.verify(firebase).markProcessingCancelled("audioMetadata", id, "user", true, false);
		order.verify(audio).deleteAudioMetadata(id);
		verify(firebase).deleteData("audioMetadata", id);
	}

	@Test
	void unauthorizedCancellationNeverDeletesAnything() {
		doThrow(new SecurityException()).when(firebase).markProcessingCancelled("multiSourceJobs", "job", "other",
				false, false);
		assertThrows(SecurityException.class, () -> service.cancel("multi-source", "job", "other", false));
		verifyNoInteractions(sources, audio);
		verify(firebase, never()).deleteData(any(), any());
	}

	@Test
	void multiSourceDeletionFencesAndRemovesEachSourceAndJob() {
		when(sources.findByJobId("job")).thenReturn(List.of(Map.of("sourceFileId", "a", "storageObjectId", "file")));
		service.cancel("multi-source", "job", "user", false);
		verify(firebase).saveData(eq("processingCancellations"), eq("a"), any());
		verify(sources).delete(argThat(source -> source.getStorageObjectId().equals("file")));
		verify(firebase).deleteData("multiSourceJobs", "job");
	}

	@Test
	void failedCleanupKeepsTheJobForRetry() {
		when(sources.findByJobId("job")).thenReturn(List.of(Map.of("sourceFileId", "a", "storageObjectId", "file")));
		doThrow(new IllegalStateException("storage offline")).when(sources).delete(any());
		assertThrows(IllegalStateException.class, () -> service.cancel("multi-source", "job", "user", false));
		verify(firebase, never()).deleteData("multiSourceJobs", "job");
	}
}
