package edu.cit.audioscholar.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

import edu.cit.audioscholar.model.AudioChunk;
import edu.cit.audioscholar.model.AudioMetadata;

class SelectedTranscriptionProviderTest {
	@Test
	void deepgramJobNeverCallsGeminiTranscription() throws Exception {
		GeminiTranscriptionProvider gemini = mock(GeminiTranscriptionProvider.class);
		DeepgramTranscriptionProvider deepgram = mock(DeepgramTranscriptionProvider.class);
		FirebaseService firebase = mock(FirebaseService.class);
		AudioMetadata metadata = new AudioMetadata();
		metadata.setTranscriptionProvider("DEEPGRAM");
		when(firebase.getAudioMetadataById("job")).thenReturn(metadata);
		AudioChunk chunk = new AudioChunk(0, 0, 1000, false, Path.of("chunk.flac"));
		when(deepgram.transcribeDetailed(chunk.path())).thenReturn(
				new DeepgramTranscriptionProvider.Result("lecture", List.of(new TimedWord("lecture", 0, 800))));

		SelectedTranscriptionProvider selected = new SelectedTranscriptionProvider(gemini, deepgram, firebase);
		assertEquals("lecture", selected.transcribeDetailed(chunk, "job").text());
		verify(gemini, never()).transcribe(chunk, "job");
	}

	@Test
	void oldJobUsesGemini() throws Exception {
		GeminiTranscriptionProvider gemini = mock(GeminiTranscriptionProvider.class);
		DeepgramTranscriptionProvider deepgram = mock(DeepgramTranscriptionProvider.class);
		FirebaseService firebase = mock(FirebaseService.class);
		when(firebase.getAudioMetadataById("old")).thenReturn(new AudioMetadata());
		AudioChunk chunk = new AudioChunk(0, 0, 1000, false, Path.of("chunk.flac"));
		when(gemini.transcribe(chunk, "old")).thenReturn("legacy");
		assertEquals("legacy",
				new SelectedTranscriptionProvider(gemini, deepgram, firebase).transcribeDetailed(chunk, "old").text());
	}

	@Test
	void deepgramRequiresKeyWhenSelected() {
		assertThrows(IllegalArgumentException.class, () -> new TranscriptionProviderSelection("deepgram", ""));
		assertEquals("DEEPGRAM", new TranscriptionProviderSelection("deepgram", "test-key").selected());
	}

	@Test
	void parsesDeepgramWordsAndRejectsMissingTiming() throws Exception {
		ObjectMapper mapper = new ObjectMapper();
		String payload = """
				{"results":{"channels":[{"alternatives":[{"transcript":"Hello class.",
				"words":[{"word":"Hello","punctuated_word":"Hello","start":0.2,"end":0.5},
				{"word":"class","punctuated_word":"class.","start":0.5,"end":0.9}]}]}]}}
				""";
		DeepgramTranscriptionProvider.Result result = DeepgramTranscriptionProvider
				.parseResult(mapper.readTree(payload));
		assertEquals("Hello class.", result.text());
		assertEquals(new TimedWord("class.", 500, 900), result.words().get(1));
		assertThrows(java.io.IOException.class, () -> DeepgramTranscriptionProvider.parseResult(
				mapper.readTree("{\"results\":{\"channels\":[{\"alternatives\":[{\"transcript\":\"Hello\"}]}]}}")));
	}
}
