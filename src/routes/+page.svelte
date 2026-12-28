<script lang="ts">
	import { onMount } from 'svelte';
	import { goto } from '$app/navigation';
	import { Button, Card, Dialog, Progress, Snackbar } from 'material/svelte';
	import type { PluginListenerHandle } from '@capacitor/core';
	import {
		Phm,
		PhmValidated,
		autoBlockSuspects,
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
	import { refreshSignal, setPresence } from '#lib/presence.svelte.js';

	let loading = $state(true);
	let probing = $state(false);
	let capabilities = $state<PhmCapabilities | null>(null);
	let hotspot = $state<PhmHotspotState | null>(null);
	let currentClients = $state<PhmClient[]>([]);
	let degradedReason = $state<string | null>(null);
	let settings = $state<SettingsRecord | null>(null);
	let blockedMacs = $state<string[]>([]);
	let snackbarOpen = $state(false);
	let snackbarMessage = $state('');
	let selected = $state<{
		fingerprint: string;
		mac: string;
		ip: string | null;
		headline: string;
		vendor: string;
		status: string;
	} | null>(null);
	const selectedBlocked = $derived.by(() => {
		const s = selected;
		if (!s) return false;
		return blockedMacs.some(
			(b) => b.toLowerCase() === s.mac.toLowerCase() || b.toLowerCase() === s.fingerprint.toLowerCase()
		);
	});

	const live = liveDevices();
	const storeError = $derived(live.error ? (live.error instanceof Error ? live.error.message : String(live.error)) : null);
	const storeDevices = $derived<DeviceRecord[]>((live.current ?? []) as unknown as DeviceRecord[]);

	const connectedFingerprints = $derived(new Set(currentClients.map((c) => c.fingerprint)));

	async function fetchBlockedSet(): Promise<Set<string>> {
		try {
			const result = await Phm.getBlockedMacs();
			blockedMacs = result.degradedReason ? [] : result.macs;
			return result.degradedReason
				? new Set()
				: new Set(result.macs.map((m) => m.toLowerCase()));
		} catch {
			blockedMacs = [];
			return new Set();
		}
	}

	function showSnack(message: string): void {
		snackbarMessage = message;
		snackbarOpen = true;
	}

	async function copyValue(label: string, value: string): Promise<void> {
		try {
			await navigator.clipboard.writeText(value);
		} catch {
			const ta = document.createElement('textarea');
			ta.value = value;
			ta.style.position = 'fixed';
			ta.style.opacity = '0';
			document.body.appendChild(ta);
			ta.select();
			try {
				document.execCommand('copy');
			} finally {
				ta.remove();
			}
		}
		showSnack(`Copied ${label}`);
	}

	function selectConnected(client: PhmClient): void {
		selected = {
			fingerprint: client.fingerprint,
			mac: client.mac,
			ip: client.ip ?? null,
			headline: headlineFor(client),
			vendor: deviceFor(client)?.vendor || vendorForMac(client.mac),
			status: 'Connected'
		};
	}

	function selectRecent(device: DeviceRecord): void {
		selected = {
			fingerprint: device.fingerprint,
			mac: device.macs.at(-1) ?? device.fingerprint,
			ip: device.lastIp ?? null,
			headline: recentHeadline(device),
			vendor: device.vendor || 'Unknown vendor',
			status: 'Recently seen'
		};
	}

	function viewSelectedDetails(): void {
		if (!selected) return;
		const fp = selected.fingerprint;
		selected = null;
		void goto(`/device/${encodeURIComponent(fp)}`);
	}

	async function toggleSelectedBlock(): Promise<void> {
		if (!selected) return;
		const mac = selected.mac;
		const wasBlocked = selectedBlocked;
		try {
			const result = wasBlocked ? await Phm.unblockClient({ mac }) : await Phm.blockClient({ mac });
			showSnack(
				result.ok
					? wasBlocked
						? 'Device unblocked'
						: 'Device blocked'
					: `Failed: ${result.reason ?? result.error ?? 'unknown reason'}`
			);
		} catch (e) {
			showSnack(`Failed: ${e instanceof Error ? e.message : String(e)}`);
		}
		selected = null;
		await refreshAll(true);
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
				setPresence(probe.clients.map((c) => c.fingerprint));
				const autoMacs = await upsertSeenClients(probe.clients, undefined, await fetchBlockedSet());
				if (autoMacs.length) await autoBlockSuspects(autoMacs);
			} else {
				currentClients = [];
				setPresence([]);
			}
			await reconcileJournal();
		} catch (e) {
			console.warn('refresh failed', e);
			degradedReason = 'service_unavailable';
			currentClients = [];
			setPresence([]);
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
				setPresence(probe.clients.map((c) => c.fingerprint));
				const autoMacs = await upsertSeenClients(probe.clients, undefined, await fetchBlockedSet());
				if (autoMacs.length) await autoBlockSuspects(autoMacs);
			} else {
				currentClients = [];
				setPresence([]);
			}
		} catch (e) {
			console.warn('poll failed', e);
			degradedReason = 'service_unavailable';
			currentClients = [];
			setPresence([]);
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

	let lastRefreshSignal = 0;
	$effect(() => {
		if (refreshSignal.count !== lastRefreshSignal) {
			const isFirst = lastRefreshSignal === 0 && refreshSignal.count === 0;
			lastRefreshSignal = refreshSignal.count;
			if (!isFirst && refreshSignal.count > 0) void refreshAll(true);
		}
	});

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
				{#each connected as client (client.fingerprint)}
					<button
						type="button"
						class="device-row"
						aria-label={`Actions for ${headlineFor(client)}`}
						onclick={() => selectConnected(client)}
					>
						<span class="avatar" aria-hidden="true">{initialsFor(headlineFor(client))}</span>
						<span class="row-text">
							<span class="headline">{headlineFor(client)}</span>
							<span class="supporting"
								>{client.ip ?? 'no IP'} · {deviceFor(client)?.vendor || vendorForMac(client.mac)} ·
								seen {relativeTime(client.lastSeenAt)}{suspectSuffix(client)}</span
							>
						</span>
					</button>
				{/each}
			{/if}
		</section>

		{#if recent.length > 0}
			<section aria-label="Recently seen devices">
				<h2>Recently seen</h2>
				{#each recent as device (device.fingerprint)}
					<button
						type="button"
						class="device-row"
						aria-label={`Actions for ${recentHeadline(device)}`}
						onclick={() => selectRecent(device)}
					>
						<span class="avatar" aria-hidden="true">{initialsFor(recentHeadline(device))}</span>
						<span class="row-text">
							<span class="headline">{recentHeadline(device)}</span>
							<span class="supporting"
								>{device.macs.at(-1) ?? device.fingerprint} · {device.vendor || 'Unknown vendor'} ·
								seen {relativeTime(device.lastSeenAt)}</span
							>
						</span>
					</button>
				{/each}
			</section>
		{/if}
	{/if}
<Dialog
	open={selected !== null}
	headline={selected?.headline ?? ''}
	onclose={() => (selected = null)}
>
	{#if selected}
		<p class="subtle dialog-info">
			{selected.status}{selectedBlocked ? ' · Blocked' : ''}
		</p>
		<p class="subtle dialog-info">{selected.mac} · {selected.ip ?? 'no IP'} · {selected.vendor}</p>
		<!-- Actions live in the body as stacked rows, NOT the footer snippet:
		     the footer lays buttons out in one non-wrapping row, so 4 buttons
		     overflowed the dialog on phone widths. Keep footers to <=2 buttons. -->
		<div class="actions-list">
			<button type="button" class="action-row" onclick={viewSelectedDetails}>View details</button>
			<button type="button" class="action-row" onclick={toggleSelectedBlock}>
				{selectedBlocked ? 'Unblock' : 'Block'} device
			</button>
			<button type="button" class="action-row" onclick={() => selected && copyValue('MAC', selected.mac)}>
				Copy MAC
			</button>
			<button
				type="button"
				class="action-row"
				disabled={!selected.ip}
				onclick={() => selected?.ip && copyValue('IP', selected.ip)}
			>
				Copy IP
			</button>
		</div>
	{/if}
	{#snippet actions()}
		<Button onclick={() => (selected = null)}>Close</Button>
	{/snippet}
</Dialog>

<Snackbar bind:open={snackbarOpen} message={snackbarMessage} />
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
	/* Plain button rows on purpose: the library List only renders direct
	   *-item children and ListItem has no reliable click event, so interactive
	   rows cannot be built from List/ListItem (see tap-test regression). */
	.device-row {
		display: flex;
		align-items: center;
		gap: 16px;
		width: 100%;
		min-height: 64px;
		margin: 0;
		padding: 10px 16px;
		border: 0;
		border-radius: 8px;
		background: none;
		font: inherit;
		color: inherit;
		text-align: left;
		cursor: pointer;
	}
	.device-row:focus-visible {
		outline: 2px solid var(--mtrl-sys-color-primary);
		outline-offset: -2px;
	}
	.avatar {
		flex: none;
		width: 40px;
		height: 40px;
		border-radius: 50%;
		background: var(--mtrl-sys-color-primary-container);
		color: var(--mtrl-sys-color-on-primary-container);
		display: grid;
		place-items: center;
		font-size: 15px;
		font-weight: 500;
	}
	.row-text {
		display: flex;
		flex-direction: column;
		gap: 2px;
		min-width: 0;
	}
	.headline {
		font-size: 16px;
		line-height: 1.35;
		color: var(--mtrl-sys-color-on-surface);
		overflow-wrap: anywhere;
	}
	.supporting {
		font-size: 14px;
		line-height: 1.4;
		color: var(--mtrl-sys-color-on-surface-variant);
		overflow-wrap: anywhere;
	}
	.dialog-info {
		overflow-wrap: anywhere;
	}
	.actions-list {
		display: flex;
		flex-direction: column;
		gap: 4px;
		margin-top: 12px;
	}
	.action-row {
		display: flex;
		align-items: center;
		width: 100%;
		min-height: 48px;
		margin: 0;
		padding: 0 12px;
		border: 0;
		border-radius: 8px;
		background: none;
		font: inherit;
		font-size: 15px;
		font-weight: 500;
		color: var(--mtrl-sys-color-primary);
		text-align: left;
		cursor: pointer;
	}
	.action-row:active {
		background: var(--mtrl-sys-color-secondary-container);
	}
	.action-row:disabled {
		opacity: 0.38;
		cursor: default;
	}
</style>
