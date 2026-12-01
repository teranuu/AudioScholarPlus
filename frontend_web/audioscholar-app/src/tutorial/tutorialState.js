export const tutorialSteps = [
  'Upload One Lecture',
  'Wait for Processing',
  'Review Audio Quality',
  'Review Output and Warnings',
  'Upload Three Related Sources',
  'Review Merged Output',
];

export const samples = [
  { name: 'Source 1 · Sample lecture audio', id: '1GUKm0ZS6OOS7nCpnvYuvELQxy8a-Cbhm' },
  { name: 'Source 2 · Related lecture audio or video', id: '11_yO7oYKPzgUKppSD7uGNgYlbTbcPq8_' },
  { name: 'Source 3 · Lecture slides', id: '1GStYJmNxSGZ-WHizTF02DxV9MXlztx7X' },
];

export const initialTutorial = { enabled: false, dismissed: false, step: 0, furthestStep: 0, recordingId: null, jobId: null };

export function tutorialProgress(state) {
  return Math.max(state.step, Number.isInteger(state.furthestStep) && state.furthestStep <= tutorialSteps.length ? state.furthestStep : 0);
}

export function returnToTutorialStep(state, step) {
  if (!state.enabled || !Number.isInteger(step) || step < 0 || step > tutorialProgress(state)) return state;
  if (step > 0 && step < 4 && !state.recordingId) return state;
  if (step >= 5 && !state.jobId) return state;
  return { ...state, step, furthestStep: tutorialProgress(state) };
}

const progressTo = (state, step) => ({ ...state, step, furthestStep: Math.max(tutorialProgress(state), step) });

export function tutorialKey(userId) {
  return `audioscholar_tutorial_v1_${userId}`;
}

export function readTutorial(userId) {
  if (!userId) return initialTutorial;
  try {
    const saved = JSON.parse(localStorage.getItem(tutorialKey(userId)));
    if (saved && Number.isInteger(saved.step) && saved.step >= 0 && saved.step <= tutorialSteps.length) {
      return { ...initialTutorial, ...saved, furthestStep: tutorialProgress(saved) };
    }
  } catch {
    // A damaged browser entry should not break the application.
  }
  return initialTutorial;
}

export function advanceTutorial(state, event) {
  if (event.type === 'singleCancelled' && event.recordingId && event.recordingId === state.recordingId)
    return { ...initialTutorial, enabled: state.enabled, dismissed: state.dismissed };
  if (event.type === 'multiCancelled' && event.jobId && event.jobId === state.jobId)
    return { ...state, step: 4, furthestStep: 4, jobId: null };
  if (!state.enabled) return state;
  if (event.type === 'singleSubmitted' && state.step === 0 && event.recordingId) {
    return { ...state, step: 1, furthestStep: 1, recordingId: event.recordingId, jobId: null };
  }
  if (event.type === 'singleReady' && state.step === 1 && event.recordingId === state.recordingId) {
    return tutorialProgress(state) > 1 ? state : progressTo(state, 2);
  }
  if (event.type === 'qualityReviewed' && state.step === 2 && event.recordingId === state.recordingId) {
    return progressTo(state, 3);
  }
  if (event.type === 'outputReviewed' && state.step === 3 && event.recordingId === state.recordingId) {
    return progressTo(state, 4);
  }
  if (event.type === 'multiSubmitted' && state.step === 4 && event.jobId && event.sourceCount === 3) {
    return { ...state, step: 5, furthestStep: 5, jobId: event.jobId };
  }
  if (event.type === 'mergedReviewed' && state.step === 5 && event.jobId === state.jobId && event.status === 'COMPLETE') {
    return progressTo(state, 6);
  }
  return state;
}
