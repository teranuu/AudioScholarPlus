package edu.cit.audioscholar.service;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;

import edu.cit.audioscholar.exception.GeminiBudgetExceededException;

@Service
public class GeminiSmartRotationService {

	private static final Logger logger = LoggerFactory.getLogger(GeminiSmartRotationService.class);

	private final List<String> modelHierarchy;
	private final long baseBackoff;
	private final long maxBackoff;
	private final double backoffMultiplier;

	public GeminiSmartRotationService(@Value("${gemini.model-hierarchy}") String hierarchyStr,
			@Value("${gemini.rotation.base-backoff-ms:2000}") long baseBackoff,
			@Value("${gemini.rotation.max-backoff-ms:60000}") long maxBackoff,
			@Value("${gemini.rotation.backoff-multiplier:2.0}") double backoffMultiplier) {
		// Parse the comma-separated string into a List
		this.modelHierarchy = Arrays.stream(hierarchyStr.split(",")).map(String::trim).filter(model -> !model.isEmpty())
				.toList();
		this.baseBackoff = baseBackoff;
		this.maxBackoff = maxBackoff;
		this.backoffMultiplier = backoffMultiplier;
	}

	/**
	 * Executes the Gemini API call with Infinite Smart Rotation.
	 *
	 * @param apiCallFunction
	 *            A function that takes the MODEL_NAME as input and returns the
	 *            result (T).
	 * @return The result of type T.
	 */
	public <T> T executeWithInfiniteRotation(Function<String, T> apiCallFunction) {
		long currentBackoff = baseBackoff;
		int hierarchyIndex = 0;
		int cycleCount = 0;

		// INFINITE LOOP: Will only exit on success or non-retriable error
		while (true) {
			String currentModel = modelHierarchy.get(hierarchyIndex);

			try {
				// Try the current model
				// logger.debug("Attempting operation using model: {}", currentModel); //
				// Optional: reduce noise
				return apiCallFunction.apply(currentModel);

			} catch (HttpClientErrorException.TooManyRequests | HttpServerErrorException.ServiceUnavailable e) {
				// 429 or 503 -> Rate Limit or Overloaded.
				// DO NOT SLEEP YET. IMMEDIATE ROTATION.
				logger.warn("Model {} is rate limited/overloaded ({}). Switching to next...", currentModel,
						e.getStatusCode());

			} catch (HttpClientErrorException e) {
				if (isModelUnavailable(e)) {
					logger.warn("Model {} is unavailable ({}). Switching to next configured model...", currentModel,
							e.getStatusCode());
				} else {
					logger.error("Non-retriable Gemini client error on model {}. Stopping rotation.", currentModel, e);
					throw e;
				}

			} catch (Exception e) {
				// Check for wrapped 429/503 in unexpected wrapper exceptions if necessary
				// For now, assume standard Spring RestTemplate exceptions or those thrown by
				// apiCallFunction

				// If it's a critical error (400, 401, etc.), rethrow
				logger.error("Non-retriable error on model {}. Stopping rotation.", currentModel, e);
				throw e;
			}

			// --- Rotation Logic ---
			hierarchyIndex++;

			// Did we exhaust the whole list?
			if (hierarchyIndex >= modelHierarchy.size()) {
				cycleCount++;

				// Calculate Backoff
				logger.info("Cycle {} complete. All models exhausted. Backing off...", cycleCount);

				try {
					logger.info("Sleeping for {} ms before restarting hierarchy...", currentBackoff);
					Thread.sleep(currentBackoff);
				} catch (InterruptedException ie) {
					Thread.currentThread().interrupt();
					throw new RuntimeException("Rotation interrupted", ie);
				}

				// Update backoff for next time (Exponential, capped at 60s)
				currentBackoff = (long) Math.min(currentBackoff * backoffMultiplier, maxBackoff);

				// Reset to top of hierarchy
				hierarchyIndex = 0;
				logger.info("Restarting hierarchy at index 0 ({})", modelHierarchy.get(0));
			}
		}
	}

	/**
	 * Tries each configured model for a bounded number of cycles. This is used by
	 * queue workers so a permanently failing request cannot occupy a consumer
	 * forever.
	 */
	public <T> T executeWithRotation(Function<String, T> apiCallFunction, int maxCycles) {
		if (maxCycles < 1) {
			throw new IllegalArgumentException("maxCycles must be at least 1");
		}

		RuntimeException lastFailure = null;
		GeminiBudgetExceededException earliestQuotaReset = null;
		for (int cycle = 1; cycle <= maxCycles; cycle++) {
			for (String model : modelHierarchy) {
				try {
					return apiCallFunction.apply(model);
				} catch (GeminiBudgetExceededException e) {
					if (earliestQuotaReset == null || e.getRetryAt() != null && (earliestQuotaReset.getRetryAt() == null
							|| e.getRetryAt().isBefore(earliestQuotaReset.getRetryAt())))
						earliestQuotaReset = e;
					logger.warn("Model {} is locally blocked until {}. Switching to next configured model.", model,
							e.getRetryAt());
				} catch (HttpClientErrorException.TooManyRequests | HttpServerErrorException.ServiceUnavailable e) {
					lastFailure = e;
					logger.warn("Model {} is rate limited/overloaded ({}). Switching to next...", model,
							e.getStatusCode());
				} catch (HttpClientErrorException e) {
					if (isModelUnavailable(e)) {
						lastFailure = e;
						logger.warn("Model {} is unavailable ({}). Switching to next configured model...", model,
								e.getStatusCode());
					} else {
						throw e;
					}
				} catch (InvalidModelOutputException
						| edu.cit.audioscholar.exception.GeminiStageRequestLimitException e) {
					lastFailure = e;
					logger.warn("Model {} could not complete this stage: {}", model, e.getMessage());
				} catch (RuntimeException e) {
					throw e;
				}
			}
		}

		if (earliestQuotaReset != null)
			throw earliestQuotaReset;
		if (lastFailure != null)
			throw lastFailure;
		throw new IllegalStateException("No Gemini models are configured");
	}

	private boolean isModelUnavailable(HttpClientErrorException e) {
		if (e.getStatusCode() != HttpStatus.NOT_FOUND) {
			return false;
		}
		String response = e.getResponseBodyAsString();
		if (response == null) {
			return false;
		}
		String normalized = response.toLowerCase(Locale.ROOT);
		return normalized.contains("model") && (normalized.contains("not available") || normalized.contains("not found")
				|| normalized.contains("no longer available"));
	}
}
