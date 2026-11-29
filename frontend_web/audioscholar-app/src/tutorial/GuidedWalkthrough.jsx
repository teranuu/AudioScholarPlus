import { useEffect, useRef } from 'react';
import { driver } from 'driver.js';
import 'driver.js/dist/driver.css';
import './walkthrough.css';
import { walkthroughSteps, target } from './walkthroughSteps';

export default function GuidedWalkthrough({ state, pathname, account, visible, onPause }) {
  const { enabled, step, recordingId, jobId } = state;
  const positions = useRef(new Map());
  const pauseRef = useRef(onPause);
  useEffect(() => { pauseRef.current = onPause; }, [onPause]);

  useEffect(() => {
    if (!enabled || !visible || !account) return undefined;
    let disposed = false;
    let observer;
    const key = `${account}:${pathname}:${step}:${recordingId}:${jobId}`;
    const reducedMotion = window.matchMedia('(prefers-reduced-motion: reduce)').matches;
    const steps = walkthroughSteps({ step, recordingId, jobId }, pathname);
    const tour = driver({
      steps,
      animate: !reducedMotion,
      smoothScroll: !reducedMotion,
      duration: 300,
      overlayOpacity: 0.55,
      stagePadding: 8,
      stageRadius: 12,
      popoverClass: 'audioscholar-walkthrough',
      showProgress: true,
      progressText: `Workflow ${Math.min(step + 1, 6)}/6 · {{current}} of {{total}}`,
      nextBtnText: 'Next',
      prevBtnText: 'Back',
      doneBtnText: steps.at(-1).popover.instruction ? 'Waiting for action' : 'Close guide',
      closeBtnLabel: 'Pause walkthrough',
      allowClose: true,
      overlayClickBehavior: 'none',
      allowedElements: target('panel'),
      waitForElement: 10000,
      onElementMissing: () => tour.destroy(),
      onHighlightStarted: (element, step, { index }) => {
        positions.current.set(key, index);
        if (!step.data?.waitForReady) return;
        const ready = element?.dataset.tutorialReady === 'true';
        step.popover.instruction = ready ? '' : step.data.instruction;
        step.popover.description = ready ? 'This selection is ready. Choose Next to continue.' : '';
      },
      onHighlighted: (element, step) => {
        observer?.disconnect();
        if (!element || !step.data?.waitForReady) return;
        if (element.dataset.tutorialReady === 'true') {
          // A selection can finish while the highlight is still animating.
          if (step.popover.instruction) {
            tour.advance();
            return;
          }
        }
        observer = new MutationObserver(() => {
          if (element.dataset.tutorialReady === 'true') {
            observer.disconnect();
            tour.advance();
          } else {
            step.popover.instruction = step.data.instruction;
            tour.updatePopover({ instruction: step.data.instruction, description: '' });
          }
        });
        observer.observe(element, { attributes: true, attributeFilter: ['data-tutorial-ready'] });
      },
      onDeselected: () => observer?.disconnect(),
      onDestroyed: () => {
        observer?.disconnect();
        if (!disposed) pauseRef.current();
      },
    });
    tour.drive(Math.min(positions.current.get(key) || 0, steps.length - 1));
    return () => {
      disposed = true;
      observer?.disconnect();
      tour.destroy();
    };
  }, [enabled, step, recordingId, jobId, pathname, account, visible]);
  return null;
}
