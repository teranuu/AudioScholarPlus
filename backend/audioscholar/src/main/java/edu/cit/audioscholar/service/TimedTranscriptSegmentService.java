package edu.cit.audioscholar.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;

import edu.cit.audioscholar.model.SourceFile;

@Service
public class TimedTranscriptSegmentService {
	private final FirebaseService firebase;
	public TimedTranscriptSegmentService(FirebaseService firebase) {
		this.firebase = firebase;
	}

	public List<Map<String, Object>> persist(SourceFile source) {
		return persist(source, List.of());
	}

	public List<Map<String, Object>> persist(SourceFile source, List<TimedWord> words) {
		if (!words.isEmpty())
			return persistTimed(source, words);
		String transcript = source.getTranscriptText() == null ? "" : source.getTranscriptText().trim();
		if (transcript.isBlank())
			return List.of();
		String[] sentences = transcript.split("(?<=[.!?])\\s+|\\R+");
		List<String> chunks = new ArrayList<>();
		for (String sentence : sentences)
			if (!sentence.isBlank())
				chunks.add(sentence.trim());
		if (chunks.isEmpty())
			chunks.add(transcript);
		long durationMs = source.getDurationSeconds() != null && source.getDurationSeconds() > 0
				? source.getDurationSeconds() * 1000
				: Math.max(1000, transcript.split("\\s+").length * 400L);
		List<Map<String, Object>> result = new ArrayList<>();
		Map<String, Map<String, Object>> pending = new LinkedHashMap<>();
		for (int index = 0; index < chunks.size(); index++) {
			long start = durationMs * index / chunks.size();
			long end = durationMs * (index + 1) / chunks.size();
			String text = chunks.get(index);
			String id = ValidationEventService.digest(source.getSourceFileId() + ":" + index + ":" + text);
			Map<String, Object> row = new LinkedHashMap<>();
			row.put("segmentId", id);
			row.put("jobId", source.getJobId());
			row.put("sourceFileId", source.getSourceFileId());
			row.put("startMs", start);
			row.put("endMs", end);
			row.put("contentHash", ValidationEventService.digest(text));
			row.put("textArtifactRef", "transcriptSegments/" + id);
			row.put("text", text);
			row.put("algorithmVersion", "proportional-sentence-timing-v1");
			pending.put(id, row);
			result.add(row);
			if (pending.size() == 450) {
				firebase.saveDataBatch("transcriptSegments", pending);
				pending = new LinkedHashMap<>();
			}
		}
		firebase.saveDataBatch("transcriptSegments", pending);
		return result;
	}

	public void persistPdfPages(SourceFile source, List<String> pages) {
		Map<String, Map<String, Object>> pending = new LinkedHashMap<>();
		for (int i = 0; i < pages.size(); i++) {
			int passage = 0;
			for (String text : pages.get(i).replaceAll("\\s+", " ").split("(?<=[.!?])\\s+")) {
				if (text.isBlank())
					continue;
				String id = ValidationEventService
						.digest(source.getSourceFileId() + ":page:" + (i + 1) + ":" + passage++);
				pending.put(id,
						Map.of("segmentId", id, "sourceFileId", source.getSourceFileId(), "jobId", source.getJobId(),
								"pageNumber", i + 1, "text", text.strip(), "algorithmVersion", "pdf-page-v1"));
				if (pending.size() == 450) {
					firebase.saveDataBatch("transcriptSegments", pending);
					pending = new LinkedHashMap<>();
				}
			}
		}
		if (!pending.isEmpty())
			firebase.saveDataBatch("transcriptSegments", pending);
	}

	private List<Map<String, Object>> persistTimed(SourceFile source, List<TimedWord> words) {
		List<Map<String, Object>> result = new ArrayList<>();
		Map<String, Map<String, Object>> pending = new LinkedHashMap<>();
		for (int index = 0; index < words.size();) {
			int endIndex = index;
			do {
				endIndex++;
			} while (endIndex < words.size() && endIndex - index < 100
					&& !words.get(endIndex - 1).text().matches(".*[.!?]$"));
			List<TimedWord> passage = words.subList(index, endIndex);
			String text = passage.stream().map(TimedWord::text).reduce((a, b) -> a + " " + b).orElse("");
			String id = ValidationEventService.digest(source.getSourceFileId() + ":" + index + ":" + text);
			Map<String, Object> row = new LinkedHashMap<>();
			row.put("segmentId", id);
			row.put("jobId", source.getJobId());
			row.put("sourceFileId", source.getSourceFileId());
			row.put("startMs", passage.get(0).startMs());
			row.put("endMs", passage.get(passage.size() - 1).endMs());
			row.put("contentHash", ValidationEventService.digest(text));
			row.put("textArtifactRef", "transcriptSegments/" + id);
			row.put("text", text);
			row.put("algorithmVersion", "deepgram-sentence-timing-v2");
			pending.put(id, row);
			result.add(row);
			index = endIndex;
			if (pending.size() == 450) {
				firebase.saveDataBatch("transcriptSegments", pending);
				pending = new LinkedHashMap<>();
			}
		}
		if (!pending.isEmpty())
			firebase.saveDataBatch("transcriptSegments", pending);
		return result;
	}
}
