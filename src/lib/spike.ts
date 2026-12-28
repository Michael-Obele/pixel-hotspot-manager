import { registerPlugin, type PluginListenerHandle } from '@capacitor/core';

/**
 * Throwaway spike harness types (trials S2-S6). Not product API.
 * trialDisconnect stays behind the native DEBUG_TRIALS flag (default off)
 * and always needs an explicit mac argument.
 */

export interface RegisteredResult {
	result: string;
	methodTried?: string;
	signaturesTried?: string[];
	interfaceClass?: string;
	detail?: string;
	error?: string;
}

export interface ConnectOneResult {
	ip: string;
	port: number;
	/** connected | refused | invalid_argument | exact exception simple name (e.g. SocketTimeoutException). */
	state: string;
	error: string;
}

export interface BoundNetworkCandidate {
	name: string;
	score: number;
	localAddresses: string[];
	transports: string[];
}

export interface BoundConnectResult {
	ip: string;
	port: number;
	/** connected | refused | invalid_argument | no_tethering_network | exact exception simple name. */
	state: string;
	network: { name: string; score: number } | null;
	networks: BoundNetworkCandidate[];
	error: string;
	result?: string;
}

export interface BoundConnectSweepResult extends ConnectSweepResult {
	network: { name: string; score: number } | null;
	networks: BoundNetworkCandidate[];
}

export interface ShizukuMethodInfo {
	where: string;
	name: string;
	parameters: string[];
	declaringClass: string;
	signature: string;
}

export interface SoftApConfigField {
	name: string;
	value: string;
}

export interface ShizukuServiceResult {
	result: string;
	output?: string;
	configSource?: string;
	configClass?: string;
	fields?: SoftApConfigField[];
	applied?: boolean | string;
	appliedRaw?: boolean;
	blockedCount?: number;
	blockedGetter?: string;
	blockedSetter?: string;
	setSource?: string;
	appliedVia?: string;
	packageArg?: string;
	configPackageArg?: string;
	events?: string[];
	methods?: ShizukuMethodInfo[];
	count?: number;
	wifiManagerMethodCount?: number;
	iWifiManagerMethodCount?: number;
	iWifiManagerClass?: string;
	iWifiManagerError?: string;
	wifiManagerError?: string;
	binderProxy?: string;
	mac?: string;
	methodTried?: string;
	attempts?: DisconnectAttempt[];
	error?: string;
}

export interface ShizukuArpResult {
	result: string;
	output?: string;
	error?: string;
}

export interface ArpEntry {
	ip: string;
	mac: string;
	interface: string;
}

export interface ArpResult {
	result: string;
	count: number;
	entries: ArpEntry[];
	error?: string;
}

export interface SweepResponder {
	ip: string;
	mac: string;
	interface: string;
}

export interface SweepResult {
	result: string;
	ownApAddress?: string;
	subnet?: string;
	source?: string;
	candidates?: string[];
	sweepDurationMs?: number;
	responders: SweepResponder[];
	error?: string;
}

export interface ConnectSweepResponder {
	ip: string;
	state: 'connected' | 'refused' | 'timeout' | string;
	/** Port number (443/80/53) to per-port state: connected | refused | timeout. */
	ports: { [port: number]: string };
}

export interface ConnectSweepResult {
	result: string;
	ownApAddress?: string;
	subnet?: string;
	source?: string;
	candidates?: string[];
	sweepDurationMs?: number;
	responders: ConnectSweepResponder[];
	probedCount: number;
	error?: string;
}

export interface NeighEntry {
	ip: string;
	mac: string;
	interface: string;
	state: string;
}

export interface NeighResult {
	result: string;
	entries: NeighEntry[];
	count: number;
	rawCount: number;
	filteredTo: string;
	interfaceIndex: number;
	error?: string;
}

export interface DisconnectMethodInfo {
	name: string;
	parameters: string[];
	declaringClass: string;
	signature: string;
}

export interface DisconnectListResult {
	result: string;
	count: number;
	methods: DisconnectMethodInfo[];
	error?: string;
}

export interface DisconnectAttempt {
	method: string;
	outcome: string;
}

export interface DisconnectResult {
	result: string;
	mac?: string;
	macProvided?: boolean;
	methodTried?: string;
	attempts?: DisconnectAttempt[];
	detail?: string;
	error?: string;
}

export interface WatchResult {
	result: string;
	serviceIntentDelivered?: boolean;
	error?: string;
}

export interface SoftApCallbackEvent {
	method: string;
	detail: string;
	at: number;
}

export interface TetheringCallbackEvent {
	method: string;
	detail: string;
	at: number;
}

export interface SpikePlugin {
	trialSoftApCallback(): Promise<RegisteredResult>;
	trialSoftApUnregister(): Promise<RegisteredResult>;
	trialArpRead(): Promise<ArpResult>;
	trialSweep(): Promise<SweepResult>;
	trialConnectSweep(): Promise<ConnectSweepResult>;
	trialNeighNetlink(): Promise<NeighResult>;
	trialConnectOne(options: { ip: string; port: number }): Promise<ConnectOneResult>;
	trialTetheringCallback(): Promise<RegisteredResult>;
	trialTetheringUnregister(): Promise<RegisteredResult>;
	trialShizukuArp(): Promise<ShizukuArpResult>;
	trialBoundConnect(options: { ip: string; port: number }): Promise<BoundConnectResult>;
	trialBoundConnectSweep(): Promise<BoundConnectSweepResult>;
	trialShizukuServiceArp(): Promise<ShizukuServiceResult>;
	trialShizukuSoftAp(): Promise<ShizukuServiceResult>;
	trialShizukuMethodList(): Promise<ShizukuServiceResult>;
	trialShizukuDisconnect(options: { mac: string }): Promise<ShizukuServiceResult>;
	trialShizukuSoftApConfig(): Promise<ShizukuServiceResult>;
	trialShizukuBlockMac(options: { mac: string }): Promise<ShizukuServiceResult>;
	trialShizukuUnblockMac(options: { mac: string }): Promise<ShizukuServiceResult>;
	trialDisconnectList(): Promise<DisconnectListResult>;
	trialDisconnect(options: { mac: string }): Promise<DisconnectResult>;
	trialWatchStart(): Promise<WatchResult>;
	trialWatchStop(): Promise<WatchResult>;
	addListener(
		eventName: 'softApCallbackEvent',
		listenerFunc: (event: SoftApCallbackEvent) => void
	): Promise<PluginListenerHandle>;
	addListener(
		eventName: 'tetheringEvent',
		listenerFunc: (event: TetheringCallbackEvent) => void
	): Promise<PluginListenerHandle>;
}

export const Spike = registerPlugin<SpikePlugin>('Spike');
