<script lang="ts">
	import { onMount } from 'svelte';
	import { goto } from '$app/navigation';
	import { Button, Card, IconButton, List, ListItem, Progress } from 'material/svelte';
	import type { PluginListenerHandle } from '@capacitor/core';
	import {
		Phm,
		PhmValidated,
		reconcileJournal,
		syncWatchConfig,
		type PhmCapabilities,
		type PhmClient,
		type PhmHotspotState
	} from '#lib/phm.js';
	import {
		liveDevices,
		getSettings,
		upsertSeenClients,
		type DeviceRecord,
		type SettingsRecord
	} from '#lib/stores.js';
	import { vendorForMac } from '#lib/oui.js';
	import { ICON_PATHS } from '#lib/icons.js';
	import { rowKeydown } from '#lib/rows.js';

	let loading = $state(true);
	let probing = $state(false);
	let capabilities = $state<PhmCapabilities | null>(null);
	let hotspot = $state<PhmHotspotState | null>(null);
	let currentClients = $state<PhmClient[]>([]);
	let degradedReason = $state<string | null>(null);
	let settings = $state<SettingsRecord | null>(null);

	const live = liveDevices();
	const storeError = $derived(live.error ? (live.error instanceof Error ? live.error.message : String(live.error)) : null);
	const storeDevices = $derived<DeviceRecord[]>((live.current ?? []) as unknown as DeviceRecord[]);

	const connectedFingerprints = $derived(new Set(currentClients.map((c) => c.fingerprint)));

	async function fetchBlockedSet(): Promise<Set<string>> {
		try {
			const result = await Phm.getBlockedMacs();
			return result.degradedReason
				? new Set()
				: new Set(result.macs.map((m) => m.toLowerCase()));
		} catch {
			return new Set();
		}
	}

	function suspectSuffix(client: PhmClient): string {
		const suspectOf = deviceFor(client)?.suspectOf;
		if (!suspectOf) return '';
		const target = storeDevices.find((d) => d.fingerprint === suspectOf);
		if (!target) return '';
		const name = target.displayName || target.vendor || target.fingerprint.slice(0, 8);
		return ` · Possible return of ${name}`;
	}

	function deviceFor(client: PhmClient): DeviceRecord | undefined {
		return storeDevices.find((d) => d.fingerprint === client.fingerprint);
	}

	function headlineFor(client: PhmClient): string {
		const device = deviceFor(client);
		return (
			device?.displayName ||
			device?.hostname ||
			client.hostname ||
			device?.vendor ||
			vendorForMac(client.mac) ||
			client.mac.slice(0, 8)
		);
	}

	function initialsFor(text: string): string {
		const words = text.trim().split(/\s+/).filter(Boolean);
		if (words.length >= 2) return (words[0][0] + words[1][0]).toUpperCase();
		return text.trim().slice(0, 2).toUpperCase() || '?';
	}

	function relativeTime(iso: string): string {
		const then = Date.parse(iso);
		if (Number.isNaN(then)) return 'unknown time';
		const seconds = Math.max(0, Math.floor((Date.now() - then) / 1000));
		if (seconds < 45) return 'just now';
		const minutes = Math.floor(seconds / 60);
		if (minutes < 60) return `${minutes}m ago`;
		const hours = Math.floor(minutes / 60);
		if (hours < 24) return `${hours}h ago`;
		const days = Math.floor(hours / 24);
		return `${days}d ago`;
	}

	function recentHeadline(device: DeviceRecord): string {
		return (
			device.displayName ||
			device.hostname ||
			device.vendor ||
			device.macs.at(-1)?.slice(0, 8) ||
			device.fingerprint.slice(0, 8)
		);
	}

	const connected = $derived(currentClients);
	const recent = $derived(
		storeDevices
			.filter((d) => !connectedFingerprints.has(d.fingerprint))
			.sort((a, b) => b.lastSeenAt.localeCompare(a.lastSeenAt))
	);

	const statusLine = $derived.by(() => {
		if (!hotspot) return 'Checking hotspot…';
		if (hotspot.state === 'off') return 'Hotspot is off';
		if (hotspot.state === 'unknown') return 'Hotspot state unknown';
		const parts: string[] = [];
		if (hotspot.ssid) parts.push(hotspot.ssid);
		if (hotspot.band && hotspot.frequencyMhz != null) {
			parts.push(`${hotspot.band} · ${hotspot.frequencyMhz} MHz`);
		} else if (hotspot.frequencyMhz != null) {
			parts.push(`${hotspot.frequencyMhz} MHz`);
		} else if (hotspot.band) {
			parts.push(hotspot.band);
		} else {
			parts.push('frequency unknown');
		}
		return parts.join(' · ');
	});

	const degradedMessage = $derived.by(() => {
		if (!degradedReason) return null;
		switch (degradedReason) {
			case 'shizuku_not_running':
				return 'Shizuku is not running, so Pixel Hotspot Manager cannot see hotspot clients. Start Shizuku, then refresh.';
			case 'permission_required':
				return 'Shizuku permission is needed to see hotspot clients.';
			case 'bridge_schema':
				return 'The hotspot service returned unexpected data. Refresh may recover.';
			default:
				return `Hotspot service unavailable (${degradedReason}).`;
		}
	});

	let refreshInFlight = false;

	async function refreshAll(fromProbeButton = false): Promise<void> {
		if (refreshInFlight) return;
		refreshInFlight = true;
		if (fromProbeButton) probing = true;
		try {
			const [caps, state, probe] = await Promise.all([
				PhmValidated.getCapabilities(),
				PhmValidated.getHotspotState(),
				PhmValidated.probeNow()
			]);
			capabilities = caps;
			hotspot = state;
			degradedReason = probe.degradedReason ?? caps.degradedReason ?? state.degradedReason;
			if (!probe.degradedReason) {
				currentClients = probe.clients;
				await upsertSeenClients(probe.clients, undefined, await fetchBlockedSet());
			} else {
				currentClients = [];
			}
			await reconcileJournal();
		} catch (e) {
			console.warn('refresh failed', e);
			degradedReason = 'service_unavailable';
			currentClients = [];
		} finally {
			probing = false;
			loading = false;
			refreshInFlight = false;
		}
	}

	async function refreshClients(): Promise<void> {
		if (refreshInFlight) return;
		refreshInFlight = true;
		try {
			const probe = await PhmValidated.probeNow();
			const state = await PhmValidated.getHotspotState();
			hotspot = state;
			degradedReason = probe.degradedReason ?? state.degradedReason;
			if (!probe.degradedReason) {
				currentClients = probe.clients;
				await upsertSeenClients(probe.clients, undefined, await fetchBlockedSet());
			} else {
				currentClients = [];
			}
		} catch (e) {
			console.warn('poll failed', e);
			degradedReason = 'service_unavailable';
			currentClients = [];
		} finally {
			refreshInFlight = false;
			await reconcileJournal();
		}
	}

	async function openHotspotSettings(): Promise<void> {
		try {
			await Phm.openHotspotSettings();
		} catch (e) {
			console.warn('openHotspotSettings failed', e);
		}
	}

	onMount(() => {
		let pollTimer: ReturnType<typeof setInterval> | undefined;
		let joinedHandle: PluginListenerHandle | undefined;
		let leftHandle: PluginListenerHandle | undefined;
		let cancelled = false;

		(async () => {
			settings = await getSettings();
			try {
				await syncWatchConfig();
				await Phm.setWatchEnabled({ enabled: true });
			} catch (e) {
				console.warn('setWatchEnabled failed', e);
			}
			await refreshAll();
			if (cancelled) return;
			const intervalMs = (settings?.probeIntervalSeconds ?? 5) * 1000;
			pollTimer = setInterval(() => {
				void refreshClients();
			}, intervalMs);
		})();

		Phm.addListener('clientJoined', () => {
			void refreshClients();
		})
			.then((h) => {
				joinedHandle = h;
			})
			.catch((e: unknown) => console.warn('clientJoined listener failed', e));
		Phm.addListener('clientLeft', () => {
			void refreshClients();
		})
			.then((h) => {
				leftHandle = h;
			})
			.catch((e: unknown) => console.warn('clientLeft listener failed', e));

		return () => {
			cancelled = true;
			if (pollTimer) clearInterval(pollTimer);
			joinedHandle?.remove();
			leftHandle?.remove();
		};
	});
</script>

<main>
	<header>
		<h1>Pixel Hotspot Manager</h1>
		<IconButton aria-label="Open Doctor" onclick={() => goto('/doctor')}>
			<svg
				width="24"
				height="24"
				viewBox="0 0 24 24"
				fill="currentColor"
				aria-hidden="true"
				focusable="false"
			>
				<path d={ICON_PATHS.info} />
			</svg>
		</IconButton>
		<IconButton aria-label="Open History" onclick={() => goto('/history')}>
			<svg
				width="24"
				height="24"
				viewBox="0 0 24 24"
				fill="currentColor"
				aria-hidden="true"
				focusable="false"
			>
				<path d={ICON_PATHS.history} />
			</svg>
		</IconButton>
		<IconButton aria-label="Open Settings" onclick={() => goto('/settings')}>
			<svg
				width="24"
				height="24"
				viewBox="0 0 24 24"
				fill="currentColor"
				aria-hidden="true"
				focusable="false"
			>
				<path d={ICON_PATHS.settings} />
			</svg>
		</IconButton>
		<IconButton aria-label="Refresh devices" onclick={() => refreshAll(true)}>
			<svg
				width="24"
				height="24"
				viewBox="0 0 24 24"
				fill="currentColor"
				aria-hidden="true"
				focusable="false"
			>
				<path d={ICON_PATHS.refresh} />
			</svg>
		</IconButton>
	</header>

	{#if probing}
		<Progress indeterminate aria-label="Probing hotspot clients" />
	{/if}

	{#if hotspot?.state === 'off'}
		<Card>
			<div class="card-body">
				<p class="status">Hotspot is off</p>
				<p class="subtle">Turn the hotspot on in system settings to see connected devices.</p>
				<Button onclick={() => openHotspotSettings()}>Open Wi-Fi hotspot settings</Button>
			</div>
		</Card>
	{:else}
		<Card>
			<div class="card-body">
				<p class="status">{statusLine}</p>
				<p class="subtle">
					{connected.length} device{connected.length === 1 ? '' : 's'} connected
				</p>
			</div>
		</Card>
	{/if}

	{#if storeError}
		<Card>
			<div class="card-body">
				<p class="degraded-title">Local store unavailable</p>
				<p>The device store could not be read ({storeError}). Doctor → Clear history may reset it.</p>
			</div>
		</Card>
	{:else if degradedMessage}
		<Card>
			<div class="card-body">
				<p class="degraded-title">Hotspot details unavailable</p>
				<p>{degradedMessage}</p>
				{#if degradedReason === 'permission_required'}
					<Button onclick={() => refreshAll(true)}>Grant permission</Button>
				{/if}
			</div>
		</Card>
	{:else if loading}
		<section aria-label="Loading">
			<Progress indeterminate aria-label="Loading devices" />
			<p class="subtle">Loading devices…</p>
		</section>
	{:else}
		<section aria-label="Connected devices">
			<h2>Connected</h2>
			{#if connected.length === 0}
				<p class="subtle">No devices connected right now</p>
			{:else}
				<List>
					{#each connected as client (client.fingerprint)}
						<ListItem
							class="device-row"
							tabindex={0}
							onclick={() => goto(`/device/${encodeURIComponent(client.fingerprint)}`)}
							onkeydown={(event) => rowKeydown(event, client.fingerprint)}
							headline={headlineFor(client)}
							supportingText={`${client.ip ?? 'no IP'} · ${deviceFor(client)?.vendor || vendorForMac(client.mac)} · seen ${relativeTime(client.lastSeenAt)}${suspectSuffix(client)}`}
							leadingAvatar={initialsFor(headlineFor(client))}
						/>
					{/each}
				</List>
			{/if}
		</section>

		{#if recent.length > 0}
			<section aria-label="Recently seen devices">
				<h2>Recently seen</h2>
				<List>
					{#each recent as device (device.fingerprint)}
						<ListItem
							class="device-row"
							tabindex={0}
							onclick={() => goto(`/device/${encodeURIComponent(device.fingerprint)}`)}
							onkeydown={(event) => rowKeydown(event, device.fingerprint)}
							headline={recentHeadline(device)}
							supportingText={`${device.macs.at(-1) ?? device.fingerprint} · ${device.vendor || 'Unknown vendor'} · seen ${relativeTime(device.lastSeenAt)}`}
							leadingAvatar={initialsFor(recentHeadline(device))}
						/>
					{/each}
				</List>
			</section>
		{/if}
	{/if}
</main>

<style>
	main {
		max-width: 720px;
		margin: 0 auto;
		padding: 16px;
		display: flex;
		flex-direction: column;
		gap: 16px;
	}
	header {
		display: flex;
		align-items: center;
		justify-content: space-between;
		gap: 16px;
	}
	h1 {
		font-size: 22px;
		font-weight: 500;
	}
	h2 {
		font-size: 16px;
		font-weight: 500;
		margin: 8px 0;
	}
	.card-body {
		padding: 16px;
		display: flex;
		flex-direction: column;
		gap: 8px;
		align-items: flex-start;
	}
	.status {
		font-size: 16px;
		font-weight: 500;
	}
	.subtle {
		color: var(--mtrl-sys-color-on-surface-variant);
	}
	.degraded-title {
		font-weight: 500;
	}
	:global(.device-row) {
		cursor: pointer;
	}
	:global(.device-row:focus-visible) {
		outline: 2px solid var(--mtrl-sys-color-primary);
		outline-offset: 2px;
	}
</style>
