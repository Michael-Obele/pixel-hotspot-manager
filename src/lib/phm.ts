import { registerPlugin, type PluginListenerHandle } from '@capacitor/core';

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
}

export interface PhmHotspotState {
	state: HotspotStateKind;
	ssid: string | null;
	band: string | null;
	frequencyMhz: number | null;
	frequencySource: FrequencySource;
	clientCount: number;
	degradedReason: string | null;
}

export interface PhmClient {
	fingerprint: string;
	mac: string;
	ip: string | null;
	hostname: string;
	firstSeenAt: string;
	lastSeenAt: string;
	confirmed: boolean;
}

export interface PhmClientsResult {
	clients: PhmClient[];
	degradedReason: string | null;
}

export interface PhmProbeResult {
	clients: PhmClient[];
	probedAt: string;
	durationMs: number;
	method: string;
	degradedReason: string | null;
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

export interface PhmWatchResult {
	enabled: boolean;
	callbackLive?: boolean;
	result?: string;
	capability?: Record<string, unknown>;
	degradedReason?: string | null;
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
	probeNow(): Promise<PhmProbeResult>;
	blockClient(options: { mac: string }): Promise<PhmBlockResult>;
	unblockClient(options: { mac: string }): Promise<PhmBlockResult>;
	setWatchEnabled(options: { enabled: boolean }): Promise<PhmWatchResult>;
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
