/**
 * Zero-reload WebVTT & SRT parser + offset-aware active cue matcher.
 * Renders cues cleanly synced to `videoTimeMs - offsetMs` so switching tracks
 * or adjusting subtitle offset has 0ms rebuffer and zero video reload.
 */

export interface ParsedCue {
  index: number;
  startMs: number;
  endMs: number;
  lines: string[];
  plainText: string;
  /** Prefix maximum of `endMs` across cues `0..i` after sorting by `startMs` (exact backward-scan bound). */
  maxEndMsUpTo?: number;
}

const TIMING_RE =
  /^(?:(\d{1,3}):)?(\d{2}):(\d{2})[.,](\d{1,3})\s*-->\s*(?:(\d{1,3}):)?(\d{2}):(\d{2})[.,](\d{1,3})/;
const NON_CUE_HEADER_RE = /^(?:WEBVTT|NOTE|STYLE|REGION)(?:\s|$)/i;

function toMs(h: string | undefined, m: string, s: string, ms: string): number {
  const hours = h ? parseInt(h, 10) : 0;
  const mins = parseInt(m, 10);
  const secs = parseInt(s, 10);
  const millis = parseInt(ms.padEnd(3, '0').slice(0, 3), 10);
  return ((hours * 3600 + mins * 60 + secs) * 1000) + millis;
}

function decodeHtmlEntities(input: string): string {
  return input
    .replace(/&amp;/g, '&')
    .replace(/&lt;/g, '<')
    .replace(/&gt;/g, '>')
    .replace(/&quot;/g, '"')
    .replace(/&#39;/g, "'")
    .replace(/&nbsp;/g, ' ');
}

function cleanCueLine(raw: string): string {
  // Strip ASS override tags {\...} and WebVTT/HTML tags <...> while keeping readable text
  const stripped = raw
    .replace(/\{\\[^}]*\}/g, '')
    .replace(/<[^>]+>/g, '');
  return decodeHtmlEntities(stripped).trim();
}

export function parseVttOrSrt(rawText: string): ParsedCue[] {
  if (!rawText || !rawText.trim()) return [];
  const normalized = rawText
    .replace(/^\uFEFF/, '')
    .replace(/\r\n/g, '\n')
    .replace(/\r/g, '\n');

  const blocks = normalized.split(/\n[ \t]*\n+/);
  const cues: ParsedCue[] = [];
  let idx = 1;

  for (const rawBlock of blocks) {
    const block = rawBlock.trim();
    if (!block) continue;
    const lines = block.split('\n');
    if (NON_CUE_HEADER_RE.test(lines[0].trim())) {
      continue;
    }

    let timingLineIdx = -1;
    let match: RegExpMatchArray | null = null;
    for (let i = 0; i < Math.min(lines.length, 3); i++) {
      const m = lines[i].trim().match(TIMING_RE);
      if (m) {
        timingLineIdx = i;
        match = m;
        break;
      }
    }
    if (!match || timingLineIdx < 0) continue;

    const startMs = toMs(match[1], match[2], match[3], match[4]);
    const endMs = toMs(match[5], match[6], match[7], match[8]);
    if (endMs <= startMs) continue;

    const textLines = lines
      .slice(timingLineIdx + 1)
      .map(cleanCueLine)
      .filter((l) => l.length > 0);
    if (textLines.length === 0) continue;

    cues.push({
      index: idx++,
      startMs,
      endMs,
      lines: textLines,
      plainText: textLines.join(' '),
    });
  }

  cues.sort((a, b) => a.startMs - b.startMs || a.index - b.index);
  let runningMaxEnd = 0;
  for (let i = 0; i < cues.length; i++) {
    if (cues[i].endMs > runningMaxEnd) {
      runningMaxEnd = cues[i].endMs;
    }
    cues[i].maxEndMsUpTo = runningMaxEnd;
  }
  return cues;
}

/**
 * Find all cues active at `videoCurrentTimeMs` given a signed `offsetMs`.
 *
 * Sign convention matches `server/subsync.py` & Android WatchPlayer:
 * positive `offsetMs` shifts subtitles LATER (`cueStart + offsetMs`),
 * so we look up `lookupMs = videoCurrentTimeMs - offsetMs`.
 */
export function findActiveCues(
  cues: ParsedCue[],
  videoCurrentTimeMs: number,
  offsetMs: number,
): ParsedCue[] {
  if (cues.length === 0) return [];
  const lookupMs = videoCurrentTimeMs - offsetMs;
  if (lookupMs < 0) return [];

  // Binary search for the rightmost cue with startMs <= lookupMs
  let lo = 0;
  let hi = cues.length - 1;
  let rightIdx = -1;
  while (lo <= hi) {
    const mid = (lo + hi) >>> 1;
    if (cues[mid].startMs <= lookupMs) {
      rightIdx = mid;
      lo = mid + 1;
    } else {
      hi = mid - 1;
    }
  }
  if (rightIdx < 0) return [];

  // Exact backward scan using prefix maxEndMsUpTo so long/overlapping cues are never dropped
  const activeReversed: ParsedCue[] = [];
  for (let i = rightIdx; i >= 0; i--) {
    const c = cues[i];
    if (c.maxEndMsUpTo !== undefined && c.maxEndMsUpTo <= lookupMs) {
      break;
    }
    if (lookupMs >= c.startMs && lookupMs < c.endMs) {
      activeReversed.push(c);
    }
  }
  activeReversed.reverse();
  return activeReversed;
}
