import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { api, connectSse } from '../lib/api';
import { isJobActive } from '../lib/format';
import type {
  DriveItem,
  DriveStatusResponse,
  SpaceCandidate,
  SpaceResponse,
  TransferJob,
} from '../types/api';

export interface SpaceState {
  localSpace: SpaceResponse | null;
  drive: DriveStatusResponse | null;
  jobs: TransferJob[];
  loading: boolean;
  busyAction: boolean;
  error: string | null;
  toast: string | null;
  refresh: (forceDriveRefresh?: boolean) => Promise<void>;
  findLocalForItem: (tmdbId: number, mediaType: string) => SpaceCandidate[];
  findDriveForItem: (tmdbId: number, mediaType: string) => DriveItem[];
  findActiveJobForCandidates: (
    candidates: SpaceCandidate[],
    driveItems: DriveItem[],
  ) => TransferJob | null;
  offloadItems: (items: SpaceCandidate[]) => Promise<boolean>;
  restoreRelPaths: (relPaths: string[]) => Promise<boolean>;
  freeItems: (items: SpaceCandidate[]) => Promise<boolean>;
  deleteDriveRelPaths: (relPaths: string[]) => Promise<boolean>;
  cancelJob: (jobId: string) => Promise<void>;
  clearToast: () => void;
}

export function useSpace(enabled: boolean): SpaceState {
  const [localSpace, setLocalSpace] = useState<SpaceResponse | null>(null);
  const [drive, setDrive] = useState<DriveStatusResponse | null>(null);
  const [jobs, setJobs] = useState<TransferJob[]>([]);
  const [loading, setLoading] = useState(false);
  const [busyAction, setBusyAction] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [toast, setToast] = useState<string | null>(null);
  const prevActiveCountRef = useRef(0);

  const requestRef = useRef<AbortController | null>(null);
  const jobsVersion = useRef(0);

  const showToast = useCallback((msg: string) => setToast(msg), []);
  useEffect(() => {
    if (!toast) return;
    const timer = window.setTimeout(() => setToast(null), 4500);
    return () => window.clearTimeout(timer);
  }, [toast]);

  const refresh = useCallback(
    async (forceDriveRefresh = false) => {
      if (!enabled) return;
      requestRef.current?.abort();
      const request = new AbortController();
      requestRef.current = request;
      const { signal } = request;
      const version = jobsVersion.current;
      setLoading(true);
      setError(null);
      // Publish either source as soon as it arrives, retaining the other snapshot on failure.
      const results = await Promise.allSettled([
        api.getSpace('all', signal).then((local) => {
          if (!signal.aborted) setLocalSpace(local);
        }),
        api.getSpaceDrive(forceDriveRefresh, signal).then((next) => {
          if (signal.aborted) return;
          setDrive(next);
          if (version === jobsVersion.current && Array.isArray(next.jobs)) setJobs(next.jobs);
        }),
      ]);
      if (signal.aborted) return;
      const errors = results.flatMap((result, i) =>
        result.status === 'rejected'
          ? [`${i === 0 ? 'Local storage' : 'Google Drive'} · ${result.reason?.message || 'Unavailable'}`]
          : [],
      );
      setError(errors.join(' · ') || null);
      setLoading(false);
    },
    [enabled],
  );

  // Initial load + live SSE stream for transfer jobs
  useEffect(() => {
    if (!enabled) return;
    void refresh(false);

    const disconnect = connectSse('/pc/api/space/jobs/stream', {
      onEvent: (ev, data) => {
        if (ev !== 'snapshot' && ev !== 'jobs') return;
        try {
          const parsed = JSON.parse(data) as { jobs?: TransferJob[] };
          if (Array.isArray(parsed.jobs)) {
            jobsVersion.current++;
            setJobs(parsed.jobs);
            const activeNow = parsed.jobs.filter((j) => isJobActive(j.status)).length;
            if (prevActiveCountRef.current > 0 && activeNow < prevActiveCountRef.current) {
              // A transfer finished — refresh HDD & Drive lists cleanly
              void refresh(true);
            }
            prevActiveCountRef.current = activeNow;
          }
        } catch {
          // ignore malformed payload
        }
      },
    });
    return () => {
      requestRef.current?.abort();
      setLoading(false);
      disconnect();
    };
  }, [enabled, refresh]);

  const findLocalForItem = useCallback(
    (tmdbId: number, mediaType: string): SpaceCandidate[] => {
      if (!tmdbId || !localSpace?.candidates?.length) return [];
      const wantMovie = mediaType !== 'tv';
      return localSpace.candidates.filter(
        (c) => c.tmdb_id === tmdbId && (wantMovie ? c.kind === 'movie' : c.kind === 'season'),
      );
    },
    [localSpace?.candidates],
  );

  const findDriveForItem = useCallback(
    (tmdbId: number, mediaType: string): DriveItem[] => {
      if (!tmdbId || !drive?.items?.length) return [];
      const wantMovie = mediaType !== 'tv';
      return drive.items.filter(
        (d) => d.tmdb_id === tmdbId && (wantMovie ? d.kind === 'movie' : d.kind === 'season'),
      );
    },
    [drive?.items],
  );

  const activeJobs = useMemo(() => jobs.filter((j) => isJobActive(j.status)), [jobs]);

  const findActiveJobForCandidates = useCallback(
    (candidates: SpaceCandidate[], driveItems: DriveItem[]): TransferJob | null => {
      if (activeJobs.length === 0) return null;
      const ids = new Set(candidates.map((c) => c.id));
      const relPaths = new Set<string>([
        ...candidates.map((c) => c.rel_path || '').filter(Boolean),
        ...driveItems.map((d) => d.rel_path).filter(Boolean),
      ]);
      return (
        activeJobs.find(
          (j) => (j.item_id && ids.has(j.item_id)) || (j.rel_path && relPaths.has(j.rel_path)),
        ) || null
      );
    },
    [activeJobs],
  );

  const offloadItems = useCallback(
    async (items: SpaceCandidate[]): Promise<boolean> => {
      if (items.length === 0) return false;
      setBusyAction(true);
      setError(null);
      try {
        const res = await api.offloadSpaceItems(items);
        if (!res.ok && res.error) {
          setError(res.error);
          return false;
        }
        if (res.jobs?.length) {
          jobsVersion.current++;
          setJobs((prev) => {
            const byId = new Map(prev.map((j) => [j.id, j]));
            res.jobs.forEach((j) => byId.set(j.id, j));
            return Array.from(byId.values());
          });
        }
        const label = items.length === 1 ? items[0].title : `${items.length} items`;
        showToast(`Offloading ${label} to Google Drive`);
        return true;
      } catch (err) {
        setError(err instanceof Error ? err.message : 'Offload failed');
        return false;
      } finally {
        setBusyAction(false);
      }
    },
    [showToast],
  );

  const restoreRelPaths = useCallback(
    async (relPaths: string[]): Promise<boolean> => {
      const cleaned = relPaths.map((p) => p.trim()).filter(Boolean);
      if (cleaned.length === 0) return false;
      setBusyAction(true);
      setError(null);
      try {
        const res = await api.restoreDriveItems(cleaned);
        if (!res.ok && res.error) {
          setError(res.error);
          return false;
        }
        if (res.jobs?.length) {
          jobsVersion.current++;
          setJobs((prev) => {
            const byId = new Map(prev.map((j) => [j.id, j]));
            res.jobs.forEach((j) => byId.set(j.id, j));
            return Array.from(byId.values());
          });
        }
        showToast(
          cleaned.length === 1
            ? 'Restoring item to Local HDD'
            : `Restoring ${cleaned.length} items to Local HDD`,
        );
        return true;
      } catch (err) {
        setError(err instanceof Error ? err.message : 'Restore failed');
        return false;
      } finally {
        setBusyAction(false);
      }
    },
    [showToast],
  );

  const freeItems = useCallback(
    async (items: SpaceCandidate[]): Promise<boolean> => {
      if (items.length === 0) return false;
      setBusyAction(true);
      setError(null);
      try {
        const res = await api.freeSpaceItems(items);
        if (!res.ok && res.error) {
          setError(res.error);
          return false;
        }
        showToast(`Deleted ${items.length === 1 ? items[0].title : `${items.length} items`} from Local HDD`);
        await refresh(false);
        return true;
      } catch (err) {
        setError(err instanceof Error ? err.message : 'Delete failed');
        return false;
      } finally {
        setBusyAction(false);
      }
    },
    [refresh, showToast],
  );

  const deleteDriveRelPaths = useCallback(
    async (relPaths: string[]): Promise<boolean> => {
      const cleaned = relPaths.map((p) => p.trim()).filter(Boolean);
      if (cleaned.length === 0) return false;
      setBusyAction(true);
      setError(null);
      try {
        const res = await api.deleteDriveItems(cleaned);
        if (!res.ok && res.error) {
          setError(res.error);
          return false;
        }
        showToast('Removed from Google Drive');
        await refresh(true);
        return true;
      } catch (err) {
        setError(err instanceof Error ? err.message : 'Drive delete failed');
        return false;
      } finally {
        setBusyAction(false);
      }
    },
    [refresh, showToast],
  );

  const cancelJob = useCallback(
    async (jobId: string) => {
      try {
        await api.cancelSpaceJob(jobId);
        showToast('Transfer cancelled');
      } catch (err) {
        setError(err instanceof Error ? err.message : 'Cancel failed');
      }
    },
    [showToast],
  );

  return {
    localSpace,
    drive,
    jobs,
    loading,
    busyAction,
    error,
    toast,
    refresh,
    findLocalForItem,
    findDriveForItem,
    findActiveJobForCandidates,
    offloadItems,
    restoreRelPaths,
    freeItems,
    deleteDriveRelPaths,
    cancelJob,
    clearToast: () => setToast(null),
  };
}
