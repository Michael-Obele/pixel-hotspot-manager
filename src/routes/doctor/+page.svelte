<script lang="ts">
	import { onMount } from 'svelte';
		import { Button, Card, Dialog, List, ListItem, Slider, Snackbar } from 'material/svelte';
	import SegmentedButton from 'material/svelte/segmented-button';
	import Segment from 'material/svelte/segment';
	import { Phm, PhmValidated, syncWatchConfig, type PhmCapabilities, type PhmHotspotState } from '#lib/phm.js';
	import { clearHistory, getSettings, updateSettings, type SettingsRecord } from '#lib/stores.js';
	import { applyTheme } from '#lib/theme.js';

	let capabilities = $state<PhmCapabilities | null>(null);
	let hotspot = $state<PhmHotspotState | null>(null);
	let clientCount = $state(0);
	let blockedCount = $state<string | number>(0);
	let settings = $state<SettingsRecord | null>(null);
	let clearOpen = $state(false);
	let storeError = $state<string | null>(null);
	const INTERVALS = [3, 5, 10, 30] as const;
	let sliderIndex = $state(1);
	let snackbarOpen = $state(false);
	let snackbarMessage = $state('');

	function showSnack(message: string) {
		snackbarMessage = message;
		snackbarOpen = true;
	}

	function display(value: string | number | boolean | null | undefined): string {
		if (value === null || value === undefined || value === '') return 'unknown';
		return String(value);
	}

	async function load(): Promise<void> {
		try {
		const [caps, state, clients] = await Promise.all([
			PhmValidated.getCapabilities(),
			PhmValidated.getHotspotState(),
			PhmValidated.getClients()
		]);
		capabilities = caps;
		hotspot = state;
		clientCount = clients.clients.length;
		try {
			const blocked = await Phm.getBlockedMacs();
			blockedCount = blocked.degradedReason ? 'unknown' : blocked.macs.length;
		} catch {
			blockedCount = 'unknown';
		}
		storeError = null;
		} catch (e) {
			storeError = e instanceof Error ? e.message : String(e);
		}
	}

	async function reprobe(): Promise<void> {
		const result = await PhmValidated.probeNow();
		clientCount = result.clients.length;
		showSnack(`Probed in ${result.durationMs} ms · ${result.clients.length} clients`);
		await load();
	}

	async function copyText(text: string): Promise<void> {
		try {
			await navigator.clipboard.writeText(text);
		} catch {
			const ta = document.createElement('textarea');
			ta.value = text;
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
	}

	async function copyReport(): Promise<void> {
		const caps = capabilities;
		const lines = [
			'Pixel Hotspot Manager diagnostics',
			`Model: ${display(caps?.model)}`,
			`Android: ${display(caps?.androidVersion)} (SDK ${display(caps?.sdkInt)})`,
			`Shizuku running: ${display(caps?.shizukuRunning)}`,
			`Shizuku granted: ${display(caps?.shizukuGranted)}`,
			`Service bound: ${display(caps?.serviceBound)}`,
			`Callback live: ${display(caps?.callbackLive)}`,
			`ARP readable via service: ${display(caps?.arpReadableViaService)}`,
			`Block writable: ${display(caps?.blockWritable)}`,
			`Hotspot state: ${display(hotspot?.state ?? caps?.hotspotState)}`,
			`SSID: ${display(hotspot?.ssid ?? caps?.hotspotSsid)}`,
			`Band: ${display(hotspot?.band ?? caps?.hotspotBand)}`,
			`Frequency MHz: ${display(hotspot?.frequencyMhz ?? caps?.hotspotFrequencyMhz)}`,
			`Frequency source: ${display(caps?.frequencySource)}`,
			`Max clients: ${display(caps?.maxClients)}`,
			`Subnet: ${display(caps?.subnet)}`,
			`Own AP address: ${display(caps?.ownApAddress)}`,
			`Clients: ${clientCount}`,
			`Blocked: ${blockedCount}`,
			`Degraded reason: ${display(caps?.degradedReason)}`
		];
		await copyText(lines.join('\n'));
		showSnack('Report copied');
	}

	async function setTheme(mode: SettingsRecord['themeMode']): Promise<void> {
		settings = await updateSettings({ themeMode: mode });
		applyTheme(settings.themeMode, settings.seedColor);
		await syncWatchConfig();
	}

	async function setIntervalSeconds(seconds: number): Promise<void> {
		settings = await updateSettings({ probeIntervalSeconds: seconds });
		await syncWatchConfig();
	}

	async function confirmClearHistory(): Promise<void> {
		clearOpen = false;
		await clearHistory();
		showSnack('History cleared');
	}

	onMount(() => {
		(async () => {
			try {
				settings = await getSettings();
				const idx = INTERVALS.indexOf(settings.probeIntervalSeconds as (typeof INTERVALS)[number]);
				sliderIndex = idx >= 0 ? idx : 1;
			} catch (e) {
				storeError = e instanceof Error ? e.message : String(e);
			}
			await load();
		})();
	});
</script>

<main>

	{#if storeError}
		<Card>
			<div class="card-body">
				<p class="degraded-title">Local store unavailable</p>
				<p>The device store could not be read ({storeError}). Clear history below may reset it.</p>
			</div>
		</Card>
	{/if}

	<section aria-label="Shizuku status">
		<h2>Shizuku</h2>
		<Card>
			<div class="card-body">
				{#if !capabilities}
					<p>Checking…</p>
				{:else if !capabilities.shizukuRunning}
					<p>Shizuku is not running. Start the Shizuku app, then refresh.</p>
				{:else if !capabilities.shizukuGranted}
					<p>Shizuku is running but Pixel Hotspot Manager does not have permission yet.</p>
					<Button onclick={() => load()}>Request permission</Button>
				{:else if !capabilities.serviceBound}
					<p>Permission granted, but the hotspot service is not bound yet.</p>
					<Button onclick={() => load()}>Retry</Button>
				{:else}
					<p>Connected. The hotspot service is running with shell access.</p>
				{/if}
			</div>
		</Card>
	</section>

	<section aria-label="Capabilities">
		<h2>Capabilities</h2>
		{#if capabilities}
			<List>
				<ListItem headline="Android version" supportingText={display(capabilities.androidVersion)} />
				<ListItem headline="SDK" supportingText={display(capabilities.sdkInt)} />
				<ListItem headline="Model" supportingText={display(capabilities.model)} />
				<ListItem headline="Hotspot state" supportingText={display(capabilities.hotspotState)} />
				<ListItem headline="Shizuku running" supportingText={display(capabilities.shizukuRunning)} />
				<ListItem headline="Shizuku granted" supportingText={display(capabilities.shizukuGranted)} />
				<ListItem headline="Service bound" supportingText={display(capabilities.serviceBound)} />
				<ListItem headline="Callback live" supportingText={display(capabilities.callbackLive)} />
				<ListItem headline="ARP readable via service" supportingText={display(capabilities.arpReadableViaService)} />
				<ListItem headline="Block writable" supportingText={display(capabilities.blockWritable)} />
				<ListItem headline="Hotspot SSID" supportingText={display(capabilities.hotspotSsid)} />
				<ListItem headline="Hotspot band" supportingText={display(capabilities.hotspotBand)} />
				<ListItem headline="Hotspot frequency" supportingText={display(capabilities.hotspotFrequencyMhz)} />
				<ListItem headline="Frequency source" supportingText={display(capabilities.frequencySource)} />
				<ListItem headline="Max clients" supportingText={display(capabilities.maxClients)} />
				<ListItem headline="Subnet" supportingText={display(capabilities.subnet)} />
				<ListItem headline="Own AP address" supportingText={display(capabilities.ownApAddress)} />
				<ListItem headline="Degraded reason" supportingText={display(capabilities.degradedReason)} />
			</List>
		{:else}
			<p class="subtle">Loading capabilities…</p>
		{/if}
	</section>

	<section aria-label="Hotspot state">
		<h2>Hotspot</h2>
		<Card>
			<div class="card-body">
				{#if hotspot}
					<p>State: {display(hotspot.state)}</p>
					<p>SSID: {display(hotspot.ssid)}</p>
					<p>Band: {display(hotspot.band)}</p>
					<p>Frequency: {display(hotspot.frequencyMhz)} MHz ({display(hotspot.frequencySource)})</p>
					<p>Clients: {clientCount}</p>
				{:else}
					<p>Unknown</p>
				{/if}
			</div>
		</Card>
		<div class="row">
			<Button onclick={() => reprobe()}>Re-probe</Button>
			<Button onclick={() => copyReport()}>Copy report</Button>
		</div>
	</section>

	<section aria-label="Display settings">
		<h2>Display &amp; polling</h2>
		<p class="subtle">Theme</p>
		<SegmentedButton
			value={settings?.themeMode ?? 'system'}
			aria-label="Theme mode"
			onchange={(e) => {
				// Element change detail for single-select is scalar
				// (value[0] ?? null in elements' spec), but normalize arrays
				// defensively in case the raw payload array ever surfaces.
				const raw = (e as CustomEvent<{ value: string | string[] | null }>).detail?.value;
				const value = Array.isArray(raw) ? raw[0] : raw;
				if (value === 'system' || value === 'light' || value === 'dark') void setTheme(value);
			}}
		>
			<Segment value="system">System</Segment>
			<Segment value="light">Light</Segment>
			<Segment value="dark">Dark</Segment>
		</SegmentedButton>
		<p class="subtle">Probe interval: {INTERVALS[sliderIndex]}s</p>
		<Slider
			class="interval-slider"
			min={0}
			max={3}
			step={1}
			bind:value={sliderIndex}
			aria-label="Probe interval seconds"
			onchange={(e) => {
				const value = (e as CustomEvent<{ value: number }>).detail?.value;
				const seconds = INTERVALS[Math.round(value ?? sliderIndex)];
				if (seconds !== undefined) void setIntervalSeconds(seconds);
			}}
		/>
	</section>

	<section aria-label="Danger zone">
		<h2>Danger zone</h2>
		<p class="subtle">Clearing history removes sessions and events. Device names are kept.</p>
		<Button onclick={() => (clearOpen = true)}>Clear history</Button>
		<Dialog
			open={clearOpen}
			headline="Clear history?"
			onclose={() => (clearOpen = false)}
		>
			Sessions and events will be deleted. Device names and notes stay.
			{#snippet actions()}
				<Button onclick={() => (clearOpen = false)}>Cancel</Button>
				<Button onclick={() => confirmClearHistory()}>Clear history</Button>
			{/snippet}
		</Dialog>
	</section>

	<Snackbar bind:open={snackbarOpen} message={snackbarMessage} />
</main>

<style>
	main {
		max-width: 720px;
		margin: 0 auto;
		padding: 16px;
		display: flex;
		flex-direction: column;
		gap: 20px;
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
		gap: 4px;
	}
	.row {
		display: flex;
		flex-wrap: wrap;
		gap: 8px;
		margin-top: 8px;
	}
	.subtle {
		color: var(--mtrl-sys-color-on-surface-variant);
	}
	.degraded-title {
		font-weight: 500;
	}
	section {
		display: flex;
		flex-direction: column;
		gap: 8px;
		align-items: flex-start;
	}
	/* The slider host is a flex item under align-items:flex-start and would
	   shrink-to-fit; the package expects a block host at content width. */
	:global(.interval-slider) {
		display: block;
		width: 100%;
	}
</style>
