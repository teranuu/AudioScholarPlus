import { FiAlertTriangle, FiCheckCircle } from 'react-icons/fi';

const formatIssueType = (value) => {
  const labels = {
    HIGH_BACKGROUND_NOISE: 'High background noise',
    INAUDIBLE_SPEECH: 'Inaudible speech',
    UNCLEAR_AUDIO: 'Unclear audio',
    AUDIO_CLIPPING: 'Audio clipping',
    MISSING_AUDIO: 'Missing audio',
  };
  return labels[value] || value || 'Recording issue';
};

const QualityIssueCard = ({ issue, onPlay }) => (
  <div className="bg-white border border-yellow-100 rounded-md p-3 text-sm">
    <div className="flex flex-wrap items-center gap-2 mb-1">
      <span className="font-semibold text-gray-900">{formatIssueType(issue.issueType)}</span>
      <span className="text-xs bg-yellow-100 text-yellow-800 px-2 py-0.5 rounded">{issue.severity || 'Notice'}</span>
      <span className="text-xs text-gray-500">{issue.startTime} - {issue.endTime}</span>
    </div>
    <p className="text-gray-700">{issue.recommendedAction}</p>
    {onPlay && issue.startTime && <button type="button" className="mt-2 text-sm text-teal-800 underline" onClick={() => onPlay(issue.startTime)}>Play from here</button>}
  </div>
);

const AllClearStatusBanner = () => (
  <div className="border border-green-200 bg-green-50 text-green-800 rounded-lg p-4 text-sm flex items-start gap-2">
    <FiCheckCircle className="mt-0.5 shrink-0" />
    <div>
      <div className="font-semibold">Recording quality all clear</div>
      <p className="mt-1 text-green-700">No major quality issues were detected in the measurable audio.</p>
    </div>
  </div>
);

const unavailableReasons = {
  SOURCE_MISSING: 'The source audio was unavailable for analysis.',
  DURATION_LIMIT: 'The recording exceeds the duration supported for a complete audio assessment.',
  DECODER_TIMEOUT: 'Audio decoding timed out before analysis could finish.',
  DECODER_FAILED: 'The audio could not be decoded for analysis.',
};

const QualityReportUnavailableBanner = ({ report }) => (
  <div className="border border-yellow-200 bg-yellow-50 text-yellow-800 rounded-lg p-4 text-sm">
    Quality report is not available for this recording.
    <p className="mt-1">{unavailableReasons[report?.failureCode] || (report ? 'Audio analysis could not produce a complete assessment.' : 'No saved audio assessment is available for this source.')}</p>
  </div>
);

const QualityReportSection = ({ report, onPlay }) => {
  if (!report) {
    return <QualityReportUnavailableBanner />;
  }

  const issues = report.issues || [];
  if (report.status === 'ALL_CLEAR' && issues.length === 0 && (!report.analysisStatus || report.analysisStatus === 'COMPLETED')) {
    return <AllClearStatusBanner />;
  }

  if (report.status === 'UNAVAILABLE' || issues.length === 0) {
    return <QualityReportUnavailableBanner report={report} />;
  }

  return (
    <div className="border border-yellow-200 bg-yellow-50 rounded-lg p-4">
      <div className="flex items-center gap-2 text-yellow-900 font-semibold mb-3">
        <FiAlertTriangle />
        Quality Report
      </div>
      <div className="space-y-2">
        {issues.map((issue, index) => (
          <QualityIssueCard key={issue.issueId || index} issue={issue} onPlay={onPlay} />
        ))}
      </div>
      <p className="text-xs text-yellow-800 mt-3">Automated assessment may miss or misidentify issues. Warnings describe recording conditions, not verified factual errors.</p>
    </div>
  );
};

export default QualityReportSection;
