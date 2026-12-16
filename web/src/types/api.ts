// Exact TypeScript models matching pc-api JSON contracts (verified against server/pcapi.py, watch.py, subsync.py, projector_remote.py, space.py, gdrive_offload.py)

export type SeerrStatus =
  | 'available'
  | 'partial'
  | 'grabbing'
  | 'requested'
  | 'pending'
  | 'declined'
  | 'deleted'
  | 'blocklisted'
  | 'failed'
  | 'none';

export interface WatchMediaBadges {
  resolution?: string | null;
  videoCodec?: string | null;
  hdr?: string | null;
  audioCodec?: string | null;
  sizeBytes?: number | null;
  sizeLabel?: string | null;
}

export interface WatchMediaSourceOption {
  id: string;
  name?: string;
  label?: string;
  container?: string | null;
  sizeBytes?: number | null;
  sizeLabel?: string | null;
  bitrate?: number | null;
  badges?: WatchMediaBadges | null;
}

export interface SeerrSeason {
  seasonNumber: number;
  name: string;
  episodeCount: number;
  status: SeerrStatus;
  airDate?: string | null;
  poster?: string | null;
  overview?: string | null;
}

export interface SeerrCastMember {
  id: number;
  name: string;
  character: string;
  profilePath?: string | null;
}

export interface SeerrRatings {
  tmdb?: { score: number; count: number } | null;
  rt?: {
    criticsScore?: number | null;
    criticsRating?: string | null;
    audienceScore?: number | null;
    audienceRating?: string | null;
    url?: string | null;
  } | null;
  imdb?: { score: number; count?: number | null; url?: string | null } | null;
}

export interface GDriveArchiveItem {
  relPath: string;
  kind: string;
  title: string;
  subtitle?: string | null;
  seasonNumber?: number | null;
  episodeCount?: number | null;
  sizeBytes: number;
  offloadedAt?: number | null;
}

export interface TransferJob {
  id: string;
  op: 'offload' | 'restore' | string;
  item_id: string;
  kind: string;
  title: string;
  subtitle?: string | null;
  rel_path: string;
  size_bytes: number;
  status: string;
  bytes_done: number;
  bytes_total: number;
  pct: number;
  speed_bps: number;
  eta_s?: number | null;
  error?: string | null;
  warnings?: string[];
  created_at: number;
  started_at?: number | null;
  finished_at?: number | null;
}

export interface GDriveArchiveInfo {
  archived: boolean;
  totalSizeBytes: number;
  items: GDriveArchiveItem[];
  activeJobs?: TransferJob[];
}

export interface SeerrItem {
  id: number;
  mediaType: 'movie' | 'tv' | 'collection' | string;
  title: string;
  year?: number | null;
  poster?: string | null;
  overview?: string;
  status: SeerrStatus;
  voteAverage?: number | null;
  voteCount?: number | null;
  backdrop?: string | null;
  logoUrl?: string | null;
  jellyfinItemId?: string | null;
  played?: boolean;
  mediaBadges?: WatchMediaBadges | null;
  tagline?: string | null;
  releaseDate?: string | null;
  runtime?: number | null;
  genres?: string[];
  certification?: string | null;
  numberOfSeasons?: number | null;
  numberOfEpisodes?: number | null;
  ratings?: SeerrRatings | null;
  cast?: SeerrCastMember[];
  recommendations?: SeerrItem[];
  seasons?: SeerrSeason[];
  resumePositionTicks?: number;
  resumeRuntimeTicks?: number;
  resumeJellyfinItemId?: string | null;
  resumeEpisodeLabel?: string | null;
  resumeSeasonNumber?: number | null;
  resumeEpisodeNumber?: number | null;
  inWatchlist?: boolean | null;
  gdriveArchive?: GDriveArchiveInfo | null;
  mediaSources?: WatchMediaSourceOption[];
}

export interface SeerrSearchResponse {
  results: SeerrItem[];
}

export interface SeerrRequestItem {
  id: number;
  tmdbId: number;
  mediaType: 'movie' | 'tv' | string;
  title: string;
  year?: number | null;
  poster?: string | null;
  status: SeerrStatus;
  requestStatus?: string | null;
  seasons?: number[];
  requestedBy?: string;
  createdAt?: string;
}

export interface SeerrRequestsResponse {
  requests: SeerrRequestItem[];
  filter?: string | null;
  total?: number | null;
  counts?: Record<string, number> | null;
}

export interface SeerrCreateRequestResponse {
  ok: boolean;
  id?: number | null;
  status?: number | null;
  error?: string | null;
}

// ---------------------------------------------------------------- Watch Home / Discover / Episodes

export interface WatchItem {
  id: number;
  mediaType: 'movie' | 'tv' | string;
  title: string;
  year?: number | null;
  overview?: string;
  poster?: string | null;
  backdrop?: string | null;
  logoUrl?: string | null;
  voteAverage?: number | null;
  status: SeerrStatus;
  jellyfinItemId?: string | null;
  played?: boolean;
  inWatchlist?: boolean;
  genres?: string[];
  positionTicks?: number;
  runtimeTicks?: number;
  resumeEpisodeLabel?: string | null;
  resumeJellyfinItemId?: string | null;
}

export interface WatchContinueItem {
  id: number;
  mediaType: 'movie' | 'tv' | string;
  title: string;
  year?: number | null;
  status: SeerrStatus;
  jellyfinItemId: string;
  seriesId?: string | null;
  episodeLabel?: string | null;
  episodeTitle?: string | null;
  seasonNumber?: number | null;
  episodeNumber?: number | null;
  progressPct: number;
  positionTicks: number;
  runtimeTicks: number;
  remainingMinutes?: number | null;
  isNextUp?: boolean;
  backdrop?: string | null;
  poster?: string | null;
}

export interface WatchDownloadItem {
  tmdbId: number;
  mediaType: string;
  title: string;
  year?: number | null;
  percent: number;
  status: string;
  eta?: string | null;
  etaSeconds?: number | null;
  sizeLeft: number;
  size: number;
  episodeLabel?: string | null;
  poster?: string | null;
  backdrop?: string | null;
  source?: string;
}

export interface WatchRail {
  id: string;
  title: string;
  category: string;
  mediaType?: string | null;
  genreId?: number | null;
  networkId?: number | null;
  items: WatchItem[];
}

export interface WatchHomeResponse {
  hero?: WatchItem | null;
  heroItems?: WatchItem[];
  continueWatching?: WatchContinueItem[];
  recentlyAdded?: WatchItem[];
  downloads?: WatchDownloadItem[];
  rails?: WatchRail[];
  watchlistIds?: string[];
  libraryCount?: number;
  ts?: number;
  degraded?: string[];
}

export interface WatchGenre {
  id: number;
  name: string;
}

export interface WatchDiscoverResponse {
  category: string;
  page: number;
  totalPages: number;
  totalResults: number;
  items: WatchItem[];
  genres?: WatchGenre[];
}

export interface WatchEpisode {
  episodeNumber: number;
  seasonNumber: number;
  name: string;
  overview?: string;
  airDate?: string | null;
  still?: string | null;
  runtimeMinutes?: number | null;
  voteAverage?: number | null;
  available: boolean;
  jellyfinItemId?: string | null;
  played?: boolean;
  progressPct?: number;
  positionTicks?: number;
  runtimeTicks?: number;
}

export interface WatchEpisodesResponse {
  tmdbId: number;
  seasonNumber: number;
  name?: string;
  overview?: string;
  seriesJellyfinId?: string | null;
  availableCount: number;
  totalCount: number;
  episodes: WatchEpisode[];
}

export interface WatchSurpriseResponse {
  item?: WatchItem | null;
  unwatchedCount?: number;
  totalMovies?: number;
}

export interface WatchWatchlistResponse {
  ok: boolean;
  inWatchlist: boolean;
  count: number;
  ids: string[];
}

// ---------------------------------------------------------------- Playback & Subtitles

export interface WatchQualityOption {
  id: string;
  label: string;
  maxBitrate: number;
  maxWidth?: number | null;
  streamUrl: string;
  isHls: boolean;
}

export interface WatchAudioTrack {
  index: number;
  language: string;
  displayTitle: string;
  codec: string;
  channels?: number | null;
  isDefault: boolean;
}

export interface WatchSubtitleTrack {
  index: number;
  language: string;
  displayTitle: string;
  codec: string;
  isExternal: boolean;
  isDefault: boolean;
  isForced: boolean;
  deliveryUrl: string;
}

export interface WatchChapter {
  name: string;
  startPositionTicks: number;
  imageUrl?: string | null;
}

export interface WatchMediaSegment {
  type: string;
  startTicks: number;
  endTicks: number;
}

export interface WatchNextEpisode {
  jellyfinItemId: string;
  title: string;
  seasonNumber?: number | null;
  episodeNumber?: number | null;
  stillUrl?: string | null;
}

export interface WatchPlaybackInfoResponse {
  jellyfinItemId: string;
  mediaSourceId: string;
  mediaSources?: WatchMediaSourceOption[];
  playSessionId: string;
  title: string;
  subtitle?: string | null;
  mediaType: string;
  tmdbId?: number | null;
  seriesId?: string | null;
  seasonNumber?: number | null;
  episodeNumber?: number | null;
  backdropUrl?: string | null;
  posterUrl?: string | null;
  runtimeTicks: number;
  resumePositionTicks: number;
  hlsUrl: string;
  directStreamUrl: string;
  recommendedQualityId: string;
  qualityOptions: WatchQualityOption[];
  audioTracks: WatchAudioTrack[];
  subtitleTracks: WatchSubtitleTrack[];
  subtitleOffsetSeconds: number;
  chapters?: WatchChapter[];
  nextEpisode?: WatchNextEpisode | null;
  segments?: WatchMediaSegment[];
}

export interface WatchRemoteSubtitle {
  id: string;
  name: string;
  format: string;
  language: string;
  downloadCount?: number | null;
  communityRating?: number | null;
  isHashMatch?: boolean;
  isHearingImpaired?: boolean | null;
  providerName?: string;
}

export interface WatchSubtitleSearchResponse {
  jellyfinItemId: string;
  language: string;
  mediaFileName?: string | null;
  results: WatchRemoteSubtitle[];
}

export interface WatchSubtitleDownloadResponse {
  ok: boolean;
  jellyfinItemId: string;
  subtitleId: string;
  addedTrackIndex?: number | null;
  subtitleTracks: WatchSubtitleTrack[];
}

export interface WatchSubtitleCue {
  index: number;
  startMs: number;
  endMs: number;
  text: string;
}

export interface WatchSubtitleCuesResponse {
  ok: boolean;
  itemId: string;
  subtitleIndex: number;
  positionMs: number;
  windowMs: number;
  isExternal: boolean;
  canWrite: boolean;
  canAutoSync?: boolean;
  canShiftFile?: boolean;
  hasBackup: boolean;
  cues: WatchSubtitleCue[];
  error?: string | null;
}

export interface WatchSubtitleAutoSyncResponse {
  ok: boolean;
  itemId: string;
  subtitleIndex: number;
  offsetMs: number;
  offsetSeconds: number;
  framerateScale?: number | null;
  score?: number | null;
  hasBackup: boolean;
  subtitleTracks?: WatchSubtitleTrack[];
  tvReloaded?: boolean;
  tvSubtitleTracks?: TvSubtitleTrack[];
  error?: string | null;
}

export interface WatchSubtitleShiftResponse {
  ok: boolean;
  itemId: string;
  subtitleIndex: number;
  offsetMs: number;
  cuesShifted: number;
  hasBackup: boolean;
  subtitleTracks?: WatchSubtitleTrack[];
  tvReloaded?: boolean;
  tvSubtitleTracks?: TvSubtitleTrack[];
  error?: string | null;
}

export interface WatchSubtitleRestoreResponse {
  ok: boolean;
  itemId: string;
  subtitleIndex: number;
  restored: boolean;
  hasBackup: boolean;
  subtitleTracks?: WatchSubtitleTrack[];
  tvReloaded?: boolean;
  tvSubtitleTracks?: TvSubtitleTrack[];
  error?: string | null;
}

// ---------------------------------------------------------------- SyncPlay

export interface SyncPlayOpenGroup {
  groupId: string;
  groupName: string;
  state: string;
  participants: string[];
  lastUpdatedAt?: string;
  nowPlayingItemId?: string | null;
  nowPlayingSeriesId?: string | null;
  nowPlayingTitle?: string | null;
  nowPlayingEpisodeLabel?: string | null;
  nowPlayingMediaType?: string | null;
  nowPlayingPositionTicks?: number | null;
}

export interface SyncPlayGroupsResponse {
  groups: SyncPlayOpenGroup[];
}

export interface SyncPlaySessionBootstrapResponse {
  jellyfinUrl: string;
  accessToken: string;
  userId: string;
  userName: string;
  deviceId: string;
  deviceName: string;
}

// ---------------------------------------------------------------- Projector / TV Remote

export interface TvNowPlaying {
  itemId: string;
  name: string;
  type: string;
  seriesId?: string | null;
  seriesName?: string | null;
  seasonName?: string | null;
  seasonNumber?: number | null;
  episodeNumber?: number | null;
  year?: number | null;
  tmdbId?: number | null;
  fileName?: string | null;
  posterUrl?: string | null;
  backdropUrl?: string | null;
}

export interface TvAudioTrack {
  index: number;
  displayTitle: string;
  language?: string | null;
  codec?: string | null;
  channels?: number | null;
  isDefault?: boolean;
}

export interface TvSubtitleTrack {
  index: number;
  displayTitle: string;
  language?: string | null;
  codec?: string | null;
  isExternal?: boolean;
  isDefault?: boolean;
}

export interface TvDeviceInfo {
  sessionId: string;
  deviceName: string;
  client?: string | null;
  userName?: string | null;
  isTv?: boolean;
  isPlaying?: boolean;
  nowPlayingTitle?: string | null;
}

export interface TvSessionResponse {
  connected: boolean;
  sessionId?: string | null;
  deviceName: string;
  client?: string | null;
  appVersion?: string | null;
  isPlaying: boolean;
  isPaused: boolean;
  isMuted: boolean;
  volumeLevel?: number | null;
  playbackRate?: number | null;
  positionTicks: number;
  runTimeTicks: number;
  positionSeconds: number;
  durationSeconds: number;
  canSeek: boolean;
  audioStreamIndex?: number | null;
  subtitleStreamIndex?: number | null;
  subtitleOffsetSeconds: number;
  nowPlaying?: TvNowPlaying | null;
  audioTracks: TvAudioTrack[];
  subtitleTracks: TvSubtitleTrack[];
  segments?: WatchMediaSegment[];
  chapters?: WatchChapter[];
  supportedCommands?: string[];
}

export interface TvDevicesResponse {
  ok: boolean;
  devices: TvDeviceInfo[];
  defaultDevice?: string | null;
}

export interface TvCommandRequest {
  sessionId?: string | null;
  deviceName?: string | null;
  command: string;
  seekPositionTicks?: number;
  positionSeconds?: number;
  deltaSeconds?: number;
  index?: number;
  volume?: number;
  playbackRate?: number;
  reload?: boolean;
}

export interface TvSubtitleOffsetResponse {
  ok: boolean;
  offsetSeconds: number;
  subtitleStreamIndex?: number | null;
  shiftedPath?: string | null;
  subtitleTracks?: TvSubtitleTrack[];
  error?: string | null;
}

export interface PlayOnTvRequest {
  mediaUrl?: string;
  tmdbId?: number;
  mediaType?: 'movie' | 'tv' | 'episode';
  title?: string;
  jellyfinItemId?: string;
  startPositionTicks?: number;
  sessionId?: string;
  deviceName?: string;
  autoWake?: boolean;
  startSyncPlay?: boolean;
  syncPlayGroupId?: string;
  syncPlayGroupName?: string;
}

export interface PlayOnTvResponse {
  ok: boolean;
  device?: string | null;
  sessionId?: string | null;
  action?: string | null;
  itemId?: string | null;
  wokeProjector?: boolean;
  error?: string | null;
}

export interface ProjectorPowerResponse {
  ok: boolean;
  state: 'on' | 'asleep' | 'off' | string;
  ip?: string | null;
  mac?: string | null;
  name?: string | null;
  adbReachable?: boolean;
  action?: string | null;
  wolSent?: boolean | null;
  error?: string | null;
}

export interface ProjectorRemoteStatusResponse {
  ok: boolean;
  available: boolean;
  paired: boolean;
  connected: boolean;
  ip?: string | null;
  currentApp?: string | null;
  currentAppLabel?: string | null;
  volume?: number | null;
  maxVolume?: number | null;
  muted?: boolean | null;
  isOn?: boolean | null;
  pairingActive: boolean;
  adbFallbackAvailable?: boolean;
  imeActive: boolean;
  imeText?: string | null;
  imeHint?: string | null;
  imeCounter?: number | null;
  error?: string | null;
}

// ---------------------------------------------------------------- Space (HDD + Google Drive)

export interface SpaceHdd {
  mount: string;
  mounted: boolean;
  total_bytes?: number | null;
  used_bytes?: number | null;
  free_bytes?: number | null;
  pending_bytes: number;
  pending_count: number;
  pending_unknown?: number;
  predicted_free_bytes?: number | null;
  threshold_bytes: number;
}

export interface SpaceCandidate {
  id: string;
  kind: 'movie' | 'season' | string;
  rel_path?: string | null;
  radarr_id?: number | null;
  series_id?: number | null;
  season_number?: number | null;
  title: string;
  subtitle?: string | null;
  year?: number | null;
  episode_count?: number | null;
  size_bytes: number;
  watched?: boolean | null;
  watched_count?: number;
  total_users?: number;
  warn_unwatched?: boolean;
  monitored?: boolean;
  tmdb_id?: number | null;
  poster?: string | null;
  poster_url?: string | null;
  poster_path?: string | null;
}

export interface SpaceResponse {
  hdd: SpaceHdd;
  candidates: SpaceCandidate[];
  scope?: string;
  errors?: Record<string, string>;
  ts?: number;
}

export interface DriveQuota {
  total_bytes?: number | null;
  used_bytes?: number | null;
  free_bytes?: number | null;
  trashed_bytes?: number | null;
}

export interface DriveItem {
  id: string;
  kind: 'movie' | 'season' | string;
  rel_path: string;
  title: string;
  subtitle?: string | null;
  year?: number | null;
  episode_count?: number | null;
  size_bytes: number;
  radarr_id?: number | null;
  series_id?: number | null;
  season_number?: number | null;
  tmdb_id?: number | null;
  offloaded_at?: number | null;
  poster?: string | null;
  poster_url?: string | null;
  poster_path?: string | null;
}

export interface DriveStatusResponse {
  configured: boolean;
  mounted: boolean;
  mount_point?: string;
  quota?: DriveQuota | null;
  items: DriveItem[];
  jobs: TransferJob[];
  errors?: Record<string, string>;
  ts?: number;
}

export interface SpaceJobEnqueueResponse {
  ok: boolean;
  jobs: TransferJob[];
  errors?: { id: string; error: string }[];
  error?: string;
}

export interface AuthCapabilities {
  admin: boolean;
  jobs: boolean;
  jobsAllProfiles: boolean;
  watch: boolean;
  seerr: boolean;
  downloadsRead: boolean;
  downloadsWrite: boolean;
  tvRemote: boolean;
  chat: boolean;
  system: boolean;
  root: boolean;
  space: boolean;
  cams: boolean;
  agent: boolean;
  vpn: boolean;
  keyring: boolean;
  echo: boolean;
  scenes: boolean;
  notifications: boolean;
  usersManage: boolean;
}

export interface WhoAmIResponse {
  login?: string | null;
  name?: string | null;
  auth?: string | null;
  proxied?: boolean;
  user_id?: string;
  username?: string;
  display_name?: string;
  role?: 'admin' | 'member' | string;
  job_profile?: string;
  jellyfin_user?: string;
  capabilities?: Partial<AuthCapabilities>;
}

export interface AuthUserSummary {
  user_id: string;
  username: string;
  display_name: string;
  role: 'admin' | 'member' | string;
  job_profile: string;
  jellyfin_user: string;
}

export interface AuthLoginResponse {
  ok: boolean;
  token: string;
  session_id?: string;
  expires_at?: number;
  user: AuthUserSummary;
  capabilities: AuthCapabilities;
}

export interface InviteInfoResponse {
  valid: boolean;
  username?: string;
  display_name?: string;
  expires_at?: number;
  reason?: string;
  error?: string;
}
