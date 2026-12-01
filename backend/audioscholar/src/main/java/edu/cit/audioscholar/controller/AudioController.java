package edu.cit.audioscholar.controller;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import edu.cit.audioscholar.dto.FavoriteStatusDto;
import edu.cit.audioscholar.dto.UpdateRecordingRequest;
import edu.cit.audioscholar.exception.InvalidAudioFileException;
import edu.cit.audioscholar.model.AudioMetadata;
import edu.cit.audioscholar.model.OutputType;
import edu.cit.audioscholar.model.Recording;
import edu.cit.audioscholar.model.User;
import edu.cit.audioscholar.service.AudioProcessingService;
import edu.cit.audioscholar.service.FirebaseService;
import edu.cit.audioscholar.service.NhostStorageService;
import edu.cit.audioscholar.service.ProcessingRetryService;
import edu.cit.audioscholar.service.ProcessingRetryService.RetryNotReadyException;
import edu.cit.audioscholar.service.RecordingService;
import edu.cit.audioscholar.service.UserService;
import edu.cit.audioscholar.service.ValidationEventService;

@RestController
@RequestMapping("/api/audio")
public class AudioController {

	private static final Logger log = LoggerFactory.getLogger(AudioController.class);
	private final AudioProcessingService audioProcessingService;
	private final RecordingService recordingService;
	private final FirebaseService firebaseService;
	private final UserService userService;
	private final NhostStorageService nhostStorageService;
	private final ProcessingRetryService processingRetryService;
	@Autowired(required = false)
	private ValidationEventService validationEvents;

	private static final Set<String> ALLOWED_AUDIO_TYPES = Set.of("audio/mpeg", "audio/mp3", "audio/wav", "audio/x-wav",
			"audio/aac", "audio/x-aac", "audio/ogg", "audio/flac", "audio/x-flac", "audio/aiff", "audio/x-aiff",
			"audio/vnd.dlna.adts", "audio/mp4", "audio/m4a", "audio/x-m4a");
	private static final List<String> ALLOWED_POWERPOINT_TYPES = Arrays.asList(
			"application/vnd.openxmlformats-officedocument.presentationml.presentation",
			"application/vnd.ms-powerpoint");
	private static final int DEFAULT_PAGE_SIZE = 20;

	public AudioController(AudioProcessingService audioProcessingService, RecordingService recordingService,
			FirebaseService firebaseService, UserService userService, NhostStorageService nhostStorageService,
			ProcessingRetryService processingRetryService) {
		this.audioProcessingService = audioProcessingService;
		this.recordingService = recordingService;
		this.firebaseService = firebaseService;
		this.userService = userService;
		this.nhostStorageService = nhostStorageService;
		this.processingRetryService = processingRetryService;
	}

	@PostMapping("/recordings/{recordingId}/retry-transcription")
	@PreAuthorize("isAuthenticated()")
	public ResponseEntity<?> retryTranscription(@PathVariable String recordingId) {
		return retryProcessing(recordingId);
	}

	@PostMapping("/recordings/{recordingId}/retry-processing")
	@PreAuthorize("isAuthenticated()")
	public ResponseEntity<?> retryProcessing(@PathVariable String recordingId) {
		try {
			Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
			return ResponseEntity.accepted().body(processingRetryService.retry(recordingId, authentication.getName()));
		} catch (IllegalArgumentException e) {
			return ResponseEntity.notFound().build();
		} catch (SecurityException e) {
			return ResponseEntity.status(HttpStatus.FORBIDDEN).body(e.getMessage());
		} catch (RetryNotReadyException e) {
			return ResponseEntity.status(HttpStatus.CONFLICT)
					.body(Map.of("message", e.getMessage(), "retryAfter", e.getRetryAfter()));
		} catch (IllegalStateException e) {
			return ResponseEntity.status(HttpStatus.CONFLICT).body(e.getMessage());
		}
	}

	@PostMapping("/upload")
	@PreAuthorize("isAuthenticated()")
	public ResponseEntity<?> uploadAudio(@RequestParam("audioFile") MultipartFile audioFile,
			@RequestParam(value = "powerpointFile", required = false) MultipartFile powerpointFile,
			@RequestParam(value = "title", required = false) String title,
			@RequestParam(value = "description", required = false) String description,
			@RequestParam(value = "outputType", required = false) String outputType,
			@RequestHeader(value = "X-AudioScholar-Client", required = false) String clientHeader,
			@RequestHeader(value = "X-Upload-Key", required = false) String uploadKey) throws IOException {
		log.info("Received request to /api/audio/upload with audio and potentially PowerPoint");
		Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
		if (authentication == null || !authentication.isAuthenticated()) {
			log.warn("Upload attempt failed: User not authenticated.");
			return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("User not authenticated.");
		}
		String userId = authentication.getName();
		log.info("Processing upload for authenticated User ID: {}", userId);

		if (audioFile.isEmpty()) {
			log.warn("Upload attempt failed for user {}: Audio file is empty.", userId);
			recordRejected(clientHeader, "EMPTY_AUDIO");
			return ResponseEntity.badRequest().body("Audio file cannot be empty.");
		}
		try {
			OutputType.fromValue(outputType);
		} catch (IllegalArgumentException e) {
			recordRejected(clientHeader, "INVALID_OUTPUT_TYPE");
			return ResponseEntity.badRequest()
					.body("Please select Notes, Study Material, or Review Material before processing.");
		}
		String audioContentType = audioFile.getContentType();
		log.debug("Reported audio content type: {}", audioContentType);
		if (audioContentType == null || !isAllowedAudioType(audioContentType)) {
			log.warn("Upload attempt failed for user {}: Invalid audio file type \'{}\'. Allowed types: {}", userId,
					audioContentType, ALLOWED_AUDIO_TYPES);
			recordRejected(clientHeader, "UNSUPPORTED_AUDIO_TYPE");
			return ResponseEntity.status(HttpStatus.UNSUPPORTED_MEDIA_TYPE)
					.body("Invalid audio file type. Allowed types: " + ALLOWED_AUDIO_TYPES);
		}

		if (powerpointFile != null && !powerpointFile.isEmpty()) {
			String pptxContentType = powerpointFile.getContentType();
			log.debug("Reported PowerPoint content type: {}", pptxContentType);
			if (pptxContentType == null || !isAllowedPowerpointType(pptxContentType)) {
				log.warn("Upload attempt failed for user {}: Invalid PowerPoint file type \'{}\'. Allowed types: {}",
						userId, pptxContentType, ALLOWED_POWERPOINT_TYPES);
				recordRejected(clientHeader, "UNSUPPORTED_POWERPOINT_TYPE");
				return ResponseEntity.status(HttpStatus.UNSUPPORTED_MEDIA_TYPE)
						.body("Invalid PowerPoint file type. Allowed types: " + ALLOWED_POWERPOINT_TYPES);
			}
			log.info("Valid PowerPoint file provided: {}", powerpointFile.getOriginalFilename());
		} else {
			log.info("No PowerPoint file provided or it is empty.");
			powerpointFile = null;
		}

		Optional<String> optTitle = Optional.ofNullable(title).filter(s -> !s.isBlank());
		Optional<String> optDescription = Optional.ofNullable(description).filter(s -> !s.isBlank());

		log.info("Received valid upload request for audio file: {} from user: {}", audioFile.getOriginalFilename(),
				userId);

		AudioMetadata initialMetadata;
		try {
			initialMetadata = audioProcessingService.queueFilesForUpload(audioFile, powerpointFile,
					optTitle.orElse(null), optDescription.orElse(null), outputType, userId, clientHeader, uploadKey);
		} catch (InvalidAudioFileException rejected) {
			recordRejected(clientHeader, "FILE_VALIDATION_REJECTED");
			throw rejected;
		}

		log.info("Successfully queued file(s) for upload. Metadata ID: {}, Status: {}, User ID: {}",
				initialMetadata.getId(), initialMetadata.getStatus(), userId);

		return ResponseEntity.status(HttpStatus.ACCEPTED).body(initialMetadata);
	}

	private void recordRejected(String clientHeader, String reasonCode) {
		if (validationEvents != null)
			validationEvents.recordRejectedRequest(clientHeader, reasonCode);
	}

	private boolean isAllowedAudioType(String contentType) {
		if (contentType == null)
			return false;
		return ALLOWED_AUDIO_TYPES.contains(contentType.toLowerCase());
	}

	private boolean isAllowedPowerpointType(String contentType) {
		if (contentType == null)
			return false;
		return ALLOWED_POWERPOINT_TYPES.contains(contentType.toLowerCase());
	}

	@GetMapping("/metadata")
	@PreAuthorize("isAuthenticated()")
	public ResponseEntity<?> getMyMetadata(@RequestParam(value = "pageSize", required = false) Integer pageSize,
			@RequestParam(value = "lastId", required = false) String lastDocumentId) {
		int effectivePageSize = (pageSize != null && pageSize > 0) ? pageSize : DEFAULT_PAGE_SIZE;
		log.info("Received request to /api/audio/metadata with pageSize={}, lastId={}", effectivePageSize,
				lastDocumentId);
		Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
		String userId = authentication.getName();
		log.info("Fetching metadata for user ID: {}", userId);

		List<AudioMetadata> metadataList = audioProcessingService.getAudioMetadataListForUser(userId, effectivePageSize,
				lastDocumentId);

		// Populate isFavorite flag
		User user = userService.getUserById(userId);
		List<String> favorites = user != null ? user.getFavoriteRecordingIds() : java.util.Collections.emptyList();
		List<AudioMetadata> enrichedList = metadataList.stream().map(m -> {
			AudioMetadata copy = AudioMetadata.fromMap(m.toMap());
			copy.setFavorite(favorites.contains(m.getRecordingId()));
			return copy;
		}).collect(java.util.stream.Collectors.toList());

		log.info("Successfully retrieved {} metadata records for user {} (page)", enrichedList.size(), userId);
		return ResponseEntity.ok(enrichedList);
	}

	@DeleteMapping("/metadata/{id}")
	@PreAuthorize("isAuthenticated()")
	public ResponseEntity<?> deleteMetadata(@PathVariable String id) {
		log.info("Received request to /api/audio/metadata/{}", id);
		Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
		String userId = authentication.getName();

		log.info("User {} requesting deletion of metadata with ID: {}", userId, id);

		AudioMetadata metadata = audioProcessingService.getAudioMetadataById(id);

		if (metadata == null) {
			log.warn("Metadata not found for ID: {}, requested by user {}", id, userId);
			return ResponseEntity.notFound().build();
		}

		if (metadata.getUserId() == null || !metadata.getUserId().equals(userId)) {
			log.warn("User {} attempted to delete metadata {} owned by user {}", userId, id,
					metadata.getUserId() != null ? metadata.getUserId() : "null");
			return ResponseEntity.status(HttpStatus.FORBIDDEN)
					.body("You do not have permission to delete this resource.");
		}

		boolean success = audioProcessingService.deleteAudioMetadata(id);
		if (success) {
			log.info("Successfully deleted metadata {} by user {}", id, userId);
			return ResponseEntity.noContent().build();
		} else {
			log.error("Service reported failure to delete metadata {} by user {} after authorization check.", id,
					userId);
			return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body("Failed to delete metadata.");
		}
	}

	@GetMapping("/recordings/{recordingId}")
	@PreAuthorize("isAuthenticated()")
	public ResponseEntity<?> getRecordingDetails(@PathVariable String recordingId) {
		log.info("Received request to GET /api/audio/recordings/{}", recordingId);
		Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
		String userId = authentication.getName();

		AudioMetadata metadata = firebaseService.getAudioMetadataByRecordingId(recordingId);
		if (metadata == null) {
			log.warn("AudioMetadata not found for recording ID: {}", recordingId);
			return ResponseEntity.notFound().build();
		}

		if (!userId.equals(metadata.getUserId())) {
			log.warn("User {} attempted to access recording {} owned by user {}", userId, recordingId,
					metadata.getUserId());
			return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
		}

		// Populate isFavorite flag
		User user = userService.getUserById(userId);
		List<String> favorites = user != null ? user.getFavoriteRecordingIds() : java.util.Collections.emptyList();
		AudioMetadata copy = AudioMetadata.fromMap(metadata.toMap());
		copy.setFavorite(favorites.contains(metadata.getRecordingId()));

		return ResponseEntity.ok(copy);
	}

	@GetMapping("/recordings/{recordingId}/audio")
	@PreAuthorize("isAuthenticated()")
	public ResponseEntity<?> streamRecordingAudio(@PathVariable String recordingId) {
		log.info("Received request to GET /api/audio/recordings/{}/audio", recordingId);
		Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
		String userId = authentication.getName();

		AudioMetadata metadata = firebaseService.getAudioMetadataByRecordingId(recordingId);
		if (metadata == null) {
			log.warn("AudioMetadata not found for audio stream request: {}", recordingId);
			return ResponseEntity.notFound().build();
		}

		if (!userId.equals(metadata.getUserId())) {
			log.warn("User {} attempted to stream recording {} owned by user {}", userId, recordingId,
					metadata.getUserId());
			return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
		}

		String nhostFileId = metadata.getNhostFileId();
		if (nhostFileId == null || nhostFileId.isBlank()) {
			log.warn("Recording {} has no Nhost audio file ID.", recordingId);
			return ResponseEntity.notFound().build();
		}

		try {
			byte[] audioBytes = nhostStorageService.downloadFileBytes(nhostFileId);
			MediaType mediaType = MediaType.APPLICATION_OCTET_STREAM;
			if (metadata.getContentType() != null && !metadata.getContentType().isBlank()) {
				try {
					mediaType = MediaType.parseMediaType(metadata.getContentType());
				} catch (IllegalArgumentException e) {
					log.warn("Invalid content type '{}' for recording {}. Falling back to octet-stream.",
							metadata.getContentType(), recordingId);
				}
			}

			String filename = metadata.getFileName() != null ? metadata.getFileName() : "recording-audio";
			return ResponseEntity.ok().contentType(mediaType)
					.header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\"" + filename.replace("\"", "") + "\"")
					.body(audioBytes);
		} catch (Exception e) {
			log.error("Failed to stream audio for recording {}: {}", recordingId, e.getMessage(), e);
			return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body("Audio file could not be loaded.");
		}
	}

	@PostMapping("/recordings/{id}/favorite")
	@PreAuthorize("isAuthenticated()")
	public ResponseEntity<?> toggleFavorite(@PathVariable String id) {
		Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
		String userId = authentication.getName();
		log.info("Received request to toggle favorite for recording {} by user {}", id, userId);

		try {
			FavoriteStatusDto status = recordingService.toggleFavorite(userId, id);
			return ResponseEntity.ok(status);
		} catch (IllegalArgumentException e) {
			log.warn("Invalid request to toggle favorite: {}", e.getMessage());
			return ResponseEntity.badRequest().body(e.getMessage());
		} catch (Exception e) {
			log.error("Error toggling favorite for recording {}: {}", id, e.getMessage(), e);
			return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body("Failed to toggle favorite.");
		}
	}

	@PatchMapping("/recordings/{recordingId}")
	@PreAuthorize("isAuthenticated()")
	public ResponseEntity<?> updateRecording(@PathVariable String recordingId,
			@RequestBody UpdateRecordingRequest request) {
		log.info("Received request to PATCH /api/audio/recordings/{}", recordingId);
		Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
		String userId = authentication.getName();

		try {
			Recording recording = recordingService.getRecordingById(recordingId);
			if (recording == null) {
				log.warn("Recording not found for ID: {}", recordingId);
				return ResponseEntity.notFound().build();
			}

			if (!userId.equals(recording.getUserId())) {
				log.warn("User {} attempted to update recording {} owned by user {}", userId, recordingId,
						recording.getUserId());
				return ResponseEntity.status(HttpStatus.FORBIDDEN)
						.body("You do not have permission to update this recording.");
			}

			boolean updated = false;
			if (request.getTitle() != null) {
				recording.setTitle(request.getTitle());
				updated = true;
			}
			if (request.getDescription() != null) {
				recording.setDescription(request.getDescription());
				updated = true;
			}

			if (updated) {
				recordingService.updateRecording(recording);
				log.info("Successfully updated recording {}", recordingId);

				// Sync with AudioMetadata
				AudioMetadata metadata = firebaseService.getAudioMetadataByRecordingId(recordingId);
				if (metadata != null) {
					boolean metaUpdated = false;
					if (request.getTitle() != null) {
						metadata.setTitle(request.getTitle());
						metaUpdated = true;
					}
					if (request.getDescription() != null) {
						metadata.setDescription(request.getDescription());
						metaUpdated = true;
					}
					if (metaUpdated) {
						firebaseService.updateData(firebaseService.getAudioMetadataCollectionName(), metadata.getId(),
								metadata.toMap());
						log.info("Synced updates to AudioMetadata {}", metadata.getId());
					}
				}
			}

			return ResponseEntity.ok(recording);

		} catch (Exception e) {
			log.error("Error updating recording {}: {}", recordingId, e.getMessage(), e);
			return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body("Failed to update recording.");
		}
	}
}
