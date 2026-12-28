import { registerPlugin, type PluginListenerHandle } from '@capacitor/core';

/**
 * Throwaway spike harness types (trials S2-S6). Not product API.
 * trialDisconnect stays behind the native DEBUG_TRIALS flag (default off)
 * and always needs an explicit mac argument.
 */

export interface RegisteredResult {
	result: string;
	methodTried?: string;
	interfaceClass?: string;
	detail?: string;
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

export interface SpikePlugin {
	trialSoftApCallback(): Promise<RegisteredResult>;
	trialSoftApUnregister(): Promise<RegisteredResult>;
	trialArpRead(): Promise<ArpResult>;
	trialSweep(): Promise<SweepResult>;
	trialDisconnectList(): Promise<DisconnectListResult>;
	trialDisconnect(options: { mac: string }): Promise<DisconnectResult>;
	trialWatchStart(): Promise<WatchResult>;
	trialWatchStop(): Promise<WatchResult>;
	addListener(
		eventName: 'softApCallbackEvent',
		listenerFunc: (event: SoftApCallbackEvent) => void
	): Promise<PluginListenerHandle>;
}

export const Spike = registerPlugin<SpikePlugin>('Spike');
