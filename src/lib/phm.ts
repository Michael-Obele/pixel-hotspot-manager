import { registerPlugin, type PluginListenerHandle } from '@capacitor/core';
import * as v from 'valibot';
import { db, getSettings, listDevices, updateSettings, type SessionRecord } from './stores.js';

/**
 * Product bridge (M2a). Discovery/block run in the Shizuku user service;
 * when Shizuku is unavailable every data method resolves its normal shape
 * with empty data plus a `degradedReason`. No passphrase is ever exposed.
 *
 * Degraded-reason mapping (the one mapping for every Phm return):
 * "shizuku_not_running" | "permission_required" | "service_unavailable"
 * (bind/service failure, exact text in `error`). "not_granted" is never
 * emitted. The `probeCompleted` event payload matches `probeNow()`'s result.
 */

export type HotspotStateKind = 'on' | 'off' | 'unknown';

export type FrequencySource = 'callbackSoftApInfo' | 'configChannels' | 'none';

export interface PhmCapabilities {
	androidVersion: string;
	sdkInt: number;
	model: string;
	hotspotState: HotspotStateKind;
	shizukuRunning: boolean;
	shizukuGranted: boolean;
	serviceBound: boolean;
	callbackLive: boolean;
	arpReadableViaService: boolean;
	blockWritable: boolean;
	hotspotSsid: string | null;
	hotspotBand: string | null;
	hotspotFrequencyMhz: number | null;
	frequencySource: FrequencySource;
	maxClients: number | null;
	subnet: string | null;
	ownApAddress: string | null;
	degradedReason: string | null;
	error?: string;
}

export interface PhmHotspotState {
	state: HotspotStateKind;
	ssid: string | null;
	band: string | null;
	frequencyMhz: number | null;
	frequencySource: FrequencySource;
	clientCount: number;
	degradedReason: string | null;
	error?: string;
}

export interface PhmClient {
	fingerprint: string;
	mac: string;
	ip: string | null;
	hostname: string;
	hostnameSource?: string;
	firstSeenAt: string;
	lastSeenAt: string;
	confirmed: boolean;
}

export interface PhmClientsResult {
	clients: PhmClient[];
	degradedReason: string | null;
	error?: string;
}

export interface PhmProbeResult {
	clients: PhmClient[];
	probedAt: string;
	durationMs: number;
	method: string;
	degradedReason: string | null;
	error?: string;
}

export interface PhmBlockResult {
	ok: boolean;
	appliedVia: string | null;
	reason: string | null;
	mac?: string;
	blockedCount?: number | null;
	packageArg?: string | null;
	appliedRaw?: boolean | string | null;
	errors?: string[];
	error?: string;
}

export interface PhmBlockedMacs {
	macs: string[];
	degradedReason: string | null;
	error?: string;
}

export interface PhmWatchResult {
	enabled: boolean;
	callbackLive?: boolean;
	result?: string;
	capability?: Record<string, unknown>;
	degradedReason?: string | null;
	error?: string;
}

export interface PhmJournalEntry {
	seq: number;
	fp: string;
	kind: 'joined' | 'left' | string;
	at: number;
}

export interface PhmJournalDrain {
	entries: PhmJournalEntry[];
	cursor: number;
	degradedReason: string | null;
	error?: string;
}

export interface PhmPermissionStatus {
	shizukuRunning: boolean;
	granted: boolean;
}

export interface PhmPlugin {
	getCapabilities(): Promise<PhmCapabilities>;
	getHotspotState(): Promise<PhmHotspotState>;
	getClients(): Promise<PhmClientsResult>;
	getBlockedMacs(): Promise<PhmBlockedMacs>;
	probeNow(): Promise<PhmProbeResult>;
	blockClient(options: { mac: string }): Promise<PhmBlockResult>;
	unblockClient(options: { mac: string }): Promise<PhmBlockResult>;
	setWatchEnabled(options: { enabled: boolean }): Promise<PhmWatchResult>;
	getWatchState(): Promise<{ enabled: boolean; callbackLive: boolean; backgroundOn: boolean }>;
	setWatchConfig(options: {
		intervalSeconds: number;
		alertOnJoin: boolean;
		alertOnUnknown: boolean;
		watchInBackground: boolean;
		showPersistentNotification: boolean;
		knownMacs: string[];
	}): Promise<{
		ok: boolean;
		intervalSeconds: number;
		alertOnJoin: boolean;
		alertOnUnknown: boolean;
		watchInBackground: boolean;
		showPersistentNotification: boolean;
		knownCount: number;
	}>;
	openHotspotSettings(): Promise<{ ok: boolean; intent?: string; error?: string }>;
	drainJournal(options: { since: number }): Promise<PhmJournalDrain>;
	getPermissionStatus(): Promise<PhmPermissionStatus>;
	addListener(
		eventName: 'clientJoined' | 'clientLeft',
		listenerFunc: (event: PhmClient) => void
	): Promise<PluginListenerHandle>;
	addListener(
		eventName: 'probeCompleted',
		listenerFunc: (event: PhmProbeResult) => void
	): Promise<PluginListenerHandle>;
}

export const Phm = registerPlugin<PhmPlugin>('Phm');

// --- Boundary validation (Valibot) ---
// Schemas are loose objects: extra fields from newer plugin builds are
// tolerated (forward-compatible); fields screens dereference are strict.
// Any invalid payload maps to a degraded result, never a throw.

const nullableString = v.nullable(v.string());
const nullableNumber = v.nullable(v.number());
const frequencySourceSchema = v.optional(
	v.picklist(['callbackSoftApInfo', 'configChannels', 'none'])
);

const hotspotStateKind = v.picklist(['on', 'off', 'unknown']);

export const capabilitiesSchema = v.looseObject({
	androidVersion: v.string(),
	sdkInt: v.number(),
	model: v.string(),
	hotspotState: hotspotStateKind,
	shizukuRunning: v.boolean(),
	shizukuGranted: v.boolean(),
	serviceBound: v.boolean(),
	callbackLive: v.boolean(),
	arpReadableViaService: v.boolean(),
	blockWritable: v.boolean(),
	hotspotSsid: nullableString,
	hotspotBand: nullableString,
	hotspotFrequencyMhz: nullableNumber,
	frequencySource: frequencySourceSchema,
	maxClients: nullableNumber,
	subnet: nullableString,
	ownApAddress: nullableString,
	degradedReason: nullableString
});

export const hotspotStateSchema = v.looseObject({
	state: hotspotStateKind,
	ssid: nullableString,
	band: nullableString,
	frequencyMhz: nullableNumber,
	frequencySource: frequencySourceSchema,
	clientCount: v.number(),
	degradedReason: nullableString
});

export const clientSchema = v.looseObject({
	fingerprint: v.string(),
	mac: v.string(),
	ip: nullableString,
	hostname: v.string(),
	hostnameSource: v.optional(v.picklist(['mdns', 'reverse_dns', ''])),
	firstSeenAt: v.string(),
	lastSeenAt: v.string(),
	confirmed: v.boolean()
});

export const clientsResultSchema = v.looseObject({
	clients: v.array(clientSchema),
	degradedReason: nullableString
});

export const probeResultSchema = v.looseObject({
	clients: v.array(clientSchema),
	probedAt: v.string(),
	durationMs: v.number(),
	method: v.string(),
	degradedReason: nullableString
});

const DEGRADED_CAPABILITIES: PhmCapabilities = {
	androidVersion: 'unknown',
	sdkInt: 0,
	model: 'unknown',
	hotspotState: 'unknown',
	shizukuRunning: false,
	shizukuGranted: false,
	serviceBound: false,
	callbackLive: false,
	arpReadableViaService: false,
	blockWritable: false,
	hotspotSsid: null,
	hotspotBand: null,
	hotspotFrequencyMhz: null,
	frequencySource: 'none',
	maxClients: null,
	subnet: null,
	ownApAddress: null,
	degradedReason: 'bridge_schema'
};

export function parseCapabilities(raw: unknown): PhmCapabilities {
	const result = v.safeParse(capabilitiesSchema, raw);
	if (!result.success) return { ...DEGRADED_CAPABILITIES };
	return { ...result.output, frequencySource: result.output.frequencySource ?? 'none' };
}

export function parseHotspotState(raw: unknown): PhmHotspotState {
	const result = v.safeParse(hotspotStateSchema, raw);
	if (!result.success) {
		return {
			state: 'unknown',
			ssid: null,
			band: null,
			frequencyMhz: null,
			frequencySource: 'none',
			clientCount: 0,
			degradedReason: 'bridge_schema'
		};
	}
	return { ...result.output, frequencySource: result.output.frequencySource ?? 'none' };
}

export function parseClientsResult(raw: unknown): PhmClientsResult {
	const result = v.safeParse(clientsResultSchema, raw);
	if (!result.success) return { clients: [], degradedReason: 'bridge_schema' };
	return result.output;
}

export function parseProbeResult(raw: unknown): PhmProbeResult {
	const result = v.safeParse(probeResultSchema, raw);
	if (!result.success) {
		return {
			clients: [],
			probedAt: new Date().toISOString(),
			durationMs: 0,
			method: 'none',
			degradedReason: 'bridge_schema'
		};
	}
	return result.output;
}

/**
 * Pushes the wake-relevant settings subset (interval, alert flags,
 * background-watch flag, showPersistentNotification, known-MAC list) to the
 * plugin. Call after every settings write and when watch starts. Never throws.
 */
export async function syncWatchConfig(): Promise<void> {
	try {
		const [settings, devices] = await Promise.all([getSettings(), listDevices()]);
		await Phm.setWatchConfig({
			intervalSeconds: settings.probeIntervalSeconds,
			alertOnJoin: settings.alertOnJoin,
			alertOnUnknown: settings.alertOnUnknown,
			watchInBackground: settings.watchInBackground,
			showPersistentNotification: settings.persistentNotification,
			knownMacs: devices.filter((d) => d.known).map((d) => d.fingerprint)
		});
	} catch (e) {
		console.warn('syncWatchConfig failed', e);
	}
}

/**
 * Blocks rotation-suspect MACs returned by upsertSeenClients (see
 * rotation.ts for the gate). Returns the MACs actually blocked.
 * Never throws; failures are logged so a bad block cannot break polling.
 */
export async function autoBlockSuspects(macs: readonly string[]): Promise<string[]> {
	const blockedNow: string[] = [];
	for (const mac of macs) {
		try {
			const result = await Phm.blockClient({ mac });
			if (result.ok) {
				blockedNow.push(mac);
			} else {
				console.warn('auto-block suspect failed', mac, result.reason ?? result.error ?? 'unknown');
			}
		} catch (e) {
			console.warn('auto-block suspect threw', mac, e);
		}
	}
	return blockedNow;
}

/**
 * Reconciles the plugin presence journal into TS sessions/events.
 * Idempotent against the foreground diff logic: a join is skipped when a
 * session is already open for the fingerprint, a leave is skipped when no
 * session is open. Timestamps come from the journal, not cycle time.
 * Returns the number of entries applied. Never throws.
 */
export async function reconcileJournal(): Promise<number> {
	try {
		const settings = await getSettings();
		const since = settings.journalCursor ?? 0;
		const drained = await Phm.drainJournal({ since });
		const entries = [...drained.entries].sort((a, b) => a.seq - b.seq);
		let applied = 0;
		for (const entry of entries) {
			const atIso = new Date(entry.at).toISOString();
			const sessions = (await db.sessions
				.where('byFingerprint')
				.equals(entry.fp)
				.toArray()) as unknown as SessionRecord[];
			const open = sessions.find((s) => s.leftAt === null);
			if (entry.kind === 'joined') {
				if (open) continue;
				await db.sessions.add({ fingerprint: entry.fp, joinedAt: atIso, leftAt: null });
				await db.events.add({
					kind: 'joined',
					fingerprint: entry.fp,
					at: atIso,
					detail: `joined ${entry.fp} (journal)`
				});
				applied++;
			} else if (entry.kind === 'left') {
				if (!open || open.id === undefined) continue;
				await db.sessions.put({ ...open, leftAt: atIso });
				await db.events.add({
					kind: 'left',
					fingerprint: entry.fp,
					at: atIso,
					detail: `left ${entry.fp} (journal)`
				});
				applied++;
			}
		}
		if (drained.cursor !== since) {
			await updateSettings({ journalCursor: drained.cursor });
		}
		return applied;
	} catch (e) {
		console.warn('reconcileJournal failed', e);
		return 0;
	}
}

/** Validated wrappers — the surface screens should call. */
export const PhmValidated = {
	async getCapabilities(): Promise<PhmCapabilities> {
		return parseCapabilities(await Phm.getCapabilities());
	},
	async getHotspotState(): Promise<PhmHotspotState> {
		return parseHotspotState(await Phm.getHotspotState());
	},
	async getClients(): Promise<PhmClientsResult> {
		return parseClientsResult(await Phm.getClients());
	},
	async probeNow(): Promise<PhmProbeResult> {
		return parseProbeResult(await Phm.probeNow());
	}
};
