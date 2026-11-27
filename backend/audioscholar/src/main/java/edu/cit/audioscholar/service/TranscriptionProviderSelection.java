package edu.cit.audioscholar.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class TranscriptionProviderSelection {
	private final String selected;

	public TranscriptionProviderSelection(@Value("${audio.transcription.provider:gemini}") String selected,
			@Value("${deepgram.api-key:}") String deepgramKey) {
		this.selected = selected.trim().toUpperCase();
		if (!this.selected.equals("GEMINI") && !this.selected.equals("DEEPGRAM")) {
			throw new IllegalArgumentException("AUDIO_TRANSCRIPTION_PROVIDER must be gemini or deepgram");
		}
		if (this.selected.equals("DEEPGRAM") && deepgramKey.isBlank()) {
			throw new IllegalArgumentException("DEEPGRAM_API_KEY is required for Deepgram transcription");
		}
	}

	public String selected() {
		return selected;
	}

	public static String stored(String value) {
		return "DEEPGRAM".equalsIgnoreCase(value) ? "DEEPGRAM" : "GEMINI";
	}
}
