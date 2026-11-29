import test from 'node:test';
import assert from 'node:assert/strict';
import { build } from 'esbuild';
import { fileURLToPath } from 'node:url';
import { createElement } from 'react';
import { renderToStaticMarkup } from 'react-dom/server';

const bundle = await build({
  entryPoints: [fileURLToPath(new URL('./MultiSourceQualityReports.jsx', import.meta.url))],
  bundle: true, write: false, format: 'esm', jsx: 'automatic',
});
const { default: Reports } = await import(`data:text/javascript;base64,${Buffer.from(bundle.outputFiles[0].text).toString('base64')}`);
const media = { sourceFileId: 'a', sourceKind: 'MEDIA', sourceLabel: 'Source A', fileName: 'lecture.mp3' };
const render = (sources, status = 'COMPLETE') => renderToStaticMarkup(createElement(Reports, { job: { status, sourceFiles: sources } }));

test('mixed sources retain attribution, intervals, recommendations and document exemption', () => {
  const html = render([
    { ...media, qualityReport: { status: 'ISSUES_FOUND', issues: [{ issueType: 'AUDIO_CLIPPING', severity: 'HIGH', startTime: '00:15', endTime: '00:30', recommendedAction: 'Lower recording gain.' }] } },
    { sourceFileId: 'b', sourceKind: 'DOCUMENT', sourceLabel: 'Source B', fileName: 'slides.pdf' },
  ]);
  for (const text of ['Source A: lecture.mp3', 'Audio clipping', 'HIGH', '00:15', '00:30', 'Lower recording gain.', 'Source B: slides.pdf', 'does not apply to document sources', 'may miss or misidentify']) assert.ok(html.includes(text), text);
  assert.ok(!html.includes('all clear'));
});

test('only completed issue-free analysis is all clear', () => {
  assert.match(render([{ ...media, qualityReport: { status: 'ALL_CLEAR', analysisStatus: 'COMPLETED', issues: [] } }]), /Recording quality all clear/);
  assert.doesNotMatch(render([{ ...media, qualityReport: { status: 'ALL_CLEAR', analysisStatus: 'FAILED', issues: [] } }]), /Recording quality all clear/);
});

test('missing and unavailable reports are distinct from pending and all clear', () => {
  assert.match(render([media], 'PROCESSING'), /assessment is pending/);
  for (const status of ['COMPLETE', 'INCOMPLETE', 'FAILED']) {
    assert.match(render([media], status), /No saved audio assessment/);
    assert.doesNotMatch(render([media], status), /all clear|assessment is pending/);
  }
  assert.match(render([{ ...media, qualityReport: { status: 'UNAVAILABLE' } }]), /could not produce a complete assessment/);
  assert.match(render([{ ...media, qualityReport: { status: 'UNAVAILABLE', failureCode: 'DECODER_TIMEOUT' } }]), /Audio decoding timed out/);
});

test('empty jobs do not render a report', () => assert.equal(render([]), ''));
