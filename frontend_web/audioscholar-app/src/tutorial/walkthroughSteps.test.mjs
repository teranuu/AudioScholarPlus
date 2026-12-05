import test from 'node:test';
import assert from 'node:assert/strict';
import { target, tutorialDestination, walkthroughSteps } from './walkthroughSteps.js';

const state = { step: 0, recordingId: 'recording-1', jobId: 'job-1' };

test('single upload gates selection, typing and submission instead of advancing on upload clicks', () => {
  const steps = walkthroughSteps(state, '/upload');
  assert.equal(steps[1].data.waitForReady, true);
  const title = steps[2];
  let prevented = false;
  const event = { type: 'keydown', key: 'Enter', preventDefault: () => { prevented = true; } };
  assert.equal(title.advanceOn.when({ value: ' ' }, title, { event }), false);
  assert.equal(prevented, true, 'Enter must not submit the form');
  assert.equal(title.advanceOn.when({ value: 'Lecture' }, title, { event }), true);
  assert.equal(title.advanceOn.when({ value: 'L' }, title, { event: { type: 'input' } }), false);
  const submit = steps.at(-1);
  assert.ok(submit.popover.instruction);
  assert.equal(submit.advanceOn, undefined, 'only accepted submissions change the workflow');
});

test('multi upload guides both media and documents before submitting', () => {
  const steps = walkthroughSteps({ ...state, step: 4 }, '/upload/multi-source');
  assert.deepEqual(steps.filter((step) => step.data?.waitForReady).map((step) => step.element),
    [target('multi-media'), target('multi-documents'), target('multi-output')]);
});

test('wrong routes guide navigation instead of highlighting unrelated recordings', () => {
  const current = { ...state, step: 2 };
  assert.equal(tutorialDestination(current), '/recordings/recording-1');
  assert.equal(walkthroughSteps(current, '/recordings/other')[0].element, target('panel'));
  assert.equal(walkthroughSteps(current, '/recordings/recording-1')[0].advanceOn, 'click');
});

test('merged review waits for the matching completed job and requires explicit completion', () => {
  const steps = walkthroughSteps({ ...state, step: 5 }, '/upload/multi-source');
  assert.equal(steps[0].data.waitForReady, true);
  assert.equal(steps[0].element, target('multi-result'));
  assert.equal(steps.at(-1).element, target('panel'));
  assert.ok(steps.at(-1).popover.instruction);
});
