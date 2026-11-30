/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright Fasti BPM contributors
 */
/**
 * Preferences are kept in the local storage of the browser. Storage may be
 * unavailable (private mode, blocked site data): reading falls back to the
 * default and writing is skipped.
 *
 * Once a user is logged in, the preferences also follow the user across
 * browsers: they are loaded from the server (per user and engine) and every
 * change is sent back. The local storage stays the working copy, so the
 * preferences keep working when the server cannot be reached.
 *
 * Each upload names the server version it builds on (`If-Match`). If another
 * browser stored a newer one meanwhile, the server refuses (412): the newer copy
 * is loaded, the keys changed here are put on top of it, and the result is sent.
 */
import { isApiError } from '../api/http';

const PREFIX = 'fasti.next.';
/**
 * The user whose preferences this browser holds, outside the synchronized
 * keys. Only the preferences of that user (or of nobody yet) are sent to the
 * server, so a shared browser never hands one user's choices to another.
 */
const OWNER_KEY = 'fasti.next-owner';
/** changes made within this time are sent together */
const UPLOAD_DELAY = 2500;
/** after a failed upload */
const RETRY_DELAY = 30_000;
/** how long a new connection waits for an upload of the one before, which may hang */
const PREVIOUS_UPLOAD_WAIT = 5000;

/** What the server keeps at most (see `UserPreferencesResource`); a larger document is refused. */
export const MAX_DOCUMENT_BYTES = 32 * 1024;
export const MAX_DOCUMENT_KEYS = 64;
/** Saved views (and saved searches) per list, so that the document stays below the limits. */
export const MAX_SAVED_VIEWS = 20;

/**
 * Keys of earlier versions that lay in the namespace of the per-user Tasklist
 * entries (`tasklist.<user>`): they were neither synchronized nor cleared for
 * the next user of the browser. Old name → new name.
 */
const RENAMED: Readonly<Record<string, string>> = {
  'tasklist.processFields': 'tasks.processFields',
  'tasklist.notify': 'tasks.notify',
};

export type PreferenceDocument = Record<string, unknown>;

export interface PreferenceRemote {
  load: () => Promise<PreferenceDocument>;
  /** the document with its version (`ETag`); used instead of `load` where given */
  loadVersioned?: () => Promise<{ document: PreferenceDocument; version: string | null }>;
  /**
   * `keepalive` lets the request outlive the page, for the last changes when it is closed;
   * `version` stores only over that version. Answers the version stored, if known.
   */
  save: (
    document: PreferenceDocument,
    options?: { keepalive?: boolean; version?: string | null },
  ) => Promise<string | null | void>;
}

/** Attempts to merge with a newer server copy before an upload is given up until later. */
const MAX_MERGES = 3;

let remote: PreferenceRemote | null = null;
let remoteUser: string | null = null;
let remoteOwner: string | null = null;
/** counts connections, so an answer for an earlier one is ignored */
let connection = 0;
let uploadTimer: number | undefined;
/** changes that were not sent yet */
let dirty = false;
/** the upload under way: there is never more than one */
let inFlight: Promise<void> | null = null;
/** a change arrived while an upload was under way: the latest state is sent after it */
let again = false;
/** an upload of a connection that ended meanwhile, still under way */
let previousUpload: Promise<void> | null = null;
/** keys of earlier versions (old name, new name) kept until an upload with their values was stored */
let legacyAwaitingUpload: [string, string][] = [];
/** the server copy the local one was last in line with, and its version */
let serverBase: PreferenceDocument | null = null;
let serverVersion: string | null = null;
/** while the server copy of this user loads: keys changed meanwhile are kept over it */
let loadingUser: string | null = null;
const changedWhileLoading = new Set<string>();
let rejectionReported = false;
/** the server refused before anyone listened: told to the first listener */
let rejectionPending = false;
let exitListening = false;
const replacedListeners = new Set<() => void>();
const rejectedListeners = new Set<() => void>();

export function readPreference<T>(key: string, fallback: T): T {
  try {
    const raw = window.localStorage.getItem(PREFIX + key);
    return raw === null ? fallback : (JSON.parse(raw) as T);
  } catch {
    return fallback;
  }
}

export function writePreference(key: string, value: unknown): void {
  try {
    window.localStorage.setItem(PREFIX + key, JSON.stringify(value));
  } catch {
    // not stored
  }
  if (remote && isSynced(key, remoteUser)) {
    dirty = true;
    scheduleUpload();
  } else if (!remote && loadingUser !== null && isSynced(key, loadingUser)) {
    changedWhileLoading.add(key);
  }
}

/** The values of `local` whose keys changed since `base`, put on top of `server` (removed keys removed). */
export function mergeByKey(
  base: PreferenceDocument,
  local: PreferenceDocument,
  server: PreferenceDocument,
): PreferenceDocument {
  const changed = new Set(
    [...Object.keys(base), ...Object.keys(local)].filter(
      (key) => JSON.stringify(local[key]) !== JSON.stringify(base[key]),
    ),
  );
  // the server copy without the keys changed here, then the values they have here
  const merged: PreferenceDocument = Object.fromEntries(Object.entries(server).filter(([key]) => !changed.has(key)));
  for (const key of changed) {
    if (key in local) merged[key] = local[key];
  }
  return merged;
}

/**
 * Whether a key belongs to the document of the user: the Tasklist keeps one
 * entry per user (`tasklist.<user>`), only the own one is shared.
 */
function isSynced(key: string, userId: string | null): boolean {
  return !key.startsWith('tasklist.') || key === `tasklist.${userId}`;
}

function localKeys(): string[] {
  const keys: string[] = [];
  try {
    for (let i = 0; i < window.localStorage.length; i++) {
      const key = window.localStorage.key(i);
      if (key?.startsWith(PREFIX)) {
        keys.push(key.substring(PREFIX.length));
      }
    }
  } catch {
    // no storage
  }
  return keys;
}

/** The preferences of the user kept in this browser. */
export function localDocument(userId: string | null = remoteUser): PreferenceDocument {
  const document: PreferenceDocument = {};
  for (const key of localKeys()) {
    if (isSynced(key, userId)) {
      const value = readPreference<unknown>(key, undefined);
      if (value !== undefined) {
        document[key] = value;
      }
    }
  }
  return document;
}

/** Whether the server accepts the document; a larger one is refused as a whole. */
function fits(document: PreferenceDocument): boolean {
  return (
    Object.keys(document).length <= MAX_DOCUMENT_KEYS &&
    new TextEncoder().encode(JSON.stringify(document)).length <= MAX_DOCUMENT_BYTES
  );
}

function scheduleUpload(): void {
  window.clearTimeout(uploadTimer);
  uploadTimer = window.setTimeout(() => void flushPreferences(), UPLOAD_DELAY);
}

/** Tells the listeners, once per login, that the server refuses the preferences. */
function reportRejected(): void {
  if (rejectionReported) return;
  rejectionReported = true;
  if (rejectedListeners.size === 0) {
    // e.g. the first upload of a login, before the page that shows the message is there
    rejectionPending = true;
    return;
  }
  rejectedListeners.forEach((listener) => listener());
}

/**
 * Stores the document over the version this browser knows. A newer version
 * stored elsewhere is loaded and merged with the keys changed here (see
 * {@link mergeByKey}), at most {@link MAX_MERGES} times. Answers the document
 * stored, or `null` if the connection ended meanwhile or the merge is too large.
 */
async function saveOverKnownVersion(
  target: PreferenceRemote,
  first: PreferenceDocument,
  generation: number,
): Promise<PreferenceDocument | null> {
  let document = first;
  for (let merges = 0; ; merges++) {
    try {
      const stored = await (serverVersion ? target.save(document, { version: serverVersion }) : target.save(document));
      if (generation !== connection) return null;
      serverBase = document;
      serverVersion = typeof stored === 'string' ? stored : null;
      return document;
    } catch (error) {
      const outdated = isApiError(error) && error.status === 412;
      if (!outdated || !target.loadVersioned || merges >= MAX_MERGES || generation !== connection) throw error;
      const latest = await target.loadVersioned();
      if (generation !== connection) return null;
      const merged = mergeByKey(serverBase ?? {}, localDocument(), latest.document);
      serverBase = latest.document;
      serverVersion = latest.version;
      // what the other browser changed shows here as well
      if (remoteUser !== null) replaceLocal(remoteUser, merged);
      if (!fits(merged)) {
        reportRejected();
        return null;
      }
      document = merged;
    }
  }
}

/** Another tab logged in as someone else: the session (and the shared local storage) belong to that user. */
function ownerChanged(): boolean {
  return remoteOwner !== null && readOwner() !== remoteOwner;
}

/** Sends the local document once; answers whether it was stored. */
async function uploadOnce(): Promise<boolean> {
  const target = remote;
  if (!target) {
    return false;
  }
  if (ownerChanged()) {
    // this tab sends nothing any more
    disconnectPreferences();
    return false;
  }
  const generation = connection;
  const document = localDocument();
  dirty = false;
  if (!fits(document)) {
    reportRejected();
    return false;
  }
  try {
    const stored = await saveOverKnownVersion(target, document, generation);
    if (stored === null) return false;
    dropUploadedLegacyKeys(stored);
    return true;
  } catch (error) {
    if (generation !== connection) {
      return false;
    }
    // 412 after the merges (another browser keeps saving): tried again later, like a failure
    if (isApiError(error) && error.status >= 400 && error.status < 500 && error.status !== 412) {
      // refused as it is (too large, malformed, no longer logged in): sending it again changes nothing
      if (error.status === 400 || error.status === 413) reportRejected();
      return false;
    }
    // kept locally; tried again a little later, or with the next change
    dirty = true;
    window.clearTimeout(uploadTimer);
    uploadTimer = window.setTimeout(() => void flushPreferences(), RETRY_DELAY);
    return false;
  }
}

/**
 * Sends pending changes now; failures leave the local copy in place. Uploads
 * follow one another: a change made while one is under way is sent after it,
 * as the then current state.
 */
export function flushPreferences(): Promise<void> {
  window.clearTimeout(uploadTimer);
  uploadTimer = undefined;
  if (!remote) {
    return Promise.resolve();
  }
  if (inFlight) {
    if (dirty) again = true;
    return inFlight;
  }
  if (!dirty) {
    return Promise.resolve();
  }
  const generation = connection;
  const run = async () => {
    try {
      let stored: boolean;
      do {
        again = false;
        stored = await uploadOnce();
      } while (stored && again && dirty && generation === connection);
    } finally {
      // a later connection may have started its own meanwhile
      if (inFlight === current) inFlight = null;
    }
  };
  const current = run();
  inFlight = current;
  return current;
}

/**
 * The page is closed or left: the changes that wait for the delay go out with
 * a request that outlives the page. An upload under way cannot be waited for
 * any more and may be cancelled with the page; this one carries the latest state.
 */
function flushOnExit(): void {
  if (!remote || (!dirty && !inFlight) || ownerChanged()) {
    return;
  }
  window.clearTimeout(uploadTimer);
  uploadTimer = undefined;
  const document = localDocument();
  if (!fits(document)) {
    return;
  }
  dirty = false;
  // over the version known here: overwriting a newer one from another browser would lose its
  // changes. Not while an upload of this browser is under way: it stores a newer version first,
  // and this document holds everything it carries and more.
  const version = inFlight ? null : serverVersion;
  remote.save(document, version ? { keepalive: true, version } : { keepalive: true }).catch(() => undefined);
}

/**
 * Stores the document over a version without the state of a connection: on a 412 the newer copy
 * is loaded and the keys changed since `base` are put on top of it (see {@link mergeByKey}).
 */
async function saveMerged(
  target: PreferenceRemote,
  first: PreferenceDocument,
  base: PreferenceDocument,
  firstVersion: string | null,
): Promise<void> {
  let document = first;
  let version = firstVersion;
  for (let merges = 0; ; merges++) {
    try {
      await (version ? target.save(document, { version }) : target.save(document));
      return;
    } catch (error) {
      if (!(isApiError(error) && error.status === 412) || !target.loadVersioned || merges >= MAX_MERGES) throw error;
      const latest = await target.loadVersioned();
      document = mergeByKey(base, document, latest.document);
      base = latest.document;
      version = latest.version;
      if (!fits(document)) return;
    }
  }
}

/** Called when preferences were replaced by those stored on the server. */
export function onPreferencesReplaced(listener: () => void): () => void {
  replacedListeners.add(listener);
  return () => {
    replacedListeners.delete(listener);
  };
}

/** Called (once per login) when the server refuses the preferences, e.g. because they grew too large. */
export function onPreferencesRejected(listener: () => void): () => void {
  rejectedListeners.add(listener);
  if (rejectionPending) {
    rejectionPending = false;
    listener();
  }
  return () => {
    rejectedListeners.delete(listener);
  };
}

/**
 * Called when another tab of this browser connects the preferences of a user,
 * i.e. after a login there. Whether that is another user is for the session
 * to find out: the same browser may also be logged in to another engine.
 */
export function onOwnerChanged(listener: () => void): () => void {
  const handler = (event: StorageEvent) => {
    // `null`: the whole storage was cleared
    if (event.key === OWNER_KEY || event.key === null) listener();
  };
  window.addEventListener('storage', handler);
  return () => window.removeEventListener('storage', handler);
}

/** The keys of earlier versions found in this browser, old name → new name. */
function renamedKeys(userId: string): [string, string][] {
  // a user of that very name: `tasklist.<user>` is the own entry
  return Object.entries(RENAMED).filter(([legacy]) => legacy !== `tasklist.${userId}`);
}

/**
 * The keys of earlier versions belonged to whoever used the browser: for its
 * owner (or if it had none) their values are used under the new names at once,
 * for a new user they are dropped. The old keys stay until the server copy
 * took them in (see {@link takeRenamedKeys}), so a failed first load loses nothing.
 */
function adoptRenamedKeys(userId: string, sameOwner: boolean): void {
  try {
    for (const [legacy, next] of renamedKeys(userId)) {
      const raw = window.localStorage.getItem(PREFIX + legacy);
      if (raw === null) continue;
      if (!sameOwner) {
        window.localStorage.removeItem(PREFIX + legacy);
      } else if (window.localStorage.getItem(PREFIX + next) === null) {
        window.localStorage.setItem(PREFIX + next, raw);
      }
    }
  } catch {
    // no storage
  }
}

/**
 * Once the server copy is known: the values adopted for the keys of earlier versions, by their new
 * names, that the server does not have yet. Their old keys stay until an upload with them was
 * stored (see {@link uploadOnce}); a failed one leaves them for the next connection to adopt
 * again. Old keys whose value the server has already, or that left nothing, are removed now.
 */
function takeRenamedKeys(userId: string, stored: PreferenceDocument): PreferenceDocument {
  const adopted: PreferenceDocument = {};
  legacyAwaitingUpload = [];
  try {
    for (const [legacy, next] of renamedKeys(userId)) {
      if (window.localStorage.getItem(PREFIX + legacy) === null) continue;
      const value = readPreference<unknown>(next, undefined);
      if (value === undefined || next in stored) {
        window.localStorage.removeItem(PREFIX + legacy);
      } else {
        adopted[next] = value;
        legacyAwaitingUpload.push([legacy, next]);
      }
    }
  } catch {
    // no storage
  }
  return adopted;
}

/** After an upload was stored: the old keys whose values it carried are not needed any more. */
function dropUploadedLegacyKeys(document: PreferenceDocument): void {
  if (legacyAwaitingUpload.length === 0) return;
  const remaining: [string, string][] = [];
  for (const [legacy, next] of legacyAwaitingUpload) {
    if (next in document) {
      try {
        window.localStorage.removeItem(PREFIX + legacy);
      } catch {
        // no storage
      }
    } else {
      remaining.push([legacy, next]);
    }
  }
  legacyAwaitingUpload = remaining;
}

/**
 * Connects the preferences of a user to the server. If the server has none
 * yet, the preferences of this browser are sent to it (first use); otherwise
 * the server copy replaces the local one. If the server cannot be reached,
 * the local preferences are used and nothing is sent. Nothing is sent before
 * the server copy was applied or is known to be absent.
 */
export async function connectPreferences(
  userId: string,
  target: PreferenceRemote,
  scope = '',
): Promise<void> {
  // the owner names the engine too: the same name on another engine is
  // another user
  const ownerId = `${scope}/${userId}`;
  // the same user connects again (e.g. the session was read again): a change still waiting for
  // its upload is sent first, after any upload under way, so that the copy loaded below has it
  const pendingTarget = remote;
  const pending = pendingTarget && dirty && remoteOwner === ownerId && !ownerChanged() ? localDocument() : null;
  const pendingVersion = serverVersion;
  const pendingBase = serverBase;
  disconnectPreferences();
  if (pendingTarget && pending && fits(pending)) {
    const before = previousUpload ?? Promise.resolve();
    // the upload under way may have stored a newer version meanwhile: merged with it on a 412
    const upload = before
      .catch(() => undefined)
      .then(() => saveMerged(pendingTarget, pending, pendingBase ?? {}, pendingVersion))
      .then(() => undefined);
    previousUpload = upload;
    const settle = () => {
      if (previousUpload === upload) previousUpload = null;
    };
    upload.then(settle, settle);
  }
  const generation = connection;
  if (!exitListening) {
    exitListening = true;
    window.addEventListener('pagehide', flushOnExit);
  }
  const owner = readOwner();
  const sameOwner = owner === null || owner === ownerId;
  // at once: a tab still connected as another user stops sending before this session is used
  writeOwner(ownerId);
  adoptRenamedKeys(userId, sameOwner);
  loadingUser = userId;
  changedWhileLoading.clear();
  const before = previousUpload;
  if (before) {
    // e.g. the session was read again: an older upload must neither arrive after a newer one
    // nor be missing from the copy that is loaded now. One that hangs is not waited for long.
    await Promise.race([before.catch(() => undefined), new Promise<void>((resolve) => window.setTimeout(resolve, PREVIOUS_UPLOAD_WAIT))]);
    if (generation !== connection) return;
  }
  let stored: PreferenceDocument | null = null;
  let version: string | null = null;
  try {
    const loaded = target.loadVersioned
      ? await target.loadVersioned()
      : { document: await target.load(), version: null };
    if (loaded.document && typeof loaded.document === 'object' && !Array.isArray(loaded.document)) {
      stored = loaded.document;
      version = loaded.version;
    }
  } catch {
    // the server cannot be reached: the local copy is used
  }
  if (generation !== connection) {
    // logged out or switched user meanwhile
    return;
  }
  // changed by the user while the server copy loaded: those values win over it
  const edited: PreferenceDocument = {};
  for (const key of changedWhileLoading) {
    const value = readPreference<unknown>(key, undefined);
    if (value !== undefined) edited[key] = value;
  }
  loadingUser = null;
  changedWhileLoading.clear();
  writeOwner(ownerId);
  rejectionReported = false;
  if (!stored) {
    // without the server copy, a new user of a shared browser starts from the
    // defaults rather than with the previous user's choices
    if (!sameOwner) replaceLocal(userId, edited);
    return;
  }
  remote = target;
  remoteUser = userId;
  remoteOwner = ownerId;
  serverBase = stored;
  serverVersion = version;
  // the server copy is known now: the values of the old keys go into it below
  const adopted = takeRenamedKeys(userId, stored);
  if (Object.keys(stored).length === 0 && sameOwner) {
    // first use: the preferences of this browser become the server copy
    if (Object.keys(localDocument(userId)).length > 0) {
      dirty = true;
      await flushPreferences();
    }
    return;
  }
  // otherwise the server copy wins; for a new user of a shared browser that
  // is an empty one, so the previous user's choices are dropped. Values taken
  // over from their old names were never on the server: they are added to it.
  const kept = Object.fromEntries(Object.entries(adopted).filter(([key]) => !(key in stored)));
  replaceLocal(userId, { ...kept, ...stored, ...edited });
  if (Object.keys(kept).length > 0 || Object.keys(edited).length > 0) {
    dirty = true;
    scheduleUpload();
  }
}

function replaceLocal(userId: string, stored: PreferenceDocument): void {
  let changed = false;
  try {
    for (const key of localKeys()) {
      if (isSynced(key, userId) && !(key in stored)) {
        window.localStorage.removeItem(PREFIX + key);
        changed = true;
      }
    }
    for (const [key, value] of Object.entries(stored)) {
      const raw = JSON.stringify(value);
      if (window.localStorage.getItem(PREFIX + key) !== raw) {
        window.localStorage.setItem(PREFIX + key, raw);
        changed = true;
      }
    }
  } catch {
    // no local storage: the server copy cannot be applied
  }
  if (changed) {
    replacedListeners.forEach((listener) => listener());
  }
}

function readOwner(): string | null {
  try {
    return window.localStorage.getItem(OWNER_KEY);
  } catch {
    return null;
  }
}

function writeOwner(userId: string): void {
  try {
    window.localStorage.setItem(OWNER_KEY, userId);
  } catch {
    // no storage
  }
}

/** Stops sending changes, e.g. when the user logs out. */
export function disconnectPreferences(): void {
  window.clearTimeout(uploadTimer);
  uploadTimer = undefined;
  remote = null;
  remoteUser = null;
  remoteOwner = null;
  dirty = false;
  again = false;
  legacyAwaitingUpload = [];
  serverBase = null;
  serverVersion = null;
  loadingUser = null;
  changedWhileLoading.clear();
  rejectionPending = false;
  if (inFlight) {
    // still under way: the next connection waits for it a moment (see connectPreferences)
    const before = inFlight;
    previousUpload = before;
    const settle = () => {
      if (previousUpload === before) previousUpload = null;
    };
    before.then(settle, settle);
  }
  inFlight = null;
  connection++;
}
