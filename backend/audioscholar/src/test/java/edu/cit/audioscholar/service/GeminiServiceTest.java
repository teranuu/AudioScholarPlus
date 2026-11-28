package edu.cit.audioscholar.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestTemplate;

import com.fasterxml.jackson.databind.ObjectMapper;

import edu.cit.audioscholar.exception.GeminiRateLimitException;
import edu.cit.audioscholar.exception.GeminiStageRequestLimitException;
import edu.cit.audioscholar.model.KeyProvider;

@ExtendWith(MockitoExtension.class)
class GeminiServiceTest {

	@Mock
	private RestTemplate restTemplate;

	@Mock
	private KeyRotationManager keyRotationManager;

	@Mock
	private GeminiSmartRotationService rotationService;

	@Mock
	private GeminiRequestGovernor requestGovernor;

	@Mock
	private AudioProcessingGuardrailService guardrailService;

	@InjectMocks
	private GeminiService geminiService;

	private static final String API_KEY = "test-api-key";
	private static final String PROMPT_TEXT = "Test prompt";
	private static final String TRANSCRIPT_TEXT = "Test transcript text";

	@BeforeEach
	void setUp() throws IOException {
		// Set configuration values that are still present in GeminiService for legacy
		// methods.
		ReflectionTestUtils.setField(geminiService, "transcriptionModelName", "gemini-2.5-flash");
		ReflectionTestUtils.setField(geminiService, "summarizationModelName", "gemini-2.5-flash");
		ReflectionTestUtils.setField(geminiService, "transcriptionModels", "gemini-2.5-flash");
		ReflectionTestUtils.setField(geminiService, "filePollIntervalMs", 1L);
		ReflectionTestUtils.setField(geminiService, "fileReadyTimeoutMs", 1000L);
		ReflectionTestUtils.setField(geminiService, "rotationMaxCycles", 2);
		lenient().when(guardrailService.validateSummaryInput(anyString(), anyLong())).thenReturn(100L);
		lenient().when(guardrailService.validateAudioFile(any(Path.class), anyString()))
				.thenReturn(new AudioProcessingGuardrailService.GuardrailResult(60, 1_920, "fingerprint", "audio"));
	}

	// ==================== SUCCESS SCENARIOS (New Fallback Logic)
	// ====================

	@Test
	void standaloneTextUsesAllConfiguredModelsBeforeLastFallbackSucceeds() throws Exception {
		var properties = new java.util.Properties();
		try (var input = Files.newInputStream(Path.of("src/main/resources/application.properties"))) {
			properties.load(input);
		}
		String configured = properties.getProperty("gemini.model-hierarchy");
		String hierarchy = configured.substring(configured.indexOf(':') + 1, configured.length() - 1);
		List<String> models = List.of("gemini-3.1-flash-lite", "gemini-3.5-flash-lite", "gemini-4-hydrogen",
				"gemini-3.8-flash", "gemini-3.6-flash", "gemini-3-flash-preview", "gemini-2.5-flash",
				"gemini-2.5-flash-lite");
		assertEquals(models, List.of(hierarchy.split(",")));
		ReflectionTestUtils.setField(geminiService, "rotationService",
				new GeminiSmartRotationService(hierarchy, 0, 0, 1));
		when(keyRotationManager.getKey(KeyProvider.GEMINI)).thenReturn(API_KEY);
		var attempted = new java.util.ArrayList<String>();
		String response = new ObjectMapper().writeValueAsString(Map.of("candidates",
				List.of(Map.of("finishReason", "STOP", "content", Map.of("parts", List.of(Map.of("text", "OK")))))));
		when(restTemplate.exchange(anyString(), eq(HttpMethod.POST), any(HttpEntity.class), eq(String.class)))
				.thenAnswer(invocation -> {
					String url = invocation.getArgument(0);
					String model = url.substring(url.indexOf("/models/") + 8, url.indexOf(":generateContent"));
					attempted.add(model);
					if (model.equals(models.get(0)))
						return ResponseEntity.ok(
								"{\"candidates\":[{\"finishReason\":\"MAX_TOKENS\",\"content\":{\"parts\":[{\"text\":\"partial\"}]}}]}");
					if (!model.equals(models.get(7)))
						throw HttpServerErrorException.create(HttpStatus.SERVICE_UNAVAILABLE, "Unavailable",
								HttpHeaders.EMPTY, new byte[0], StandardCharsets.UTF_8);
					return ResponseEntity.ok(response);
				});
		assertEquals("OK", geminiService.callSimpleTextAPI("Reply OK"));
		assertEquals(models, attempted);
		for (String model : models)
			verify(requestGovernor).acquire("simple-text.generateContent", 100L, null, model);
	}

	@Test
	void callSimpleTextApiAcceptsFencedMultiSourceJsonAndRequestsJsonOutput() throws Exception {
		doAnswer(invocation -> invocation.<Function<String, String>>getArgument(0).apply("gemini-2.5-flash"))
				.when(rotationService).executeWithRotation(any(), anyInt());
		when(keyRotationManager.getKey(KeyProvider.GEMINI)).thenReturn(API_KEY);
		String candidateText = "```json\n{\"sources\":[{\"sourceFileId\":\"a\",\"keyPoints\":[\"point\"]}]}\n```";
		String providerResponse = new ObjectMapper().writeValueAsString(Map.of("candidates", List.of(
				Map.of("finishReason", "STOP", "content", Map.of("parts", List.of(Map.of("text", candidateText)))))));
		ArgumentCaptor<HttpEntity> entityCaptor = ArgumentCaptor.forClass(HttpEntity.class);
		when(restTemplate.exchange(contains(":generateContent"), eq(HttpMethod.POST), entityCaptor.capture(),
				eq(String.class))).thenReturn(new ResponseEntity<>(providerResponse, HttpStatus.OK));

		String result = geminiService.callSimpleTextAPI("extract key points", "job-1",
				"multi-source.key-point-batch.generateContent");

		assertEquals(candidateText, result);
		@SuppressWarnings("unchecked")
		Map<String, Object> body = (Map<String, Object>) entityCaptor.getValue().getBody();
		@SuppressWarnings("unchecked")
		Map<String, Object> config = (Map<String, Object>) body.get("generationConfig");
		assertEquals("application/json", config.get("responseMimeType"));
		assertEquals(0.2, config.get("temperature"));
		verify(requestGovernor).acquire("multi-source.key-point-batch.generateContent", 100L, "job-1",
				"gemini-2.5-flash");
	}

	@Test
	void callSimpleTextApiPropagatesStageLimitWithoutTurningItIntoProviderJson() {
		doAnswer(invocation -> invocation.<Function<String, String>>getArgument(0).apply("gemini-2.5-flash"))
				.when(rotationService).executeWithRotation(any(), anyInt());
		when(keyRotationManager.getKey(KeyProvider.GEMINI)).thenReturn(API_KEY);
		doThrow(new GeminiStageRequestLimitException("multi-source.key-point-batch.generateContent", 2))
				.when(requestGovernor)
				.acquire("multi-source.key-point-batch.generateContent", 100L, "job-1", "gemini-2.5-flash");

		assertThrows(GeminiStageRequestLimitException.class, () -> geminiService.callSimpleTextAPI("extract key points",
				"job-1", "multi-source.key-point-batch.generateContent"));
		verifyNoInteractions(restTemplate);
	}

	@Test
	void testCallGeminiTranscriptionAPIWithFallback_VerifyPrompt() throws Exception {
		// Given
		Path tempFile = Files.createTempFile("test-audio", ".mp3");
		Files.writeString(tempFile, "dummy content");
		try {
			when(keyRotationManager.getKey(any(KeyProvider.class))).thenReturn(API_KEY);

			// Mock Upload - Initiate
			HttpHeaders initiateHeaders = new HttpHeaders();
			initiateHeaders.add("X-Goog-Upload-Url", "http://upload-url");
			ResponseEntity<String> initiateResponse = new ResponseEntity<>(null, initiateHeaders, HttpStatus.OK);
			when(restTemplate.exchange(contains("/upload/v1beta/files"), eq(HttpMethod.POST), any(), eq(String.class)))
					.thenReturn(initiateResponse);

			// Mock Upload - Content
			String uploadResponseBody = "{\"file\": {\"uri\": \"http://file-uri\"}}";
			ResponseEntity<String> uploadResponse = new ResponseEntity<>(uploadResponseBody, HttpStatus.OK);
			when(restTemplate.exchange(eq("http://upload-url"), eq(HttpMethod.POST), any(), eq(String.class)))
					.thenReturn(uploadResponse);
			mockGeminiFileReady("http://file-uri");

			// Mock Transcription Call
			String transcriptionResponse = "{\"candidates\": [{\"content\": {\"parts\": [{\"text\": \"{\\\"transcript\\\": \\\"Hello world\\\"}\"}]}}]}";
			ResponseEntity<String> transResponse = new ResponseEntity<>(transcriptionResponse, HttpStatus.OK);

			// We need to capture the argument to verify the prompt
			ArgumentCaptor<HttpEntity> entityCaptor = ArgumentCaptor.forClass(HttpEntity.class);
			when(restTemplate.exchange(contains(":generateContent"), eq(HttpMethod.POST), entityCaptor.capture(),
					eq(String.class))).thenReturn(transResponse);

			// When
			geminiService.callGeminiTranscriptionAPIWithFallback(tempFile, "test-audio.mp3");

			// Then
			HttpEntity capturedEntity = entityCaptor.getValue();
			// The body is actually a HashMap because that's what the service sends.
			// Casting to String in the captor causes a ClassCastException.
			Object body = capturedEntity.getBody();
			String bodyString = body.toString();

			String expectedPrompt = "Transcribe the following audio content accurately. If the audio contains no speech or only silence, output the exact text '[NO SPEECH DETECTED]' in the transcript field. Otherwise, output only the spoken text. Maintain original punctuation, capitalization, and paragraph breaks as best as possible. For numbers, spell them as digits if they represent quantities or measurements, and as words if they are part of natural speech. Include any hesitations, repetitions, or fillers that are meaningful to the content.";

			assertTrue(bodyString.contains(expectedPrompt),
					"The prompt sent to Gemini API does not match the expected new prompt.");

		} finally {
			Files.deleteIfExists(tempFile);
		}
	}

	@Test
	void testCallGeminiSummarizationAPIWithFallback_SuccessFirstAttempt() {
		// Given
		when(keyRotationManager.getKey(any(KeyProvider.class))).thenReturn(API_KEY);
		String expectedExtractedText = "{\"summaryText\": \"Test summary\", \"keyPoints\": [\"Point 1\", \"Point 2\"], \"topics\": [\"Topic 1\"], \"glossary\": []}";
		ResponseEntity<String> successResponse = new ResponseEntity<>(createFullApiResponse(), HttpStatus.OK);

		// Mock the rotation service to execute the lambda immediately
		when(rotationService.executeWithRotation(any(), anyInt())).thenAnswer(invocation -> {
			Function<String, String> apiCallFunction = invocation.getArgument(0);
			// The lambda will be called with a test model name
			return apiCallFunction.apply("gemini-pro");
		});

		// Mock success on the RestTemplate call inside the lambda
		when(restTemplate.exchange(contains("gemini-pro"), eq(HttpMethod.POST), any(), eq(String.class)))
				.thenReturn(successResponse);

		// When
		String result = geminiService.callGeminiSummarizationAPIWithFallback(PROMPT_TEXT, TRANSCRIPT_TEXT);

		// Then
		assertEquals(expectedExtractedText, result);
		verify(rotationService, times(1)).executeWithRotation(any(), eq(2));
		verify(restTemplate, times(1)).exchange(anyString(), eq(HttpMethod.POST), any(), eq(String.class));
		verify(keyRotationManager, times(1)).reportSuccess(KeyProvider.GEMINI, API_KEY);
	}

	// ==================== FAILURE SCENARIOS (New Fallback Logic)
	// ====================

	@Test
	void testCallGeminiSummarizationAPIWithFallback_RotationServiceThrowsException() {
		// Given
		// Mock the rotation service to throw an exception after its internal retries
		when(rotationService.executeWithRotation(any(), anyInt())).thenThrow(new RuntimeException("All models failed"));

		// When
		String result = geminiService.callGeminiSummarizationAPIWithFallback(PROMPT_TEXT, TRANSCRIPT_TEXT);

		// Then
		assertTrue(result.contains("\"error\":\"Unexpected Error\""));
		assertTrue(result.contains("\"details\":\"All models failed\""));
	}

	@Test
	void testCallGeminiSummarizationAPIWithFallback_LambdaThrowsRateLimitException() {
		// Given
		when(keyRotationManager.getKey(any(KeyProvider.class))).thenReturn(API_KEY);
		when(rotationService.executeWithRotation(any(), anyInt())).thenAnswer(invocation -> {
			Function<String, String> apiCallFunction = invocation.getArgument(0);
			// This will throw the HttpClientErrorException which is caught by the outer
			// try-catch in the service
			try {
				return apiCallFunction.apply("gemini-pro");
			} catch (Exception e) {
				throw new RuntimeException(e);
			}
		});

		when(restTemplate.exchange(anyString(), eq(HttpMethod.POST), any(), eq(String.class)))
				.thenThrow(new HttpClientErrorException(HttpStatus.TOO_MANY_REQUESTS));

		// When
		String result = geminiService.callGeminiSummarizationAPIWithFallback(PROMPT_TEXT, TRANSCRIPT_TEXT);

		// Then
		// The service method catches the exception and returns a JSON error response.
		assertTrue(result.contains("\"error\":\"Unexpected Error\""));
		assertTrue(result.contains("429 TOO_MANY_REQUESTS"));

		// Verify that no success is reported
		verify(keyRotationManager, never()).reportSuccess(any(), any());
	}

	@Test
	void testCallGeminiTranscriptionAPIWithFallback_ServiceUnavailableThrowsRetryableException() throws Exception {
		Path tempFile = Files.createTempFile("test-audio", ".mp3");
		Files.writeString(tempFile, "dummy content");
		try {
			ReflectionTestUtils.setField(geminiService, "transcriptionModels", "gemini-2.5-flash");
			when(keyRotationManager.getKey(any(KeyProvider.class))).thenReturn(API_KEY);
			mockGeminiFileUpload("http://file-uri");
			when(restTemplate.exchange(contains(":generateContent"), eq(HttpMethod.POST), any(), eq(String.class)))
					.thenThrow(serviceUnavailable());

			GeminiRateLimitException exception = assertThrows(GeminiRateLimitException.class,
					() -> geminiService.callGeminiTranscriptionAPIWithFallback(tempFile, "test-audio.mp3"));

			assertTrue(exception.getMessage().contains("temporarily unavailable"));
			verify(keyRotationManager, never()).reportSuccess(any(), any());
		} finally {
			Files.deleteIfExists(tempFile);
		}
	}

	@Test
	void testCallGeminiTranscriptionAPIWithFallback_FallsBackAfterServiceUnavailable() throws Exception {
		Path tempFile = Files.createTempFile("test-audio", ".mp3");
		Files.writeString(tempFile, "dummy content");
		try {
			ReflectionTestUtils.setField(geminiService, "transcriptionModels", "overloaded,gemini-2.5-flash");
			when(keyRotationManager.getKey(any(KeyProvider.class))).thenReturn(API_KEY);
			mockGeminiFileUpload("http://file-uri");
			String transcriptionResponse = "{\"candidates\": [{\"content\": {\"parts\": [{\"text\": \"{\\\"transcript\\\": \\\"Fallback transcript\\\"}\"}]}}]}";
			ResponseEntity<String> transResponse = new ResponseEntity<>(transcriptionResponse, HttpStatus.OK);
			when(restTemplate.exchange(contains(":generateContent"), eq(HttpMethod.POST), any(), eq(String.class)))
					.thenThrow(serviceUnavailable()).thenReturn(transResponse);

			String result = geminiService.callGeminiTranscriptionAPIWithFallback(tempFile, "test-audio.mp3");

			assertEquals("Fallback transcript", result);
			verify(keyRotationManager).reportSuccess(KeyProvider.GEMINI, API_KEY);
		} finally {
			Files.deleteIfExists(tempFile);
		}
	}

	@Test
	void testGenerateTranscriptOnlySummary_Success() {
		// Given
		String metadataId = "test-metadata-id";
		when(keyRotationManager.getKey(any(KeyProvider.class))).thenReturn(API_KEY);
		String expectedExtractedText = "{\"summaryText\": \"Audio only summary\", \"keyPoints\": [], \"topics\": [], \"glossary\": []}";
		ResponseEntity<String> successResponse = new ResponseEntity<>(
				"{\"candidates\": [{\"content\": {\"parts\": [{\"text\": "
						+ "\"{\\\"summaryText\\\": \\\"Audio only summary\\\", \\\"keyPoints\\\": [], \\\"topics\\\": [], \\\"glossary\\\": []}\"}]}}]}",
				HttpStatus.OK);

		// Mock the rotation service to execute the lambda immediately
		when(rotationService.executeWithRotation(any(), anyInt())).thenAnswer(invocation -> {
			Function<String, String> apiCallFunction = invocation.getArgument(0);
			return apiCallFunction.apply("gemini-2.5-flash");
		});

		// Mock success on the RestTemplate call inside the lambda
		when(restTemplate.exchange(contains("gemini-2.5-flash"), eq(HttpMethod.POST), any(), eq(String.class)))
				.thenReturn(successResponse);

		// When
		String result = geminiService.generateTranscriptOnlySummary(TRANSCRIPT_TEXT, metadataId);

		// Then
		assertEquals(expectedExtractedText, result);
		verify(rotationService, times(1)).executeWithRotation(any(), eq(2));
		verify(restTemplate, times(1)).exchange(anyString(), eq(HttpMethod.POST), any(), eq(String.class));
		verify(keyRotationManager, times(1)).reportSuccess(KeyProvider.GEMINI, API_KEY);
	}

	// ==================== LEGACY METHOD TESTS ====================

	// All legacy tests are removed as the retry logic is now handled by
	// GeminiSmartRotationService and tested implicitly in the new fallback tests.

	// ==================== HELPER METHODS ====================

	private String createFullApiResponse() {
		return "{" + "    \"candidates\": [" + "        {" + "            \"content\": {"
				+ "                \"parts\": [" + "                    {"
				+ "                        \"text\": \"{\\\"summaryText\\\": \\\"Test summary\\\", \\\"keyPoints\\\": [\\\"Point 1\\\", \\\"Point 2\\\"], \\\"topics\\\": [\\\"Topic 1\\\"], \\\"glossary\\\": []}\""
				+ "                    }" + "                ]" + "            }" + "        }" + "    ]" + "}";
	}

	private void mockGeminiFileUpload(String fileUri) {
		HttpHeaders initiateHeaders = new HttpHeaders();
		initiateHeaders.add("X-Goog-Upload-Url", "http://upload-url");
		ResponseEntity<String> initiateResponse = new ResponseEntity<>(null, initiateHeaders, HttpStatus.OK);
		when(restTemplate.exchange(contains("/upload/v1beta/files"), eq(HttpMethod.POST), any(), eq(String.class)))
				.thenReturn(initiateResponse);

		String uploadResponseBody = "{\"file\": {\"uri\": \"" + fileUri + "\"}}";
		ResponseEntity<String> uploadResponse = new ResponseEntity<>(uploadResponseBody, HttpStatus.OK);
		when(restTemplate.exchange(eq("http://upload-url"), eq(HttpMethod.POST), any(), eq(String.class)))
				.thenReturn(uploadResponse);
		mockGeminiFileReady(fileUri);
	}

	private void mockGeminiFileReady(String fileUri) {
		when(restTemplate.exchange(eq(fileUri + "?key=" + API_KEY), eq(HttpMethod.GET), eq(HttpEntity.EMPTY),
				eq(String.class))).thenReturn(new ResponseEntity<>("{\"state\":\"ACTIVE\"}", HttpStatus.OK));
	}

	private HttpServerErrorException serviceUnavailable() {
		String body = """
				{
				  "error": {
				    "code": 503,
				    "message": "This model is currently experiencing high demand.",
				    "status": "UNAVAILABLE"
				  }
				}
				""";
		return HttpServerErrorException.create(HttpStatus.SERVICE_UNAVAILABLE, "Service Unavailable", HttpHeaders.EMPTY,
				body.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
	}
}
