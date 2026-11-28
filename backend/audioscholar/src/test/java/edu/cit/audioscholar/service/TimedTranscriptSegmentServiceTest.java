package edu.cit.audioscholar.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.*;

import org.junit.jupiter.api.Test;

import edu.cit.audioscholar.model.SourceFile;

class TimedTranscriptSegmentServiceTest {
	@Test
	void keepsDefinitionAndValueTogetherPastTwelveWordsWithRealTiming() {
		var service = new TimedTranscriptSegmentService(mock(FirebaseService.class));
		var source = new SourceFile();
		source.setSourceFileId("audio");
		source.setJobId("job");
		String text = "The golden ratio is represented by the Greek letter phi and approaches approximately 1.618034. Another sentence.";
		var words = new ArrayList<TimedWord>();
		for (String word : text.split(" ")) {
			int index = words.size();
			words.add(new TimedWord(word, index * 500L, (index + 1) * 500L));
		}
		var rows = service.persist(source, words);
		assertEquals(2, rows.size());
		assertTrue(rows.get(0).get("text").toString().endsWith("1.618034."));
		assertEquals(0L, rows.get(0).get("startMs"));
		assertEquals(rows.get(0).get("endMs"), rows.get(1).get("startMs"));
		assertEquals(text, String.join(" ", rows.stream().map(r -> r.get("text").toString()).toList()));
	}
	@Test
	void boundsUnpunctuatedPassagesWithoutDroppingWords() {
		var service = new TimedTranscriptSegmentService(mock(FirebaseService.class));
		var source = new SourceFile();
		source.setSourceFileId("audio");
		source.setJobId("job");
		var words = new ArrayList<TimedWord>();
		for (int i = 0; i < 205; i++)
			words.add(new TimedWord("word" + i, i * 10L, i * 10L + 10));
		var rows = service.persist(source, words);
		assertEquals(3, rows.size());
		assertEquals(205, rows.stream().mapToInt(r -> r.get("text").toString().split(" ").length).sum());
		assertEquals(2050L, rows.get(2).get("endMs"));
	}
}
