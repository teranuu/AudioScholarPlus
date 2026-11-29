export const target = (name) => `[data-tutorial="${name}"]`;

export function tutorialDestination(state, step = state.step) {
  if (step === 0) return '/upload';
  if (step < 4) return state.recordingId ? `/recordings/${state.recordingId}` : '/upload';
  return '/upload/multi-source';
}

const info = (element, title, description) => ({ element, popover: { title, description } });
const action = (element, title, instruction, extra = {}) => ({
  element, popover: { title, instruction }, ...extra,
});
const ready = (name, title, instruction) => action(target(name), title, instruction, { data: { waitForReady: true, instruction } });
const confirmTitle = (name) => action(target(name), 'Name this lecture', 'Type a title, or keep the suggested title. Press Enter or Tab to confirm it.', {
  focus: 'element',
  advanceOn: {
    event: ['change', 'keydown'],
    when: (element, _step, { event }) => {
      if (event.key === 'Enter') event.preventDefault();
      return Boolean(element.value.trim()) &&
        (event.type === 'change' || event.key === 'Enter' || event.key === 'Tab');
    },
  },
});
const submit = (name) => action(target(name), 'Submit when you are ready',
  'Click the upload button. This step waits for the server to accept your upload. If it fails, correct the form and retry.',
  { allowPageInteraction: true });

export function walkthroughSteps(state, pathname) {
  if (state.step === 6) return [info(target('panel'), 'Both tasks complete', 'You can restart from the dashboard or turn off the tutorial. Your work remains saved.')];
  const destination = tutorialDestination(state);
  if (pathname !== destination) {
    return [action(target('panel'), 'Continue your workflow', 'Use the tutorial navigation link to open the current task. You can pause the walkthrough at any time.')];
  }
  if (state.step === 0 || state.step === 4) {
    const multi = state.step === 4;
    return [
      info(target('samples'), multi ? 'Gather three related sources' : 'Get the sample lecture', 'Download the sample files, then choose Next. You will select the files yourself; nothing is uploaded automatically.'),
      ready(multi ? 'multi-media' : 'single-media', multi ? 'Select both media sources' : 'Select your lecture', multi ? 'Select two audio or video files. Invalid files and cancelled selections will not advance the guide.' : 'Click the file picker and select a supported lecture file.'),
      ...(multi ? [ready('multi-documents', 'Add the lecture slides', 'Select one document so the tutorial has two media sources and one document.')] : []),
      confirmTitle(multi ? 'multi-title' : 'single-title'),
      ready(multi ? 'multi-output' : 'single-output', 'Choose an output type', 'Click Notes, Study Material, or Review Material to choose the output structure.'),
      submit(multi ? 'multi-submit' : 'single-submit'),
    ];
  }
  if (state.step === 1) return [action(target('panel'), 'Processing your lecture', 'Wait for the submitted recording to finish. If you are revisiting this completed stage, select Continue workflow. You can pause and return later.', { allowPageInteraction: true })];
  if (state.step === 2 || state.step === 3) {
    return [
      action(target('summary-tab'), 'Open the Summary tab', 'Click Summary to view the generated output and recording quality report.', { advanceOn: 'click' }),
      info(state.step === 2 ? '#tutorial-quality-report' : '#tutorial-generated-output', state.step === 2 ? 'Review recording quality' : 'Review your generated output', state.step === 2 ? 'Read the all-clear result, or each issue, interval and recommendation. Use Play from here when available. Unavailable analysis is not an all-clear result.' : 'Read the output and source-supported key points. Expand any warning indicators and review their explanation and audio interval.'),
      action(target('panel'), 'Confirm your review', 'Click the Reviewed button when you have finished. If the output or warnings are still loading, wait or use the retry control.', { allowPageInteraction: true }),
    ];
  }
  return [
    ready('multi-result', 'Open your completed tutorial job', 'Open the tutorial job and wait for all sources to finish. If it fails or is incomplete, use the retry control in the tutorial panel.'),
    info(target('multi-quality'), 'Compare source quality', 'Review the separate quality assessment for each media source. Documents are outside audio assessment.'),
    info(target('merged-output'), 'Review the merged output', 'Read the combined output, source labels, key points, evidence, timestamps and references. Use the flashcard controls if you selected Review Material.'),
    action(target('panel'), 'Finish the workflow', 'Click Finish tutorial after reviewing the complete merged output.', { allowPageInteraction: true }),
  ];
}
