import test from 'node:test';
import assert from 'node:assert/strict';
import { advanceTutorial, initialTutorial, readTutorial, returnToTutorialStep, tutorialKey, tutorialProgress } from './tutorialState.js';

test('cancelling the tracked process clears stale tutorial progress even while disabled', () => {
  const state = { ...initialTutorial, step: 5, furthestStep: 5, recordingId: 'r', jobId: 'j' };
  assert.equal(advanceTutorial(state, { type: 'singleCancelled', recordingId: 'other' }), state);
  assert.equal(advanceTutorial(state, { type: 'singleCancelled', recordingId: 'r' }).recordingId, null);
  const cancelled = advanceTutorial(state, { type: 'multiCancelled', jobId: 'j' });
  assert.equal(cancelled.step, 4);
  assert.equal(cancelled.jobId, null);
  assert.equal(cancelled.recordingId, 'r');
});

test('previous stages preserve source identities and allow returning to reached stages', () => {
  const completed = { ...initialTutorial, enabled: true, step: 6, furthestStep: 6, recordingId: 'r1', jobId: 'j1' };
  const previous = returnToTutorialStep(completed, 5);
  assert.equal(previous.step, 5);
  assert.equal(previous.jobId, 'j1');
  const processing = returnToTutorialStep(previous, 1);
  assert.equal(processing.recordingId, 'r1');
  assert.equal(tutorialProgress(processing), 6);
  assert.equal(advanceTutorial(processing, { type: 'singleReady', recordingId: 'r1' }), processing,
    'completed processing must not immediately bounce users out of a revisited step');
  assert.equal(returnToTutorialStep(processing, 6).step, 6);
});

test('workflow navigation cannot unlock unreached stages or go before the first step', () => {
  const current = { ...initialTutorial, enabled: true, step: 2, furthestStep: 2, recordingId: 'r1' };
  for (const step of [-1, 3, 7, 1.5]) assert.equal(returnToTutorialStep(current, step), current);
  assert.equal(returnToTutorialStep({ ...current, enabled: false }, 0).step, 2);
});

test('new submissions invalidate downstream tutorial progress without deleting any output', () => {
  const revisited = { ...initialTutorial, enabled: true, step: 0, furthestStep: 6, recordingId: 'old', jobId: 'old-job' };
  const submitted = advanceTutorial(revisited, { type: 'singleSubmitted', recordingId: 'new' });
  assert.equal(submitted.furthestStep, 1);
  assert.equal(submitted.jobId, null);
  assert.equal(revisited.jobId, 'old-job');
  assert.deepEqual({ ...initialTutorial, enabled: true }, {
    enabled: true, dismissed: false, step: 0, furthestStep: 0, recordingId: null, jobId: null,
  });
});

test('the guided sequence follows only its submitted recording and job', () => {
  let state = { ...initialTutorial, enabled: true };
  state = advanceTutorial(state, { type: 'singleSubmitted', recordingId: 'recording-1' });
  assert.equal(state.step, 1);
  assert.equal(advanceTutorial(state, { type: 'singleReady', recordingId: 'other' }).step, 1);
  state = advanceTutorial(state, { type: 'singleReady', recordingId: 'recording-1' });
  state = advanceTutorial(state, { type: 'qualityReviewed', recordingId: 'recording-1' });
  state = advanceTutorial(state, { type: 'outputReviewed', recordingId: 'recording-1' });
  assert.equal(advanceTutorial(state, { type: 'multiSubmitted', jobId: 'job-1', sourceCount: 2 }).step, 4);
  state = advanceTutorial(state, { type: 'multiSubmitted', jobId: 'job-1', sourceCount: 3 });
  assert.equal(advanceTutorial(state, { type: 'mergedReviewed', jobId: 'job-1', status: 'INCOMPLETE' }).step, 5);
  assert.equal(advanceTutorial(state, { type: 'mergedReviewed', jobId: 'other', status: 'COMPLETE' }).step, 5);
  assert.equal(advanceTutorial(state, { type: 'mergedReviewed', jobId: 'job-1', status: 'COMPLETE' }).step, 6);
});

test('saved progress is isolated per account and ignores damaged entries', () => {
  const entries = new Map();
  globalThis.localStorage = {
    getItem: (key) => entries.get(key) ?? null,
    setItem: (key, value) => entries.set(key, value),
  };
  entries.set(tutorialKey('user-1'), JSON.stringify({ enabled: true, step: 3, recordingId: 'recording-1' }));
  entries.set(tutorialKey('user-2'), '{broken');
  assert.equal(readTutorial('user-1').step, 3);
  assert.equal(readTutorial('user-1').furthestStep, 3);
  assert.equal(readTutorial('user-2').step, 0);
  assert.equal(readTutorial(null).enabled, false);
});
