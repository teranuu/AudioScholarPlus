package edu.cit.audioscholar.service;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

import org.jaudiotagger.audio.AudioFile;
import org.jaudiotagger.audio.AudioFileIO;
import org.jaudiotagger.audio.AudioHeader;
import org.jaudiotagger.audio.exceptions.CannotReadException;
import org.jaudiotagger.audio.exceptions.InvalidAudioFrameException;
import org.jaudiotagger.audio.exceptions.ReadOnlyFileException;
import org.jaudiotagger.tag.TagException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.context.annotation.Lazy;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import com.google.cloud.Timestamp;

import edu.cit.audioscholar.config.RabbitMQConfig;
import edu.cit.audioscholar.dto.AudioProcessingMessage;
import edu.cit.audioscholar.exception.DeferredProcessingException;
import edu.cit.audioscholar.exception.FirestoreInteractionException;
import edu.cit.audioscholar.exception.GeminiRateLimitException;
import edu.cit.audioscholar.exception.NonRetryableTaskException;
import edu.cit.audioscholar.model.AudioMetadata;
import edu.cit.audioscholar.model.ProcessingStatus;
import edu.cit.audioscholar.model.Recording;
import edu.cit.audioscholar.util.RobustTaskExecutor;

@Service
@ConditionalOnProperty(name = "app.rabbitmq.enabled", havingValue = "true")
public class AudioTranscriptionListenerService {
	private static final Logger log = LoggerFactory.getLogger(AudioTranscriptionListenerService.class);
	private static final String CACHE_METADATA_BY_USER = "audioMetadataByUser";

	private final FirebaseService firebaseService;
	private final NhostStorageService nhostStorageService;
	private final TranscriptionOrchestrator transcriptionOrchestrator;
	private final RecordingService recordingService;
	private final QualityReportService qualityReportService;
	private final AudioProcessingGuardrailService guardrailService;
	private final CacheManager cacheManager;
	private final Path tempFileDir;
	private final ConfirmedRabbitPublisher confirmedRabbitPublisher;
	private final RobustTaskExecutor robustTaskExecutor;
	private final ProcessingStageClaimService stageClaimService;
	private final int recordingLookupMaxAttempts;
	private final long recordingLookupDelayMs;
	private final Map<String, ReentrantLock> metadataLocks = new ConcurrentHashMap<>();
	@org.springframework.beans.factory.annotation.Autowired(required = false)
	private TranscriptChunkRepository transcriptChunkRepository;
	@org.springframework.beans.factory.annotation.Autowired(required = false)
	private TranscriptClarityService transcriptClarityService;
	@org.springframework.beans.factory.annotation.Autowired(required = false)
	private ValidationEventService validationEvents;

	public AudioTranscriptionListenerService(FirebaseService firebaseService, NhostStorageService nhostStorageService,
			TranscriptionOrchestrator transcriptionOrchestrator, @Lazy RecordingService recordingService,
			QualityReportService qualityReportService, AudioProcessingGuardrailService guardrailService,
			CacheManager cacheManager, @Value("${app.temp-file-dir}") String tempFileDirStr,
			ConfirmedRabbitPublisher confirmedRabbitPublisher, RobustTaskExecutor robustTaskExecutor,
			ProcessingStageClaimService stageClaimService,
			@Value("${app.transcription.recording-lookup.max-attempts:6}") int recordingLookupMaxAttempts,
			@Value("${app.transcription.recording-lookup.delay-ms:2000}") long recordingLookupDelayMs) {
		this.firebaseService = firebaseService;
		this.nhostStorageService = nhostStorageService;
		this.transcriptionOrchestrator = transcriptionOrchestrator;
		this.recordingService = recordingService;
		this.qualityReportService = qualityReportService;
		this.guardrailService = guardrailService;
		this.cacheManager = cacheManager;
		this.tempFileDir = Paths.get(tempFileDirStr);
		this.confirmedRabbitPublisher = confirmedRabbitPublisher;
		this.robustTaskExecutor = robustTaskExecutor;
		this.stageClaimService = stageClaimService;
		this.recordingLookupMaxAttempts = Math.max(1, recordingLookupMaxAttempts);
		this.recordingLookupDelayMs = Math.max(0, recordingLookupDelayMs);
		try {
			Files.createDirectories(this.tempFileDir);
		} catch (IOException e) {
			log.error("Could not create temporary directory for listener: {}", this.tempFileDir.toAbsolutePath(), e);
		}
	}

	@RabbitListener(queues = RabbitMQConfig.TRANSCRIPTION_QUEUE_NAME, containerFactory = "transcriptionContainerFactory")
	public void handleAudioTranscriptionRequest(AudioProcessingMessage message) {
		String metadataId = message.getMetadataId();
		String userId = message.getUserId();
		log.info("[{}] Received transcription request for metadata ID from queue. Initial User ID: {}", metadataId,
				userId);

		if (metadataId == null || metadataId.isEmpty()) {
			log.error("Invalid transcription message: metadataId is null or empty. Aborting.");
			return;
		}

		Lock metadataLock = metadataLocks.computeIfAbsent(metadataId, id -> new ReentrantLock());
		if (!metadataLock.tryLock()) {
			log.info("[{}] Another thread is already processing this metadata ID. Skipping duplicate processing.",
					metadataId);
			return;
		}

		try {
			robustTaskExecutor.executeWithInfiniteRetry(metadataId, "transcribing audio", () -> {
				try {
					log.debug("[{}] Fetching AudioMetadata document...", metadataId);
					AudioMetadata metadata = requireMetadata(metadataId, message);
					String effectiveUserId = StringUtils.hasText(metadata.getUserId()) ? metadata.getUserId() : userId;
					log.info("[{}] Found metadata. Current status: {}, User: {}", metadataId, metadata.getStatus(),
							effectiveUserId);

					ProcessingStatus currentStatus = metadata.getStatus();

					if (metadata.isTranscriptionComplete()) {
						log.info("[{}] Skipping transcription as it is already marked as complete.", metadataId);

						checkCompletionAndTriggerSummarization(metadataId, effectiveUserId);
						return;
					}

					// Parallel Processing: Allow execution if status indicates parallel activity or
					// retries
					if (currentStatus != ProcessingStatus.UPLOAD_IN_PROGRESS
							&& currentStatus != ProcessingStatus.PROCESSING_QUEUED
							&& currentStatus != ProcessingStatus.PDF_CONVERTING
							&& currentStatus != ProcessingStatus.PDF_CONVERTING_API
							&& currentStatus != ProcessingStatus.PDF_CONVERSION_COMPLETE
							&& currentStatus != ProcessingStatus.TRANSCRIBING) {
						log.info(
								"[{}] Skipping transcription as metadata is already in status: {}. Transcription has likely been processed already.",
								metadataId, currentStatus);
						return;
					}

					ProcessingStageClaimService.ClaimResult claim = stageClaimService.claim(metadataId,
							ProcessingStatus.TRANSCRIBING, "TRANSCRIBING",
							EnumSet.of(ProcessingStatus.UPLOAD_IN_PROGRESS, ProcessingStatus.PROCESSING_QUEUED,
									ProcessingStatus.PDF_CONVERTING, ProcessingStatus.PDF_CONVERTING_API,
									ProcessingStatus.PDF_CONVERSION_COMPLETE),
							EnumSet.of(ProcessingStatus.SUMMARIZATION_QUEUED, ProcessingStatus.SUMMARIZING,
									ProcessingStatus.SUMMARY_COMPLETE, ProcessingStatus.RECOMMENDATIONS_QUEUED,
									ProcessingStatus.GENERATING_RECOMMENDATIONS, ProcessingStatus.COMPLETE,
									ProcessingStatus.COMPLETED_WITH_WARNINGS, ProcessingStatus.FAILED));
					if (!claim.claimed()) {
						log.info("[{}] Skipping transcription because claim was not acquired: {}", metadataId,
								claim.reason());
						return;
					}

					String recordingId = StringUtils.hasText(metadata.getRecordingId())
							? metadata.getRecordingId()
							: metadataId;
					log.debug("[{}] Fetching Recording document {}...", metadataId, recordingId);
					Recording recording = waitForRecordingWithAudioUrl(metadataId, recordingId, effectiveUserId);

					log.info("[{}] Found recording {}.", metadataId, recordingId);

					String originalFileName = metadata.getFileName() != null ? metadata.getFileName() : "audio.aac";
					Path tempFilePath = downloadAudioToFile(recording, metadataId);
					if (tempFilePath == null) {
						throw new RuntimeException("Failed to download audio file (downloadAudioToFile returned null)");
					}
					Path chunkWorkDirectory = tempFileDir.resolve(metadataId + "_transcription_chunks");

					try {
						try {
							String attemptId = StringUtils.hasText(metadata.getAttemptId())
									? metadata.getAttemptId()
									: metadataId + ":" + metadata.getProcessingAttempt();
							var qualityReport = qualityReportService.analyzeAndSave(metadataId, tempFilePath, attemptId,
									metadata.getAudioFingerprint(), metadataId, "SINGLE_SOURCE",
									metadata.getClientSource(), firebaseService.getAudioMetadataCollectionName());
							Map<String, Object> qualityUpdates = new HashMap<>();
							qualityUpdates.put("qualityReport", qualityReport.toMap());
							qualityUpdates.put("lastUpdated", Timestamp.now());
							firebaseService.updateDataWithMap(firebaseService.getAudioMetadataCollectionName(),
									metadataId, qualityUpdates);
							log.info("[{}] Quality report generated with status {} and {} issue(s).", metadataId,
									qualityReport.getStatus(), qualityReport.getIssues().size());
						} catch (Exception e) {
							log.warn("[{}] Quality report generation failed without blocking transcription: {}",
									metadataId, e.getMessage());
							firebaseService.updateDataWithMap(firebaseService.getAudioMetadataCollectionName(),
									metadataId, Map.of("measurementIncomplete", true));
						}

						metadata = requireMetadata(metadataId, message);
						if (metadata.isTranscriptionComplete()) {
							log.info(
									"[{}] Transcription was completed by another process while we were preparing. Skipping API call.",
									metadataId);
							checkCompletionAndTriggerSummarization(metadataId, effectiveUserId);
							return;
						}

						log.info("[{}] Starting transcription. Original Filename: {}, ContentType: {}", metadataId,
								originalFileName, metadata.getContentType());
						long transcriptionStart = System.currentTimeMillis();
						String transcript = transcriptionOrchestrator.transcribe(metadataId, tempFilePath,
								chunkWorkDirectory);
						log.info("[{}] Transcription orchestration took {} ms", metadataId,
								System.currentTimeMillis() - transcriptionStart);

						metadata = requireMetadata(metadataId, message);
						if (metadata.isTranscriptionComplete()) {
							log.info(
									"[{}] Transcription was completed by another process while we were transcribing. Skipping update.",
									metadataId);
							return;
						}

						log.info("[{}] Transcription completed successfully. Saving transcript and updating status.",
								metadataId);
						Map<String, Object> updates = new HashMap<>();
						updates.put("transcriptText", transcript);
						if ("DEEPGRAM"
								.equals(TranscriptionProviderSelection.stored(metadata.getTranscriptionProvider()))
								&& transcriptChunkRepository != null) {
							List<Map<String, Object>> segments = deepgramSegments(metadataId);
							if (transcriptClarityService != null) {
								segments.addAll(transcriptClarityService
										.buildSegments(transcript, metadata.getQualityReport()).stream()
										.map(edu.cit.audioscholar.model.TranscriptSegment::toMap).toList());
							}
							updates.put("transcriptSegments", segments);
						}
						updates.put("transcriptionComplete", true);
						updates.put("status", ProcessingStatus.TRANSCRIPTION_COMPLETE.name());
						updates.put("lastUpdated", Timestamp.now());

						log.info("[{}] Saving transcript with size: {} characters", metadataId,
								transcript != null ? transcript.length() : 0);

						firebaseService.updateDataWithMap(firebaseService.getAudioMetadataCollectionName(), metadataId,
								updates);
						log.info(
								"[{}] Successfully saved transcript, set transcriptionComplete=true, and status=TRANSCRIPTION_COMPLETE.",
								metadataId);
						invalidateCache(effectiveUserId);

						checkCompletionAndTriggerSummarization(metadataId, effectiveUserId);
					} finally {
						try {
							Files.deleteIfExists(tempFilePath);
							log.debug("[{}] Deleted temporary audio file: {}", metadataId, tempFilePath);
						} catch (IOException e) {
							log.warn("[{}] Failed to delete temporary audio file: {}", metadataId, e.getMessage());
						}
						deleteDirectoryQuietly(chunkWorkDirectory, metadataId);
					}
				} catch (Exception e) {
					// Wrap any checked exceptions or rethrow RuntimeExceptions to trigger retry
					if (e instanceof RuntimeException) {
						throw (RuntimeException) e;
					} else {
						throw new RuntimeException("Error during transcription process: " + e.getMessage(), e);
					}
				}
			});
		} catch (DeferredProcessingException e) {
			log.info("[{}] Deferring transcription retry until {} because {}", metadataId, e.getRetryAt(),
					e.getMessage());
			deferTranscription(metadataId, userId, e);
		} catch (NonRetryableTaskException e) {
			log.warn("[{}] Acknowledging non-retryable transcription request: {}", metadataId, e.getMessage());
			markTranscriptionFailedIfPresent(metadataId, userId, e, null);
		} catch (RuntimeException e) {
			GeminiRateLimitException rateLimit = findCause(e, GeminiRateLimitException.class);
			markTranscriptionFailedIfPresent(metadataId, userId, e, rateLimit);
		} finally {
			metadataLock.unlock();
			if (metadataLock instanceof ReentrantLock) {
				ReentrantLock reentrantLock = (ReentrantLock) metadataLock;
				if (!reentrantLock.isLocked() && !reentrantLock.hasQueuedThreads()) {
					metadataLocks.remove(metadataId);
				}
			}
		}
	}

	private AudioMetadata requireMetadata(String metadataId, AudioProcessingMessage message) {
		AudioMetadata metadata = firebaseService.getAudioMetadataById(metadataId);
		if (metadata == null) {
			log.warn("[{}] Stale transcription request: metadata document no longer exists. userId={}, nhostFileId={}",
					metadataId, message.getUserId(), message.getNhostFileId());
			throw new NonRetryableTaskException("Audio metadata no longer exists: " + metadataId);
		}
		return metadata;
	}

	private Recording waitForRecordingWithAudioUrl(String metadataId, String recordingId, @Nullable String userId)
			throws Exception {
		Recording lastRecording = null;
		for (int attempt = 1; attempt <= recordingLookupMaxAttempts; attempt++) {
			lastRecording = recordingService.getRecordingById(recordingId);
			if (lastRecording != null && StringUtils.hasText(lastRecording.getAudioUrl())) {
				return lastRecording;
			}

			if (attempt == recordingLookupMaxAttempts) {
				break;
			}

			log.warn("[{}] Recording/audioUrl not ready for recording {} (attempt {}/{}). Polling again in {}ms...",
					metadataId, recordingId, attempt, recordingLookupMaxAttempts, recordingLookupDelayMs);
			try {
				Thread.sleep(recordingLookupDelayMs);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new RuntimeException("Interrupted while waiting for audio URL", e);
			}
		}

		if (lastRecording == null) {
			updateMetadataStatusToFailed(metadataId, userId, "RECORDING_NOT_FOUND");
			throw new NonRetryableTaskException("Recording document was not found: " + recordingId);
		}

		updateMetadataStatusToFailed(metadataId, userId, "AUDIO_URL_NOT_AVAILABLE");
		throw new NonRetryableTaskException("Recording audioUrl was not available: " + recordingId);
	}

	private Path downloadAudioToFile(Recording recording, String metadataId) {
		if (recording.getAudioUrl() == null || recording.getAudioUrl().isEmpty()) {
			log.error("[{}] Recording object has no audioUrl. Cannot download.", metadataId);
			updateMetadataStatusToFailed(metadataId, recording.getUserId(), "Audio URL missing in Recording document.");
			return null;
		}
		String nhostId = extractNhostIdFromUrl(recording.getAudioUrl());
		if (nhostId == null) {
			log.error("[{}] Could not extract Nhost file ID from URL: {}", metadataId, recording.getAudioUrl());
			updateMetadataStatusToFailed(metadataId, recording.getUserId(), "Invalid Nhost Audio URL format.");
			return null;
		}

		String fileName = recording.getFileName();
		if (fileName == null || fileName.trim().isEmpty()) {
			fileName = "audio.mp3";
			log.info("[{}] No filename found in recording. Using default name: {}", metadataId, fileName);
		}

		Path tempFilePath = tempFileDir.resolve(metadataId + "_" + fileName);

		try {
			log.info("[{}] Downloading audio file with Nhost ID: {} to {}", metadataId, nhostId,
					tempFilePath.getFileName());
			nhostStorageService.downloadFileToPath(nhostId, tempFilePath);
			log.info("[{}] Audio downloaded successfully.", metadataId);
			return tempFilePath;
		} catch (IOException e) {
			log.error("[{}] Failed to download audio file from Nhost (ID: {}). Error: {}", metadataId, nhostId,
					e.getMessage(), e);
			updateMetadataStatusToFailed(metadataId, recording.getUserId(),
					"Failed to download audio file: " + e.getMessage());
			return null;
		} catch (Exception e) {
			log.error("[{}] Unexpected error downloading audio file from Nhost (ID: {}). Error: {}", metadataId,
					nhostId, e.getMessage(), e);
			updateMetadataStatusToFailed(metadataId, recording.getUserId(),
					"Unexpected download error: " + e.getMessage());
			return null;
		}
	}

	private Integer calculateAudioDuration(Path audioFilePath, String metadataId) {
		Integer durationSec = null;
		try {
			File audioFile = audioFilePath.toFile();
			String fileName = audioFilePath.getFileName().toString().toLowerCase();

			if (fileName.endsWith(".aac") || fileName.endsWith(".m4a")) {
				log.info(
						"[{}] AAC file detected: {}. JAudioTagger cannot reliably read AAC duration. Setting a default duration.",
						metadataId, audioFilePath.getFileName());
				return 600;
			}

			if (audioFile.exists() && audioFile.length() > 0) {
				AudioFile f = AudioFileIO.read(audioFile);
				AudioHeader header = f.getAudioHeader();
				if (header != null) {
					durationSec = header.getTrackLength();
					log.info("[{}] Calculated audio duration using JAudioTagger: {} seconds.", metadataId, durationSec);
					return durationSec;
				} else {
					log.warn("[{}] JAudioTagger could not read audio header for {}. Duration not calculated.",
							metadataId, audioFilePath.getFileName());
				}
			} else {
				log.warn("[{}] Temporary audio file {} does not exist or is empty. Cannot calculate duration.",
						metadataId, audioFilePath.toAbsolutePath());
			}
		} catch (CannotReadException | IOException | TagException | ReadOnlyFileException
				| InvalidAudioFrameException e) {
			log.warn(
					"[{}] JAudioTagger failed to read audio file {} for duration calculation. Error: {}. Proceeding without duration.",
					metadataId, audioFilePath.getFileName(), e.getMessage());
			log.debug("JAudioTagger exception details:", e);
		} catch (Exception e) {
			log.error("[{}] Unexpected error calculating duration using JAudioTagger for {}. Error: {}", metadataId,
					audioFilePath.getFileName(), e.getMessage(), e);
		}
		return null;
	}

	private void checkCompletionAndTriggerSummarization(String metadataId, @Nullable String userId) {
		Lock lock = null;
		try {
			lock = metadataLocks.computeIfAbsent(metadataId, k -> new ReentrantLock());
			lock.lock();
			log.debug("[{}] Acquired lock for trigger summarization check", metadataId);

			log.info("[{}] Checking if both transcription and PDF conversion are complete to trigger summarization...",
					metadataId);

			AudioMetadata latestMetadata = firebaseService.getAudioMetadataById(metadataId);

			if (latestMetadata == null) {
				log.error(
						"[{}] Failed to re-fetch metadata after transcription update. Cannot check for summarization trigger.",
						metadataId);
				return;
			}

			ProcessingStatus currentStatus = latestMetadata.getStatus();
			if (currentStatus == ProcessingStatus.SUMMARIZATION_QUEUED || currentStatus == ProcessingStatus.SUMMARIZING
					|| currentStatus == ProcessingStatus.SUMMARY_COMPLETE
					|| currentStatus == ProcessingStatus.RECOMMENDATIONS_QUEUED
					|| currentStatus == ProcessingStatus.GENERATING_RECOMMENDATIONS
					|| currentStatus == ProcessingStatus.COMPLETE || currentStatus == ProcessingStatus.FAILED) {

				log.info(
						"[{}] Summarization already triggered or completed (current status: {}). Skipping duplicate trigger.",
						metadataId, currentStatus);
				return;
			}

			boolean statusChangeInProgress = false;
			try {
				AudioMetadata checkMetadata = firebaseService.getAudioMetadataById(metadataId);

				if (checkMetadata != null) {
					ProcessingStatus checkStatus = checkMetadata.getStatus();

					if (checkStatus != currentStatus) {
						log.info(
								"[{}] Status changed from {} to {} while processing. Likely another service triggered summarization. Skipping.",
								metadataId, currentStatus, checkStatus);
						statusChangeInProgress = true;
					}
				}
			} catch (Exception e) {
				log.warn("[{}] Error during additional status check: {}. Proceeding with normal flow.", metadataId,
						e.getMessage());
			}

			if (statusChangeInProgress) {
				return;
			}

			boolean transcriptionDone = latestMetadata.isTranscriptionComplete();
			boolean pdfDone = latestMetadata.isPdfConversionComplete();
			boolean isAudioOnly = latestMetadata.isAudioOnly();
			boolean hasPptx = StringUtils.hasText(latestMetadata.getNhostPptxFileId());

			log.debug(
					"[{}] Completion status check: TranscriptionDone={}, PdfConversionDone={}, AudioOnly={}, HasPptx={}",
					metadataId, transcriptionDone, pdfDone, isAudioOnly, hasPptx);

			boolean readyForSummarization = transcriptionDone && (pdfDone || isAudioOnly || !hasPptx);

			if (readyForSummarization) {
				log.info(
						"[{}] Conditions met for summarization: AudioOnly={}, TranscriptionDone={}, PdfDone={}, HasPptx={}. Sending message to summarization queue.",
						metadataId, isAudioOnly, transcriptionDone, pdfDone, hasPptx);

				boolean statusUpdated = updateMetadataStatus(metadataId, userId, ProcessingStatus.SUMMARIZATION_QUEUED,
						null);

				if (!statusUpdated) {
					log.warn(
							"[{}] Failed to update status to SUMMARIZATION_QUEUED. Another process may have already claimed this task.",
							metadataId);
					return;
				}

				String messageId = UUID.randomUUID().toString();
				Map<String, String> messagePayload = new HashMap<>();
				messagePayload.put("metadataId", metadataId);
				messagePayload.put("messageId", messageId);

				confirmedRabbitPublisher.publishToProcessingExchange(RabbitMQConfig.SUMMARIZATION_ROUTING_KEY,
						messagePayload);

				log.info("[{}] Message (ID: {}) sent successfully to queue '{}' with routing key '{}'.", metadataId,
						messageId, RabbitMQConfig.SUMMARIZATION_QUEUE_NAME, RabbitMQConfig.SUMMARIZATION_ROUTING_KEY);

			} else {
				log.info(
						"[{}] Conditions not yet met for final summarization (Transcription: {}, PDF: {}, Audio-only: {}, Has PPTX: {}). Waiting for other process.",
						metadataId, transcriptionDone, pdfDone, isAudioOnly, hasPptx);
			}

		} catch (FirestoreInteractionException e) {
			log.error("[{}] Failed to re-fetch metadata or update status for summarization check. Error: {}",
					metadataId, e.getMessage(), e);
		} finally {
			if (lock != null) {
				lock.unlock();
				log.debug("[{}] Released lock for trigger summarization check", metadataId);
			}
		}
	}

	private void deferTranscription(String metadataId, @Nullable String fallbackUserId, DeferredProcessingException e) {
		AudioMetadata metadata = firebaseService.getAudioMetadataById(metadataId);
		String effectiveUserId = metadata != null && StringUtils.hasText(metadata.getUserId())
				? metadata.getUserId()
				: fallbackUserId;
		Map<String, Object> updates = new HashMap<>();
		updates.put("status", ProcessingStatus.PROCESSING_QUEUED.name());
		updates.put("processingStage", e.getProcessingStage());
		updates.put("failureReason", null);
		updates.put("lastUpdated", Timestamp.now());
		updates.put("quotaRetryAt",
				Timestamp.ofTimeSecondsAndNanos(e.getRetryAt().getEpochSecond(), e.getRetryAt().getNano()));
		firebaseService.updateDataWithMap(firebaseService.getAudioMetadataCollectionName(), metadataId, updates);

		AudioProcessingMessage retryMessage = new AudioProcessingMessage();
		retryMessage.setMetadataId(metadataId);
		retryMessage.setUserId(effectiveUserId);
		if (metadata != null) {
			retryMessage.setNhostFileId(metadata.getNhostFileId());
		}
		Duration delay = Duration.between(Instant.now(), e.getRetryAt());
		try {
			confirmedRabbitPublisher.publishToProcessingExchange(RabbitMQConfig.TRANSCRIPTION_RETRY_ROUTING_KEY,
					retryMessage, delay);
			invalidateCache(effectiveUserId);
		} catch (RabbitPublishTimeoutException timeout) {
			log.warn("[{}] Transcription retry publish confirm timed out: {}", metadataId, timeout.getMessage());
		} catch (RabbitPublishRejectedException rejected) {
			markTranscriptionFailedIfPresent(metadataId, effectiveUserId, rejected, null);
		}
	}

	private void updateMetadataStatusToFailed(String metadataId, @Nullable String userId, String reason) {
		updateMetadataStatus(metadataId, userId, ProcessingStatus.FAILED, reason);
		log.error("[{}] Processing failed. Reason: {}", metadataId, reason);
	}

	private void markTranscriptionFailedIfPresent(String metadataId, @Nullable String fallbackUserId, Throwable failure,
			@Nullable GeminiRateLimitException rateLimit) {
		AudioMetadata metadata;
		try {
			metadata = firebaseService.getAudioMetadataById(metadataId);
		} catch (Exception lookupFailure) {
			log.warn("[{}] Could not load metadata to mark transcription failure: {}", metadataId,
					lookupFailure.getMessage());
			return;
		}
		if (metadata == null) {
			log.warn("[{}] Metadata no longer exists; skipping transcription failure update.", metadataId);
			return;
		}

		String effectiveUserId = StringUtils.hasText(metadata.getUserId()) ? metadata.getUserId() : fallbackUserId;
		Map<String, Object> updates = new HashMap<>();
		updates.put("status", ProcessingStatus.FAILED.name());
		updates.put("processingStage", "TRANSCRIPTION_FAILED");
		updates.put("transcriptionComplete", false);
		updates.put("failureReason", transcriptionFailureReason(failure, rateLimit));
		updates.put("lastUpdated", Timestamp.now());
		if (rateLimit != null && rateLimit.getRetryAt() != null) {
			Instant retryAt = rateLimit.getRetryAt();
			updates.put("quotaRetryAt", Timestamp.ofTimeSecondsAndNanos(retryAt.getEpochSecond(), retryAt.getNano()));
		}

		try {
			firebaseService.updateDataWithMap(firebaseService.getAudioMetadataCollectionName(), metadataId, updates);
			if (validationEvents != null)
				validationEvents.emitAttemptTerminal(metadataId, ProcessingStatus.FAILED);
			invalidateCache(effectiveUserId);
			log.error("[{}] Transcription failed after retries. Reason: {}", metadataId, updates.get("failureReason"));
		} catch (FirestoreInteractionException updateFailure) {
			log.error("[{}] CRITICAL: Failed to mark transcription as FAILED. Error: {}", metadataId,
					updateFailure.getMessage(), updateFailure);
		}
	}

	private List<Map<String, Object>> deepgramSegments(String metadataId) {
		List<Map<String, Object>> words = new java.util.ArrayList<>();
		transcriptChunkRepository.findAll(metadataId).stream()
				.sorted(java.util.Comparator.comparingInt(edu.cit.audioscholar.model.TranscriptChunk::getIndex))
				.forEach(chunk -> words.addAll(chunk.getTimedWords()));
		List<Map<String, Object>> segments = new java.util.ArrayList<>();
		long previousEnd = -1;
		List<Map<String, Object>> passage = new java.util.ArrayList<>();
		for (Map<String, Object> word : words) {
			long start = ((Number) word.get("startMs")).longValue();
			long end = ((Number) word.get("endMs")).longValue();
			if (start < previousEnd)
				continue;
			passage.add(word);
			previousEnd = end;
			if (passage.size() == 12) {
				segments.add(timedSegment(passage));
				passage = new java.util.ArrayList<>();
			}
		}
		if (!passage.isEmpty())
			segments.add(timedSegment(passage));
		return segments;
	}

	private Map<String, Object> timedSegment(List<Map<String, Object>> words) {
		long start = ((Number) words.get(0).get("startMs")).longValue() / 1000;
		long end = ((Number) words.get(words.size() - 1).get("endMs")).longValue() / 1000;
		String text = words.stream().map(word -> (String) word.get("text"))
				.collect(java.util.stream.Collectors.joining(" "));
		edu.cit.audioscholar.model.TranscriptSegment segment = new edu.cit.audioscholar.model.TranscriptSegment();
		segment.setStartTime(String.format("%02d:%02d", start / 60, start % 60));
		segment.setEndTime(String.format("%02d:%02d", end / 60, end % 60));
		segment.setText(text);
		segment.setTimingBasis("DEEPGRAM_WORDS");
		return segment.toMap();
	}

	private String transcriptionFailureReason(Throwable failure, @Nullable GeminiRateLimitException rateLimit) {
		if (rateLimit != null) {
			return rateLimit.getMessage();
		}
		Throwable root = failure;
		while (root.getCause() != null) {
			root = root.getCause();
		}
		return root.getMessage() != null ? root.getMessage() : failure.getMessage();
	}

	private <T extends Throwable> T findCause(Throwable failure, Class<T> type) {
		Throwable current = failure;
		while (current != null) {
			if (type.isInstance(current)) {
				return type.cast(current);
			}
			current = current.getCause();
		}
		return null;
	}

	private boolean updateMetadataStatus(String metadataId, @Nullable String userId, ProcessingStatus status,
			@Nullable String reason) {
		try {
			Map<String, Object> updates = new HashMap<>();
			updates.put("status", status.name());
			updates.put("lastUpdated", Timestamp.now());
			if (reason != null) {
				updates.put("failureReason", reason);
			}

			firebaseService.updateDataWithMap(firebaseService.getAudioMetadataCollectionName(), metadataId, updates);
			log.info("[{}] Metadata status updated to {}.", metadataId, status);
			if (status == ProcessingStatus.FAILED || status == ProcessingStatus.TRANSCRIPTION_COMPLETE
					|| status == ProcessingStatus.SUMMARIZATION_QUEUED) {
				invalidateCache(userId);
			}
			return true;
		} catch (FirestoreInteractionException e) {
			log.error("[{}] CRITICAL: Failed to update metadata status to {}. Error: {}", metadataId, status,
					e.getMessage(), e);
			return false;
		}
	}

	private String extractNhostIdFromUrl(String url) {
		if (url == null)
			return null;
		try {
			String[] parts = url.split("/");
			for (int i = 0; i < parts.length - 1; i++) {
				if ("files".equals(parts[i]) && i + 1 < parts.length) {
					try {
						UUID.fromString(parts[i + 1]);
						return parts[i + 1];
					} catch (IllegalArgumentException e) {
						log.warn("Extracted part '{}' is not a valid UUID from URL: {}", parts[i + 1], url);
						return null;
					}
				}
			}
			log.warn("Could not find '/files/' segment followed by an ID in URL: {}", url);
		} catch (Exception e) {
			log.error("Error parsing Nhost URL '{}': {}", url, e.getMessage());
		}
		return null;
	}

	private void invalidateCache(@Nullable String userId) {
		if (userId != null) {
			Cache cache = cacheManager.getCache(CACHE_METADATA_BY_USER);
			if (cache != null) {
				cache.evict(userId);
				log.debug("Invalidated cache '{}' for userId: {}", CACHE_METADATA_BY_USER, userId);
			} else {
				log.warn("Cache '{}' not found. Could not invalidate for userId: {}", CACHE_METADATA_BY_USER, userId);
			}
		} else {
			log.warn("Cannot invalidate cache because userId is null.");
		}
	}

	private void deleteDirectoryQuietly(Path directory, String metadataId) {
		if (directory == null || !Files.exists(directory)) {
			return;
		}
		try (var paths = Files.walk(directory)) {
			paths.sorted(Comparator.reverseOrder()).forEach(path -> {
				try {
					Files.deleteIfExists(path);
				} catch (IOException e) {
					log.warn("[{}] Failed to delete transcription temp path {}: {}", metadataId, path, e.getMessage());
				}
			});
		} catch (IOException e) {
			log.warn("[{}] Failed to clean transcription chunk directory {}: {}", metadataId, directory,
					e.getMessage());
		}
	}
}
