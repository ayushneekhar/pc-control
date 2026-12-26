import React, { useEffect, useState } from 'react';
import { authHeaders, getStoredToken } from '../lib/api';

const blobUrlCache = new Map<string, string>();
const inFlightCache = new Map<string, Promise<string | null>>();

const pendingImages = new Set<AbortController>();

export function clearAuthImageCache() {
  for (const request of pendingImages) request.abort();
  pendingImages.clear();
  inFlightCache.clear();
  for (const url of blobUrlCache.values()) URL.revokeObjectURL(url);
  blobUrlCache.clear();
}

function needsBearerFetch(url: string): boolean {
  return Boolean(getStoredToken()) && url.startsWith('/pc/api/');
}

async function loadAuthenticatedBlob(url: string): Promise<string | null> {
  const existing = blobUrlCache.get(url);
  if (existing) return existing;

  const inflight = inFlightCache.get(url);
  if (inflight) return inflight;

  const request = new AbortController();
  pendingImages.add(request);
  const p = (async () => {
    try {
      const res = await fetch(url, {
        signal: request.signal,
        headers: authHeaders(),
        credentials: 'same-origin',
      });
      if (!res.ok) return null;
      const blob = await res.blob();
      if (request.signal.aborted) return null;
      const objUrl = URL.createObjectURL(blob);
      // Keep cache bounded
      if (blobUrlCache.size >= 300) {
        const firstKey = blobUrlCache.keys().next().value;
        if (firstKey) {
          const old = blobUrlCache.get(firstKey);
          if (old) URL.revokeObjectURL(old);
          blobUrlCache.delete(firstKey);
        }
      }
      blobUrlCache.set(url, objUrl);
      return objUrl;
    } catch {
      return null;
    } finally {
      pendingImages.delete(request);
      if (!request.signal.aborted) inFlightCache.delete(url);
    }
  })();

  inFlightCache.set(url, p);
  return p;
}

interface AuthImageProps extends Omit<React.ImgHTMLAttributes<HTMLImageElement>, 'src'> {
  src?: string | null;
  fallback?: React.ReactNode;
}

export const AuthImage: React.FC<AuthImageProps> = ({ src, alt, fallback, ...rest }) => {
  const cleanSrc = (src || '').trim();
  const [resolvedSrc, setResolvedSrc] = useState<string | null>(() => {
    if (!cleanSrc) return null;
    if (needsBearerFetch(cleanSrc)) {
      return blobUrlCache.get(cleanSrc) || null;
    }
    return cleanSrc;
  });
  const [failed, setFailed] = useState(false);

  useEffect(() => {
    setFailed(false);
    if (!cleanSrc) {
      setResolvedSrc(null);
      return;
    }
    if (!needsBearerFetch(cleanSrc)) {
      setResolvedSrc(cleanSrc);
      return;
    }
    const cached = blobUrlCache.get(cleanSrc);
    if (cached) {
      setResolvedSrc(cached);
      return;
    }
    setResolvedSrc(null);
    let cancelled = false;
    void loadAuthenticatedBlob(cleanSrc).then((url) => {
      if (!cancelled) {
        if (url) setResolvedSrc(url);
        else setFailed(true);
      }
    });
    return () => {
      cancelled = true;
    };
  }, [cleanSrc]);

  if (!cleanSrc || failed || !resolvedSrc) {
    return <>{fallback ?? null}</>;
  }

  return (
    <img
      src={resolvedSrc}
      alt={alt || ''}
      loading="lazy"
      onError={() => setFailed(true)}
      {...rest}
    />
  );
};
