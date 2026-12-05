package edu.cit.audioscholar.service;

import java.io.IOException;
import java.nio.file.Path;

import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Service;

import edu.cit.audioscholar.model.AudioChunk;
import edu.cit.audioscholar.model.AudioMetadata;

@Primary
@Service
public class SelectedTranscriptionProvider implements TranscriptionProvider {
	private final GeminiTranscriptionProvider gemini;
	private final DeepgramTranscriptionProvider deepgram;
	private final FirebaseService firebase;

	public SelectedTranscriptionProvider(GeminiTranscriptionProvider gemini, DeepgramTranscriptionProvider deepgram,
			FirebaseService firebase) {
		this.gemini = gemini;
		this.deepgram = deepgram;
		this.firebase = firebase;
	}

	@Override
	public String name() {
		return "SELECTED";
	}

	@Override
	public String transcribe(AudioChunk chunk, String metadataId) throws IOException {
		AudioMetadata metadata = firebase.getAudioMetadataById(metadataId);
		if (metadata == null)
			throw new IOException("Transcription job not found");
		return provider(metadata.getTranscriptionProvider()).transcribe(chunk, metadataId);
	}

	public String name(String metadataId) throws IOException {
		AudioMetadata metadata = firebase.getAudioMetadataById(metadataId);
		if (metadata == null)
			throw new IOException("Transcription job not found");
		return provider(metadata.getTranscriptionProvider()).name();
	}

	public String transcribeMedia(Path file, String provider, String contextId) throws IOException {
		if ("DEEPGRAM".equals(TranscriptionProviderSelection.stored(provider))) {
			return deepgram.transcribeFile(file);
		}
		return gemini.transcribe(new AudioChunk(0, 0, 0, false, file), contextId);
	}

	public DeepgramTranscriptionProvider.Result transcribeDeepgram(Path file) throws IOException {
		return deepgram.transcribeDetailed(file);
	}

	public DeepgramTranscriptionProvider.Result transcribeDetailed(AudioChunk chunk, String metadataId)
			throws IOException {
		AudioMetadata metadata = firebase.getAudioMetadataById(metadataId);
		if (metadata == null)
			throw new IOException("Transcription job not found");
		if ("DEEPGRAM".equals(TranscriptionProviderSelection.stored(metadata.getTranscriptionProvider()))) {
			return deepgram.transcribeDetailed(chunk.path());
		}
		return new DeepgramTranscriptionProvider.Result(gemini.transcribe(chunk, metadataId), java.util.List.of());
	}

	private TranscriptionProvider provider(String value) {
		return "DEEPGRAM".equals(TranscriptionProviderSelection.stored(value)) ? deepgram : gemini;
	}
}
