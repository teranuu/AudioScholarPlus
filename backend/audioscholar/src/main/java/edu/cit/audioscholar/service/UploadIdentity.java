package edu.cit.audioscholar.service;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

public final class UploadIdentity {
	private UploadIdentity() {
	}

	public static String id(String kind, String userId, String key) {
		if (!"single-source".equals(kind) && !"multi-source".equals(kind))
			throw new IllegalArgumentException("Invalid upload kind.");
		if (key == null || key.isBlank() || key.length() > 128)
			throw new IllegalArgumentException("Upload key must contain 1–128 characters.");
		return UUID.nameUUIDFromBytes((kind + ":" + userId + ":" + key).getBytes(StandardCharsets.UTF_8)).toString();
	}
}
