import { useSyncExternalStore } from 'react';

function subscribe(onChange: () => void) {
  document.addEventListener('visibilitychange', onChange);
  window.addEventListener('online', onChange);
  window.addEventListener('offline', onChange);
  return () => {
    document.removeEventListener('visibilitychange', onChange);
    window.removeEventListener('online', onChange);
    window.removeEventListener('offline', onChange);
  };
}

export function pageIsActive(): boolean {
  return !document.hidden && navigator.onLine;
}

/** Gate dashboard updates only. Playback and user-initiated actions have their own lifetimes. */
export function usePageActivity(): boolean {
  return useSyncExternalStore(subscribe, pageIsActive);
}
