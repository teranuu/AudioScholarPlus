import QualityReportSection from '../../components/QualityReport/QualityReportSection';

const TERMINAL_STATUSES = new Set(['COMPLETE', 'INCOMPLETE', 'FAILED']);

export default function MultiSourceQualityReports({ job }) {
  if (!job?.sourceFiles?.length) return null;
  const terminal = TERMINAL_STATUSES.has(job.status);
  return (
    <section className="mt-8 border-t border-gray-200 dark:border-gray-700 pt-6" aria-label="Audio quality assessment">
      <h2 className="text-lg font-semibold text-gray-900 dark:text-white mb-3">Audio quality assessment</h2>
      <p className="text-sm text-gray-600 dark:text-gray-300 mb-4">Each report applies to its named source. Timestamps are relative to the start of that source.</p>
      <div className="space-y-4">
        {job.sourceFiles.map((source) => (
          <section key={source.sourceFileId} aria-label={`${source.sourceLabel}: ${source.fileName}`}>
            <h3 className="font-medium text-gray-900 dark:text-white mb-2 break-words">{source.sourceLabel}: {source.fileName}</h3>
            {source.sourceKind === 'DOCUMENT' ? (
              <p className="text-sm text-gray-600 dark:text-gray-300">Audio quality assessment does not apply to document sources.</p>
            ) : source.qualityReport ? (
              <QualityReportSection report={source.qualityReport} />
            ) : terminal || source.transcriptionCompletedAt ? (
              <QualityReportSection />
            ) : (
              <p role="status" className="text-sm text-gray-600 dark:text-gray-300">Audio quality assessment is pending.</p>
            )}
          </section>
        ))}
      </div>
    </section>
  );
}
