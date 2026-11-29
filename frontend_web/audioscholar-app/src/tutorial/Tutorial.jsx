import { createContext, useContext, useEffect, useState } from 'react';
import { createPortal } from 'react-dom';
import { FiChevronDown, FiChevronUp } from 'react-icons/fi';
import { Link, useLocation, useNavigate } from 'react-router-dom';
import { advanceTutorial, initialTutorial, readTutorial, returnToTutorialStep, samples, tutorialKey, tutorialProgress, tutorialSteps } from './tutorialState';
import GuidedWalkthrough from './GuidedWalkthrough';
import { tutorialDestination } from './walkthroughSteps';

const TutorialContext = createContext(null);

export function TutorialProvider({ children }) {
  const location = useLocation();
  const navigate = useNavigate();
  const userId = localStorage.getItem('AuthToken') && localStorage.getItem('userId');
  const [account, setAccount] = useState(userId);
  const [state, setState] = useState(() => readTutorial(userId));
  const [walkthroughVisible, setWalkthroughVisible] = useState(true);
  const [walkthroughRun, setWalkthroughRun] = useState(0);

  useEffect(() => {
    if (account !== userId) {
      setAccount(userId);
      setState(readTutorial(userId));
      setWalkthroughVisible(true);
    }
  }, [account, userId, location.pathname]);

  const update = (change) => {
    if (!userId || account !== userId) return;
    setState((current) => {
      const next = typeof change === 'function' ? change(current) : change;
      localStorage.setItem(tutorialKey(userId), JSON.stringify(next));
      return next;
    });
  };

  const value = {
    state: account === userId ? state : initialTutorial,
    start: () => { setWalkthroughRun((run) => run + 1); setWalkthroughVisible(true); update({ ...initialTutorial, enabled: true }); },
    resume: () => { setWalkthroughVisible(true); update((current) => ({ ...current, enabled: true })); },
    walkthroughVisible,
    showWalkthrough: () => setWalkthroughVisible(true),
    pauseWalkthrough: () => setWalkthroughVisible(false),
    goToStep: (step) => {
      if (!userId || account !== userId) return;
      const next = returnToTutorialStep(state, step);
      if (next === state) return;
      update(next);
      setWalkthroughRun((run) => run + 1);
      navigate(tutorialDestination(next));
    },
    reset: () => {
      if (!userId || account !== userId) return;
      update({ ...initialTutorial, enabled: true });
      setWalkthroughRun((run) => run + 1);
      setWalkthroughVisible(true);
      navigate('/upload');
    },
    disable: () => update((current) => ({ ...current, enabled: false, dismissed: true })),
    dismiss: () => update((current) => ({ ...current, dismissed: true })),
    retryMulti: () => update((current) => ({ ...current, step: 4, furthestStep: 4, jobId: null })),
    advance: (event) => update((current) => advanceTutorial(current, event)),
  };
  return <TutorialContext.Provider value={value}>{children}<GuidedWalkthrough key={`${userId}:${walkthroughRun}`} state={value.state} pathname={location.pathname} account={userId} visible={walkthroughVisible} onPause={value.pauseWalkthrough} /></TutorialContext.Provider>;
}

export function useTutorial() {
  return useContext(TutorialContext);
}

function SampleLinks({ sourceIndexes }) {
  return <ul data-tutorial="samples" className="mt-3 space-y-2 text-sm">
    {sourceIndexes.map((index) => {
      const sample = samples[index];
      return <li key={sample.id} className="flex flex-wrap items-center gap-2">
        <span>{sample.name}</span>
        <a className="text-teal-700 dark:text-teal-300 underline" href={`https://drive.google.com/uc?export=download&id=${sample.id}`} target="_blank" rel="noopener noreferrer">Download</a>
        <a className="text-teal-700 dark:text-teal-300 underline" href={`https://drive.google.com/file/d/${sample.id}/view`} target="_blank" rel="noopener noreferrer">Open in Drive</a>
      </li>;
    })}
  </ul>;
}

export function TutorialPanel({ detail, action, actionLabel, children }) {
  const { state, disable, walkthroughVisible, showWalkthrough, pauseWalkthrough, goToStep, reset } = useTutorial();
  const location = useLocation();
  const [collapsed, setCollapsed] = useState(false);
  if (!state.enabled) return null;
  const expanded = walkthroughVisible || !collapsed;
  const currentStep = tutorialSteps[state.step];
  return createPortal(<section data-tutorial="panel" aria-label="Guided tutorial" className="tutorial-floating-panel rounded-2xl border border-teal-200 bg-white p-4 text-gray-900 shadow-xl dark:border-teal-800 dark:bg-gray-800 dark:text-gray-100">
    <div className="flex flex-wrap items-start justify-between gap-3">
      <div>
        <p className="text-sm text-teal-800 dark:text-teal-300">Guided tutorial · {state.step < 6 ? `Step ${state.step + 1} of 6` : 'Complete'}</p>
        <h2 className="text-base font-semibold" tabIndex="-1">{currentStep || 'Both tasks complete'}</h2>
      </div>
      <button type="button" aria-label={expanded ? 'Minimize tutorial panel' : 'Expand tutorial panel'} aria-expanded={expanded} aria-controls="tutorial-panel-details" onClick={() => { if (expanded) pauseWalkthrough(); setCollapsed(expanded); }} className="rounded-lg p-2 text-gray-500 hover:bg-gray-100 dark:text-gray-300 dark:hover:bg-gray-700 focus-visible:outline-teal-500">{expanded ? <FiChevronDown /> : <FiChevronUp />}</button>
    </div>
    <div className="mt-3 flex flex-wrap items-center gap-2 text-sm">
      <button type="button" onClick={walkthroughVisible ? pauseWalkthrough : showWalkthrough} className="rounded-lg bg-[#2D8A8A] px-3 py-2 font-medium text-white hover:bg-[#236b6b] focus-visible:outline-teal-500">{walkthroughVisible ? 'Pause walkthrough' : 'Resume walkthrough'}</button>
      <button type="button" onClick={disable} className="rounded-lg px-3 py-2 text-gray-600 hover:bg-gray-100 dark:text-gray-300 dark:hover:bg-gray-700 focus-visible:outline-teal-500">Turn off tutorial</button>
    </div>
    <div className="mt-2 flex flex-wrap gap-3 text-xs text-teal-700 dark:text-teal-300">
      <button type="button" disabled={state.step === 0} onClick={() => goToStep(state.step - 1)} className="underline disabled:opacity-40 disabled:cursor-not-allowed">Previous workflow step</button>
      {state.step < tutorialProgress(state) && <button type="button" onClick={() => goToStep(state.step + 1)} className="underline">Continue workflow</button>}
      <button type="button" onClick={reset} className="underline" title="Reset tutorial progress. Uploaded files and generated outputs are kept.">Restart tutorial</button>
    </div>
    <div id="tutorial-panel-details" hidden={!expanded} className="mt-3 border-t border-gray-200 pt-1 dark:border-gray-700">
    {state.step === 6 ? <p className="mt-2">You’ve completed both tasks. Please return to the research team for the next step.</p> : <>
      {detail && <p className="mt-2 text-sm">{detail}</p>}
      {location.pathname !== tutorialDestination(state) && <Link className="mt-3 inline-block rounded bg-teal-700 px-4 py-2 text-white" to={tutorialDestination(state)}>Go to current task</Link>}
      {(state.step === 0 || state.step === 4) && <SampleLinks sourceIndexes={state.step === 0 ? [0] : [0, 1, 2]} />}
      {state.step === 1 && <p className="mt-2 text-sm">{tutorialProgress(state) > 1 ? 'This recording has already finished processing. Select Continue workflow to review its quality report again.' : 'Leave the page open while processing. Avoid refreshing, cancelling, or submitting the same recording again.'}</p>}
      {state.step === 5 && <p className="mt-2 text-sm">Wait until all three sources finish. Read the full merged output, key points, source labels, evidence, timestamps, and references for Sources 1–3.</p>}
      {children}
      {action && <div className="mt-3">{typeof action === 'string' ? <Link className="inline-block rounded bg-teal-700 px-4 py-2 text-white" to={action}>{actionLabel}</Link> : <button type="button" className="rounded bg-teal-700 px-4 py-2 text-white disabled:opacity-50" onClick={action} disabled={!actionLabel}>{actionLabel}</button>}</div>}
      <nav aria-label="Tutorial workflow" className="mt-3"><ol className="flex flex-wrap gap-x-5 gap-y-2 text-xs">{tutorialSteps.map((step, index) => <li key={step} className={index === state.step ? 'font-bold text-teal-800 dark:text-teal-300' : ''} aria-current={index === state.step ? 'step' : undefined}>{index <= tutorialProgress(state) ? <button type="button" className="underline text-left" onClick={() => goToStep(index)}>{index + 1}. {step}</button> : <span>{index + 1}. {step}</span>}</li>)}</ol></nav>
    </>}
    </div>
  </section>, document.body);
}

export function TutorialDashboard() {
  const { state, start, resume, dismiss } = useTutorial();
  if (state.enabled) {
    const destinations = ['/upload', state.recordingId ? `/recordings/${state.recordingId}` : '/recordings', state.recordingId ? `/recordings/${state.recordingId}` : '/recordings', state.recordingId ? `/recordings/${state.recordingId}` : '/recordings', '/upload/multi-source', '/upload/multi-source'];
    return <TutorialPanel detail="Follow the current step, then return here whenever you need to resume." action={state.step < 6 ? destinations[state.step] : null} actionLabel="Continue tutorial" />;
  }
  if (state.step > 0 && state.step < 6) return <section className="mb-6 rounded-xl bg-white p-5 shadow dark:bg-gray-800 dark:text-white"><p>Guided tutorial paused at step {state.step + 1}.</p><button className="mt-3 rounded bg-teal-700 px-4 py-2 text-white" onClick={resume}>Resume tutorial</button></section>;
  if (state.step === 6) return <section className="mb-6 rounded-xl bg-white p-5 shadow dark:bg-gray-800 dark:text-white"><p>You’ve completed both tasks. Please return to the research team for the next step.</p><button className="mt-3 rounded bg-teal-700 px-4 py-2 text-white" onClick={start}>Restart tutorial</button></section>;
  if (state.dismissed) return <button className="mb-6 rounded bg-teal-700 px-4 py-2 text-white" onClick={start}>Start guided tutorial</button>;
  return <section className="mb-6 rounded-xl border border-teal-200 bg-teal-50 p-5"><h2 className="text-lg font-semibold">Try the guided tutorial</h2><p className="mt-1">Use a sample lecture to review audio quality and generated notes, then combine three related sources into one set of notes. About 20–30 minutes.</p><div className="mt-3 flex gap-3"><button className="rounded bg-teal-700 px-4 py-2 text-white" onClick={start}>Start tutorial</button><button className="underline" onClick={dismiss}>Maybe later</button></div></section>;
}
