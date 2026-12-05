package edu.cit.audioscholar.controller;

import java.util.Map;

import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import edu.cit.audioscholar.service.ProcessingCancellationService;

@RestController
@RequestMapping("/api/audio")
public class ProcessingCancellationController {
	private final ProcessingCancellationService cancellation;

	public ProcessingCancellationController(ProcessingCancellationService cancellation) {
		this.cancellation = cancellation;
	}

	@DeleteMapping("/uploads/{kind}/{key}")
	@PreAuthorize("isAuthenticated()")
	public ResponseEntity<?> cancelUpload(@PathVariable String kind, @PathVariable String key, Authentication auth) {
		return cancel(() -> cancellation.cancelUpload(kind, key, auth.getName()));
	}

	@DeleteMapping("/processes/{kind}/{id}")
	@PreAuthorize("isAuthenticated()")
	public ResponseEntity<?> cancelProcess(@PathVariable String kind, @PathVariable String id, Authentication auth) {
		return cancel(() -> {
			cancellation.cancel(kind, id, auth.getName(), false);
			return id;
		});
	}

	private ResponseEntity<?> cancel(java.util.function.Supplier<String> operation) {
		try {
			return ResponseEntity.ok(Map.of("id", operation.get()));
		} catch (SecurityException e) {
			return ResponseEntity.status(403).body(Map.of("message", e.getMessage()));
		} catch (IllegalArgumentException e) {
			return ResponseEntity.badRequest().body(Map.of("message", e.getMessage()));
		} catch (IllegalStateException e) {
			return ResponseEntity.status(409).body(Map.of("message", e.getMessage()));
		}
	}
}
