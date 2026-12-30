import { createReactiveDB } from 'svelte-idb/svelte';
import { vendorForMac } from './oui.js';
import { evaluateRotationSuspect } from './rotation.js';

/**
 * Local data layer (svelte-idb, database `phm`). This module is the only
 * surface screens use. Merge rules (D7 simplified for M3a):
 * - a seen client upserts by fingerprint (plugin fingerprint = lowercase MAC);
 * - MAC appended to `macs` if new; vendor/hostname updated only when the new
 *   value is non-empty; displayName is never overwritten by discovery;
 * - `known` becomes true on rename/markKnown and never auto-resets;
 * - a client appearing with no open session opens one; a client absent from
 *   a cycle with an open session closes it at its lastSeenAt;
 * - joined/left events are recorded with timestamps.
 */

export type DeviceRecord = {
	fingerprint: string;
	displayName: string;
	macs: string[];
	vendor: string;
	hostname: string;
	firstSeenAt: string;
	lastSeenAt: string;
	known: boolean;
	notes: string;
	/** Last IP seen for this device; rotation-link signal (see rotation.ts). */
	lastIp?: string;
	/** Fingerprint of a blocked/known device this may be a rotation return of. */
	suspectOf?: string;
};

export type SessionRecord = {
	id?: number;
	fingerprint: string;
	joinedAt: string;
	leftAt: string | null;
};

export type EventRecord = {
	id?: number;
	kind: string;
	fingerprint: string | null;
	at: string;
	detail: string;
};

export type SettingsRecord = {
	id: 1;
	alertOnJoin: boolean;
	alertOnUnknown: boolean;
	watchInBackground: boolean;
	persistentNotification: boolean;
	probeIntervalSeconds: number;
	themeMode: 'system' | 'light' | 'dark';
	seedColor: string;
	onboardingDone: boolean;
	/** Last consumed plugin journal seq (M6 session sync cursor). */
	journalCursor: number;
};

/** A client as handed over by the Phm bridge (extra fields tolerated). */
export type SeenClient = {
	fingerprint: string;
	mac: string;
	ip?: string | null;
	hostname?: string;
	vendor?: string;
	firstSeenAt?: string;
	lastSeenAt?: string;
	confirmed?: boolean;
};

/** Exact default seed: warm amber orange (#f59e0b), Pixel-screenshot family. */
export const DEFAULT_SEED_COLOR = '#f59e0b';

export const DEFAULT_SETTINGS: SettingsRecord = {
	id: 1,
	alertOnJoin: true,
	alertOnUnknown: true,
	watchInBackground: true,
	persistentNotification: true,
	probeIntervalSeconds: 5,
	themeMode: 'system',
	seedColor: DEFAULT_SEED_COLOR,
	onboardingDone: false,
	journalCursor: 0
};

export const db = createReactiveDB({
	name: 'phm',
	version: 1,
	stores: {
		devices: { keyPath: 'fingerprint' },
		sessions: {
			keyPath: 'id',
			autoIncrement: true,
			indexes: { byFingerprint: { keyPath: 'fingerprint' } }
		},
		events: {
			keyPath: 'id',
			autoIncrement: true,
			indexes: { byFingerprint: { keyPath: 'fingerprint' } }
		},
		settings: { keyPath: 'id' }
	}
});

// --- pure merge helpers (no DB access; kept testable over plain arrays) ---

export function mergeDeviceRecord(
	existing: DeviceRecord | undefined,
	client: SeenClient,
	nowIso: string
): DeviceRecord {
	const mac = client.mac.toLowerCase();
	const vendor = client.vendor?.trim()
		? client.vendor.trim()
		: existing?.vendor
			? existing.vendor
			: vendorForMac(mac);
	const hostname = client.hostname?.trim() ? client.hostname.trim() : (existing?.hostname ?? '');
	const macs = existing ? [...existing.macs] : [];
	if (!macs.includes(mac)) macs.push(mac);
	return {
		fingerprint: client.fingerprint,
		displayName: existing?.displayName ?? '',
		macs,
		vendor,
		hostname,
		firstSeenAt: existing?.firstSeenAt ?? client.firstSeenAt ?? nowIso,
		lastSeenAt: client.lastSeenAt ?? nowIso,
		known: existing?.known ?? false,
		notes: existing?.notes ?? '',
		lastIp: client.ip?.trim() ? client.ip.trim() : existing?.lastIp,
		suspectOf: existing?.suspectOf
	};
}

export function diffSessions(
	openFingerprints: ReadonlySet<string>,
	seenFingerprints: ReadonlySet<string>
): { opened: string[]; closed: string[] } {
	const opened: string[] = [];
	const closed: string[] = [];
	for (const fp of seenFingerprints) {
		if (!openFingerprints.has(fp)) opened.push(fp);
	}
	for (const fp of openFingerprints) {
		if (!seenFingerprints.has(fp)) closed.push(fp);
	}
	return { opened, closed };
}

// --- store API (the only surface screens use) ---

// Serialise upserts: overlapping cycles (poll tick + event listener) chain
// here so getAll -> put -> add sequences cannot interleave into duplicates.
let upsertChain: Promise<unknown> = Promise.resolve();

/**
 * Returns MACs the caller should auto-block: rotation suspects that cleared
 * the conservative gate in rotation.ts. Empty unless a suspect was linked.
 */
export function upsertSeenClients(
	clients: SeenClient[],
	nowIso: string = new Date().toISOString(),
	blockedMacs: ReadonlySet<string> = new Set()
): Promise<string[]> {
	const run = upsertChain.then(() => upsertSeenClientsInner(clients, nowIso, blockedMacs));
	upsertChain = run.catch(() => []);
	return run;
}

async function upsertSeenClientsInner(
	clients: SeenClient[],
	nowIso: string,
	blockedMacs: ReadonlySet<string> = new Set()
): Promise<string[]> {
	const seenFingerprints = new Set<string>();
	const byFingerprint = new Map<string, DeviceRecord>();
	for (const device of (await db.devices.getAll()) as unknown as DeviceRecord[]) {
		byFingerprint.set(device.fingerprint, device);
	}
	const blockedSet = new Set([...blockedMacs].map((m) => m.toLowerCase()));
	const autoBlockMacs: string[] = [];
	const autoBlockTargets = new Map<string, string>();
	for (const client of clients) {
		if (!client.fingerprint || !client.mac) continue;
		seenFingerprints.add(client.fingerprint);
		const existing = byFingerprint.get(client.fingerprint);
		const merged = mergeDeviceRecord(existing, client, nowIso);
		// Rotation-suspect linking (M9 + auto-reblock gate, see rotation.ts):
		// a NEW fingerprint whose hostname exactly matches a blocked or known
		// device may be its return with a rotated MAC. Hostname-only links
		// stay manual (banner); auto-block needs a blocked target, a locally
		// administered new MAC, and IP-match or a recent rejoin. Never clears.
		if (!existing && merged.hostname) {
			const candidates = [...byFingerprint.values()].map((o) => ({
				fingerprint: o.fingerprint,
				hostname: o.hostname,
				lastIp: o.lastIp,
				lastSeenAt: o.lastSeenAt,
				known: o.known,
				blocked: blockedSet.has(o.fingerprint.toLowerCase())
			}));
			const verdict = evaluateRotationSuspect(
				{
					fingerprint: merged.fingerprint,
					mac: client.mac,
					hostname: merged.hostname,
					ip: client.ip,
					firstSeenAt: client.firstSeenAt,
					lastSeenAt: client.lastSeenAt
				},
				candidates,
				nowIso
			);
			if (verdict.suspectOf) merged.suspectOf = verdict.suspectOf;
			if (verdict.autoBlock && verdict.suspectOf && !blockedSet.has(client.fingerprint.toLowerCase())) {
				autoBlockMacs.push(client.mac);
				autoBlockTargets.set(client.mac, verdict.suspectOf);
			}
		}
		byFingerprint.set(client.fingerprint, merged);
		await db.devices.put(merged);
	}

	const openSessions = ((await db.sessions.getAll()) as unknown as SessionRecord[]).filter(
		(s) => s.leftAt === null
	);
	const openByFingerprint = new Map(openSessions.map((s) => [s.fingerprint, s]));
	const { opened, closed } = diffSessions(new Set(openByFingerprint.keys()), seenFingerprints);

	for (const fp of opened) {
		const device = byFingerprint.get(fp);
		await db.sessions.add({
			fingerprint: fp,
			// This appearance's timestamp (the merged record's lastSeenAt for the
			// current cycle), never the device's all-time firstSeenAt: a reopened
			// session must not overlap the closed previous one.
			joinedAt: device?.lastSeenAt ?? nowIso,
			leftAt: null
		});
		await db.events.add({
			kind: 'joined',
			fingerprint: fp,
			at: nowIso,
			detail: device ? `joined ${device.macs.at(-1) ?? fp}` : 'joined'
		});
	}
	for (const fp of closed) {
		const session = openByFingerprint.get(fp);
		const device = byFingerprint.get(fp);
		if (session?.id !== undefined) {
			await db.sessions.put({ ...session, leftAt: device?.lastSeenAt ?? nowIso });
		}
		await db.events.add({
			kind: 'left',
			fingerprint: fp,
			at: nowIso,
			detail: device ? `left ${device.macs.at(-1) ?? fp}` : 'left'
		});
	}
	for (const mac of autoBlockMacs) {
		await db.events.add({
			kind: 'auto-blocked-suspect',
			fingerprint: mac.toLowerCase(),
			at: nowIso,
			detail: `auto-blocked as possible rotation return of ${autoBlockTargets.get(mac) ?? 'a blocked device'}`
		});
	}
	return autoBlockMacs;
}

export async function renameDevice(fingerprint: string, name: string): Promise<void> {
	const existing = (await db.devices.get(fingerprint)) as DeviceRecord | undefined;
	const displayName = name.trim();
	if (!existing) {
		const nowIso = new Date().toISOString();
		await db.devices.put({
			fingerprint,
			displayName,
			macs: [fingerprint],
			vendor: vendorForMac(fingerprint),
			hostname: '',
			firstSeenAt: nowIso,
			lastSeenAt: nowIso,
			known: displayName.length > 0,
			notes: ''
		});
		return;
	}
	await db.devices.put({ ...existing, displayName, known: displayName.length > 0 ? true : existing.known });
}

export async function markKnown(fingerprint: string): Promise<void> {
	const existing = (await db.devices.get(fingerprint)) as DeviceRecord | undefined;
	if (!existing) return;
	await db.devices.put({ ...existing, known: true });
}

export async function listDevices(): Promise<DeviceRecord[]> {
	const devices = (await db.devices.getAll()) as unknown as DeviceRecord[];
	return devices.sort((a, b) => b.lastSeenAt.localeCompare(a.lastSeenAt));
}

export async function getDevice(fingerprint: string): Promise<DeviceRecord | undefined> {
	return (await db.devices.get(fingerprint)) as DeviceRecord | undefined;
}

export async function getSettings(): Promise<SettingsRecord> {
	const existing = (await db.settings.get(1)) as SettingsRecord | undefined;
	if (existing) return { ...DEFAULT_SETTINGS, ...existing, id: 1 };
	await db.settings.put({ ...DEFAULT_SETTINGS, id: 1 });
	return { ...DEFAULT_SETTINGS, id: 1 };
}

export async function updateSettings(patch: Partial<SettingsRecord>): Promise<SettingsRecord> {
	const current = await getSettings();
	const merged: SettingsRecord = { ...current, ...patch, id: 1 };
	await db.settings.put(merged);
	return merged;
}

/** Sessions + events only; devices and their names survive. */
export async function clearHistory(): Promise<void> {
	await db.sessions.clear();
	await db.events.clear();
}

/** Reactive device list for screens (svelte-idb live query). */
export function liveDevices() {
	return db.devices.liveAll();
}
