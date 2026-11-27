package edu.cit.audioscholar.service;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Semaphore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import edu.cit.audioscholar.model.AudioChunk;

@Service
public class DeepgramTranscriptionProvider implements TranscriptionProvider {
	private static final Logger log = LoggerFactory.getLogger(DeepgramTranscriptionProvider.class);
	private static final URI ENDPOINT = URI
			.create("https://api.deepgram.com/v1/listen?model=nova-3&language=en&smart_format=true");
	private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build();
	private final ObjectMapper mapper = new ObjectMapper();
	private final Semaphore permits = new Semaphore(2, true);
	private final String apiKey;

	public DeepgramTranscriptionProvider(@Value("${deepgram.api-key:}") String apiKey) {
		this.apiKey = apiKey;
	}

	@Override
	public String name() {
		return "DEEPGRAM";
	}

	@Override
	public String transcribe(AudioChunk chunk, String metadataId) throws IOException {
		return transcribeFile(chunk.path());
	}

	public String transcribeFile(Path file) throws IOException {
		return transcribeDetailed(file).text();
	}

	public record Result(String text, List<TimedWord> words) {
	}

	public Result transcribeDetailed(Path file) throws IOException {
		if (apiKey.isBlank()) {
			throw new IOException("Deepgram API key is missing");
		}
		long waitingSince = System.nanoTime();
		try {
			permits.acquire();
			try {
				long waitMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - waitingSince);
				return request(file, waitMs);
			} finally {
				permits.release();
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IOException("Deepgram transcription interrupted", e);
		}
	}

	private Result request(Path file, long waitMs) throws IOException {
		IOException lastFailure = null;
		for (int attempt = 1; attempt <= 3; attempt++) {
			try {
				HttpRequest request = HttpRequest.newBuilder(ENDPOINT).timeout(Duration.ofMinutes(12))
						.header("Authorization", "Token " + apiKey).header("Content-Type", "audio/flac")
						.POST(HttpRequest.BodyPublishers.ofFile(file)).build();
				HttpResponse<InputStream> response;
				try {
					response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
				} catch (IOException e) {
					lastFailure = new IOException("Deepgram network request failed", e);
					if (attempt < 3)
						Thread.sleep(2000L * attempt);
					continue;
				}
				try (InputStream body = response.body()) {
					int status = response.statusCode();
					if (status == 200) {
						JsonNode responseJson = mapper.readTree(body);
						Result result = parseResult(responseJson);
						log.info("Deepgram transcription complete durationSeconds={} words={} attempts={} waitMs={}",
								responseJson.path("metadata").path("duration").asDouble(), result.words().size(),
								attempt, waitMs);
						return result;
					}
					if (status != 429 && status < 500) {
						throw new IOException("Deepgram rejected transcription with HTTP " + status);
					}
					lastFailure = new IOException("Deepgram temporarily unavailable, HTTP " + status);
					long retrySeconds = response.headers().firstValue("Retry-After").map(value -> {
						try {
							return Long.parseLong(value);
						} catch (NumberFormatException ignored) {
							return 2L;
						}
					}).orElse(2L);
					if (attempt < 3)
						Thread.sleep(Math.min(30, Math.max(1, retrySeconds)) * 1000);
				}
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new IOException("Deepgram transcription interrupted", e);
			}
		}
		throw lastFailure;
	}

	static Result parseResult(JsonNode root) throws IOException {
		String transcript = root.path("results").path("channels").path(0).path("alternatives").path(0)
				.path("transcript").asText("").trim();
		if (transcript.isBlank()) {
			throw new IOException("Deepgram returned an empty transcript");
		}
		List<TimedWord> words = new ArrayList<>();
		for (JsonNode word : root.path("results").path("channels").path(0).path("alternatives").path(0).path("words")) {
			words.add(new TimedWord(word.path("punctuated_word").asText(word.path("word").asText()),
					Math.round(word.path("start").asDouble() * 1000), Math.round(word.path("end").asDouble() * 1000)));
		}
		if (words.isEmpty()) {
			throw new IOException("Deepgram returned no word timing for a nonempty transcript");
		}
		return new Result(transcript, words);
	}
}
