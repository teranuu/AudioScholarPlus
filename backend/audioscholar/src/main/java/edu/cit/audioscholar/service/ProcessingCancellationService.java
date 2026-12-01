package edu.cit.audioscholar.service;

import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;

@Service
public class ProcessingCancellationService {
	private final FirebaseService firebase;
	private final AudioProcessingService audio;
	private final SourceFileService sources;

	public ProcessingCancellationService(FirebaseService firebase, AudioProcessingService audio,
			SourceFileService sources) {
		this.firebase = firebase;
		this.audio = audio;
		this.sources = sources;
	}

	public String cancelUpload(String kind, String key, String userId) {
		String id = UploadIdentity.id(kind, userId, key);
		cancel(kind, id, userId, true);
		return id;
	}

	public void cancel(String kind, String id, String userId, boolean allowMissing) {
		boolean multi = "multi-source".equals(kind);
		if (!multi && !"single-source".equals(kind))
			throw new IllegalArgumentException("Invalid process kind.");
		String collection = multi ? "multiSourceJobs" : firebase.getAudioMetadataCollectionName();
		firebase.markProcessingCancelled(collection, id, userId, allowMissing, false);
		if (multi) {
			for (Map<String, Object> row : sources.findByJobId(id)) {
				String sourceId = (String) row.get("sourceFileId");
				firebase.saveData("processingCancellations", sourceId, Map.of("userId", userId));
				deleteMatches("qualityReports", "recordingId", sourceId);
				edu.cit.audioscholar.model.SourceFile source = new edu.cit.audioscholar.model.SourceFile();
				source.setSourceFileId(sourceId);
				source.setStorageObjectId((String) row.get("storageObjectId"));
				sources.delete(source);
			}
			for (String child : List.of("sourceTranscripts", "transcriptSegments", "mergedSummaries"))
				deleteMatches(child, "jobId", id);
		} else {
			// Reuse the existing storage, recording, summary, recommendation and temp-file
			// cleanup.
			if (audio.getAudioMetadataById(id) != null && !audio.deleteAudioMetadata(id))
				throw new IllegalStateException("Cancellation saved, but cleanup failed. Please retry deletion.");
		}
		for (String child : List.of("summaries", "summaryKeyPoints", "transcriptSegments", "qualityReports"))
			deleteMatches(child, "recordingId", id);
		firebase.deleteData(collection, id);
	}

	private void deleteMatches(String collection, String field, String id) {
		for (Map<String, Object> row : firebase.queryCollection(collection, field, id))
			firebase.deleteData(collection, (String) row.get("id"));
	}
}
